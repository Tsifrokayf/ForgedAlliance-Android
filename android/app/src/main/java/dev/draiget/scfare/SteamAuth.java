package dev.draiget.scfare;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.Cipher;

/**
 * Steam IAuthenticationService Web API client:
 *  - QR code sign-in (BeginAuthSessionViaQR + PollAuthSessionStatus)
 *  - Username / password sign-in with RSA encryption + Steam Guard 2FA code / mobile confirmation
 *  - Persistent SteamClient refresh_token storage for Steam CM logon & SteamPipe downloads
 */
final class SteamAuth {
    private static final String API_BASE = "https://api.steampowered.com/IAuthenticationService/";
    private static final String USER_AGENT = "Valve/Steam HTTP Client 1.0";
    private static final String DEVICE_NAME = "Forged Alliance Android";
    private static final String PREFS_NAME = "scfa_steam_auth";
    private static final String KEY_ACCOUNT = "account_name";
    private static final String KEY_REFRESH = "refresh_token";
    private static final String KEY_STEAM_ID = "steam_id";
    private static final String KEY_GUARD_DATA = "guard_data";

    static final int PLATFORM_STEAM_CLIENT = 1;
    static final int PERSISTENCE_PERSISTENT = 1;
    static final int OS_WINDOWS_10 = 16;

    static final int GUARD_NONE = 1;
    static final int GUARD_EMAIL_CODE = 2;
    static final int GUARD_DEVICE_CODE = 3;
    static final int GUARD_DEVICE_CONFIRM = 4;
    static final int GUARD_EMAIL_CONFIRM = 5;

    private SteamAuth() {}

    static final class SavedSession {
        final String accountName;
        final String refreshToken;
        final long steamId;
        final String guardData;

        SavedSession(String accountName, String refreshToken, long steamId, String guardData) {
            this.accountName = accountName != null ? accountName : "";
            this.refreshToken = refreshToken != null ? refreshToken : "";
            this.steamId = steamId;
            this.guardData = guardData != null ? guardData : "";
        }

        boolean isValid() {
            return !accountName.isEmpty() && !refreshToken.isEmpty();
        }
    }

    static SavedSession loadSession(Context context) {
        SharedPreferences p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String acc = p.getString(KEY_ACCOUNT, "");
        String tok = p.getString(KEY_REFRESH, "");
        long sid = p.getLong(KEY_STEAM_ID, 0L);
        if (sid == 0L && !tok.isEmpty()) {
            sid = SteamProto.parseJwtSteamId(tok);
        }
        String gd = p.getString(KEY_GUARD_DATA, "");
        return new SavedSession(acc, tok, sid, gd);
    }

    static void saveSession(Context context, String accountName, String refreshToken, long steamId, String guardData) {
        if (steamId == 0L && refreshToken != null && !refreshToken.isEmpty()) {
            steamId = SteamProto.parseJwtSteamId(refreshToken);
        }
        SharedPreferences.Editor ed = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit();
        ed.putString(KEY_ACCOUNT, accountName != null ? accountName : "");
        ed.putString(KEY_REFRESH, refreshToken != null ? refreshToken : "");
        ed.putLong(KEY_STEAM_ID, steamId);
        if (guardData != null && !guardData.isEmpty()) {
            ed.putString(KEY_GUARD_DATA, guardData);
        }
        ed.commit();
    }

    static void clearSession(Context context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove(KEY_ACCOUNT)
            .remove(KEY_REFRESH)
            .remove(KEY_STEAM_ID)
            .commit();
    }

    static final class Confirmation {
        final int type;
        final String message;

        Confirmation(int type, String message) {
            this.type = type;
            this.message = message != null ? message : "";
        }
    }

    static final class AuthSession {
        long clientId;
        byte[] requestId;
        String challengeUrl;
        float intervalSec = 5.0f;
        long steamId;
        final List<Confirmation> confirmations = new ArrayList<>();
        String extendedError = "";

        boolean needsCode() {
            for (Confirmation c : confirmations) {
                if (c.type == GUARD_DEVICE_CODE || c.type == GUARD_EMAIL_CODE) {
                    return true;
                }
            }
            return false;
        }

        int preferredCodeType() {
            for (Confirmation c : confirmations) {
                if (c.type == GUARD_DEVICE_CODE) return GUARD_DEVICE_CODE;
            }
            for (Confirmation c : confirmations) {
                if (c.type == GUARD_EMAIL_CODE) return GUARD_EMAIL_CODE;
            }
            return 0;
        }

        boolean hasDeviceConfirmation() {
            for (Confirmation c : confirmations) {
                if (c.type == GUARD_DEVICE_CONFIRM) return true;
            }
            return false;
        }

        String emailHint() {
            for (Confirmation c : confirmations) {
                if ((c.type == GUARD_EMAIL_CODE || c.type == GUARD_EMAIL_CONFIRM) && !c.message.isEmpty()) {
                    return c.message;
                }
            }
            return "";
        }
    }

    static final class PollResult {
        long newClientId;
        String newChallengeUrl = "";
        String refreshToken = "";
        String accessToken = "";
        boolean hadRemoteInteraction;
        String accountName = "";
        String newGuardData = "";
        int eresult = 1;

        boolean isLoggedIn() {
            return !refreshToken.isEmpty() && !accountName.isEmpty();
        }
    }

    private static SteamProto.Writer buildDeviceDetails() {
        return new SteamProto.Writer()
            .string(1, DEVICE_NAME)
            .varint(2, PLATFORM_STEAM_CLIENT)
            .varint(3, OS_WINDOWS_10)
            .varint(4, 1); // gaming_device_type = StandardPC
    }

    static AuthSession beginQrLogin() throws IOException {
        byte[] req = new SteamProto.Writer()
            .string(1, DEVICE_NAME)
            .varint(2, PLATFORM_STEAM_CLIENT)
            .message(3, buildDeviceDetails())
            .string(4, "Client")
            .toByteArray();

        ApiResponse resp = postProto("BeginAuthSessionViaQR/v1", req);
        if (resp.eresult != 1) {
            throw new IOException(describeEResult(resp.eresult));
        }

        AuthSession out = new AuthSession();
        SteamProto.Reader r = new SteamProto.Reader(resp.body);
        while (r.next()) {
            switch (r.field) {
                case 1: out.clientId = r.readInt64(); break;
                case 2: out.challengeUrl = r.readString(); break;
                case 3: out.requestId = r.readBytes(); break;
                case 4: out.intervalSec = r.readFloat(); break;
                case 5: out.confirmations.add(readConfirmation(r.readSubMessage())); break;
                default: r.skip(); break;
            }
        }
        if (out.challengeUrl == null || out.challengeUrl.isEmpty() || out.requestId == null) {
            throw new IOException("Steam did not return a QR challenge");
        }
        return out;
    }

    static AuthSession beginCredentialsLogin(String accountName, String password, String guardData) throws IOException {
        if (accountName == null || accountName.trim().isEmpty() || password == null || password.isEmpty()) {
            throw new IOException("Empty Steam username or password");
        }
        String cleanAccount = accountName.trim();

        // Step 1: Get RSA public key
        byte[] rsaReq = new SteamProto.Writer().string(1, cleanAccount).toByteArray();
        ApiResponse rsaResp = getProto("GetPasswordRSAPublicKey/v1", rsaReq);
        if (rsaResp.eresult != 1) {
            throw new IOException(describeEResult(rsaResp.eresult));
        }
        String modHex = "";
        String expHex = "";
        long timestamp = 0L;
        SteamProto.Reader rr = new SteamProto.Reader(rsaResp.body);
        while (rr.next()) {
            switch (rr.field) {
                case 1: modHex = rr.readString(); break;
                case 2: expHex = rr.readString(); break;
                case 3: timestamp = rr.readInt64(); break;
                default: rr.skip(); break;
            }
        }
        if (modHex.isEmpty() || expHex.isEmpty()) {
            throw new IOException("Steam did not return RSA key for account");
        }

        String encryptedPassword = encryptPasswordRsa(password, modHex, expHex);

        // Step 2: BeginAuthSessionViaCredentials
        SteamProto.Writer w = new SteamProto.Writer()
            .string(1, DEVICE_NAME)
            .string(2, cleanAccount)
            .string(3, encryptedPassword)
            .varint(4, timestamp)
            .bool(5, true)
            .varint(6, PLATFORM_STEAM_CLIENT)
            .varint(7, PERSISTENCE_PERSISTENT)
            .string(8, "Client")
            .message(9, buildDeviceDetails())
            .varint(12, 2);
        if (guardData != null && !guardData.isEmpty()) {
            w.string(10, guardData);
        }

        ApiResponse resp = postProto("BeginAuthSessionViaCredentials/v1", w.toByteArray());
        if (resp.eresult != 1) {
            throw new IOException(describeEResult(resp.eresult));
        }

        AuthSession out = new AuthSession();
        SteamProto.Reader r = new SteamProto.Reader(resp.body);
        while (r.next()) {
            switch (r.field) {
                case 1: out.clientId = r.readInt64(); break;
                case 2: out.requestId = r.readBytes(); break;
                case 3: out.intervalSec = r.readFloat(); break;
                case 4: out.confirmations.add(readConfirmation(r.readSubMessage())); break;
                case 5: out.steamId = r.readInt64(); break;
                case 8: out.extendedError = r.readString(); break;
                default: r.skip(); break;
            }
        }
        if (out.requestId == null || out.clientId == 0L) {
            throw new IOException(!out.extendedError.isEmpty() ? out.extendedError : "Steam login rejected");
        }
        return out;
    }

    static void submitGuardCode(long clientId, long steamId, String code, int codeType) throws IOException {
        byte[] req = new SteamProto.Writer()
            .varint(1, clientId)
            .fixed64(2, steamId)
            .string(3, code.trim())
            .varint(4, codeType)
            .toByteArray();
        ApiResponse resp = postProto("UpdateAuthSessionWithSteamGuardCode/v1", req);
        if (resp.eresult != 1) {
            throw new IOException(describeEResult(resp.eresult));
        }
    }

    static PollResult pollAuthStatus(long clientId, byte[] requestId) throws IOException {
        byte[] req = new SteamProto.Writer()
            .varint(1, clientId)
            .bytes(2, requestId)
            .toByteArray();
        ApiResponse resp = postProto("PollAuthSessionStatus/v1", req);
        PollResult out = new PollResult();
        out.eresult = resp.eresult;
        if (resp.eresult != 1) {
            return out;
        }
        SteamProto.Reader r = new SteamProto.Reader(resp.body);
        while (r.next()) {
            switch (r.field) {
                case 1: out.newClientId = r.readInt64(); break;
                case 2: out.newChallengeUrl = r.readString(); break;
                case 3: out.refreshToken = r.readString(); break;
                case 4: out.accessToken = r.readString(); break;
                case 5: out.hadRemoteInteraction = r.readBool(); break;
                case 6: out.accountName = r.readString(); break;
                case 7: out.newGuardData = r.readString(); break;
                default: r.skip(); break;
            }
        }
        return out;
    }

    private static Confirmation readConfirmation(SteamProto.Reader r) throws IOException {
        int type = 0;
        String msg = "";
        while (r.next()) {
            switch (r.field) {
                case 1: type = r.readInt32(); break;
                case 2: msg = r.readString(); break;
                default: r.skip(); break;
            }
        }
        return new Confirmation(type, msg);
    }

    private static String encryptPasswordRsa(String password, String modHex, String expHex) throws IOException {
        try {
            BigInteger mod = new BigInteger(1, SteamProto.fromHex(modHex));
            BigInteger exp = new BigInteger(1, SteamProto.fromHex(expHex));
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(mod, exp));
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] encrypted = cipher.doFinal(password.getBytes(StandardCharsets.UTF_8));
            return Base64.encodeToString(encrypted, Base64.NO_WRAP);
        } catch (Exception e) {
            throw new IOException("RSA encryption failed: " + e.getMessage(), e);
        }
    }

    private static final class ApiResponse {
        final int eresult;
        final byte[] body;

        ApiResponse(int eresult, byte[] body) {
            this.eresult = eresult;
            this.body = body;
        }
    }

    private static ApiResponse getProto(String method, byte[] protoReq) throws IOException {
        String encoded = URLEncoder.encode(Base64.encodeToString(protoReq, Base64.NO_WRAP), "UTF-8");
        HttpURLConnection conn = (HttpURLConnection) new URL(API_BASE + method + "?input_protobuf_encoded=" + encoded)
            .openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(15_000);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        return readApiResponse(conn);
    }

    private static ApiResponse postProto(String method, byte[] protoReq) throws IOException {
        String bodyStr = "input_protobuf_encoded="
            + URLEncoder.encode(Base64.encodeToString(protoReq, Base64.NO_WRAP), "UTF-8");
        byte[] postBytes = bodyStr.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = (HttpURLConnection) new URL(API_BASE + method).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(15_000);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        conn.setFixedLengthStreamingMode(postBytes.length);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(postBytes);
        }
        return readApiResponse(conn);
    }

    private static ApiResponse readApiResponse(HttpURLConnection conn) throws IOException {
        try {
            int httpCode = conn.getResponseCode();
            int eresult = 1;
            String xr = conn.getHeaderField("X-eresult");
            if (xr != null && !xr.isEmpty()) {
                try {
                    eresult = Integer.parseInt(xr.trim());
                } catch (NumberFormatException ignored) {
                }
            }
            InputStream in = httpCode >= 400 ? conn.getErrorStream() : conn.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            if (in != null) {
                try (InputStream s = in) {
                    byte[] tmp = new byte[8192];
                    for (int n; (n = s.read(tmp)) > 0; ) {
                        buf.write(tmp, 0, n);
                    }
                }
            }
            if (httpCode >= 400 && eresult == 1) {
                throw new IOException("Steam API HTTP " + httpCode);
            }
            return new ApiResponse(eresult, buf.toByteArray());
        } finally {
            conn.disconnect();
        }
    }

    private static volatile boolean sUiRussian = false;

    static void setUiRussian(boolean ru) {
        sUiRussian = ru;
    }

    static boolean isUiRussian() {
        return sUiRussian;
    }

    static String tr(String ruText, String enText) {
        return sUiRussian ? ruText : enText;
    }

    static String describeEResult(int eresult) {
        switch (eresult) {
            case 5: return tr("Неверный логин или пароль Steam (EResult 5)", "Invalid Steam username or password (EResult 5)");
            case 15: return tr("Доступ запрещён — игра не найдена на аккаунте (EResult 15)", "Access denied — game not owned on this account (EResult 15)");
            case 20: return tr("Серверы Steam временно недоступны (EResult 20)", "Steam servers temporarily unavailable (EResult 20)");
            case 27: return tr("Сессия истекла — войдите снова (EResult 27)", "Session expired — please sign in again (EResult 27)");
            case 63: return tr("Требуется код Steam Guard с почты (EResult 63)", "Email Steam Guard code required (EResult 63)");
            case 65: return tr("Неверный код Steam Guard (EResult 65)", "Invalid Steam Guard code (EResult 65)");
            case 84: return tr("Слишком много попыток входа — подождите пару минут (EResult 84)", "Too many sign-in attempts — please wait a few minutes (EResult 84)");
            case 85: return tr("Требуется код мобильного аутентификатора Steam Guard (EResult 85)", "Mobile Steam Guard authenticator code required (EResult 85)");
            case 88: return tr("Неверный код Steam Guard (EResult 88)", "Invalid Steam Guard code (EResult 88)");
            default: return tr("Ошибка Steam (EResult " + eresult + ")", "Steam error (EResult " + eresult + ")");
        }
    }
}
