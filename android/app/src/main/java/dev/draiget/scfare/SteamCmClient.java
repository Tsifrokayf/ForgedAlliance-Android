package dev.draiget.scfare;

import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Pure-Java Steam3 Connection Manager (CM) WebSocket client:
 *  - Discovers lowest-load WebSocket CM endpoints via ISteamDirectory/GetCMListForConnect/v1
 *  - RFC 6455 binary WebSocket over TLS (wss://<host>:<port>/cmsocket/)
 *  - Steam3 protobuf packet framing + CMsgMulti (with GZIP decompression) + automatic heartbeats
 *  - ClientLogon with SteamClient JWT refresh_token
 *  - PICS AppInfo depot listing, Depot Decryption Keys, SteamPipe CDN servers, and Manifest Request Codes
 */
final class SteamCmClient implements Closeable {
    private static final String TAG = "scfa-steam-cm";
    private static final int PROTO_MASK = 0x80000000;

    static final int EMSG_MULTI = 1;
    static final int EMSG_SERVICE_METHOD_RESPONSE = 147;
    static final int EMSG_SERVICE_METHOD_CALL_FROM_CLIENT = 151;
    static final int EMSG_CLIENT_HEARTBEAT = 703;
    static final int EMSG_CLIENT_LOGON_RESPONSE = 751;
    static final int EMSG_CLIENT_GET_DEPOT_DECRYPTION_KEY = 5438;
    static final int EMSG_CLIENT_GET_DEPOT_DECRYPTION_KEY_RESPONSE = 5439;
    static final int EMSG_CLIENT_LOGON = 5514;
    static final int EMSG_CLIENT_PICS_PRODUCT_INFO_REQUEST = 8903;
    static final int EMSG_CLIENT_PICS_PRODUCT_INFO_RESPONSE = 8904;
    static final int EMSG_CLIENT_PICS_ACCESS_TOKEN_REQUEST = 8905;
    static final int EMSG_CLIENT_PICS_ACCESS_TOKEN_RESPONSE = 8906;

    private static final int PROTOCOL_VERSION = 65580;
    private static final int CLIENT_PACKAGE_VERSION = 1771;
    private static final int OS_WINDOWS_10 = 16;

    static final class DepotInfo {
        final int depotId;
        final long manifestId;
        final long estimatedSize;
        final String language;
        final String osList;

        DepotInfo(int depotId, long manifestId, long estimatedSize, String language, String osList) {
            this.depotId = depotId;
            this.manifestId = manifestId;
            this.estimatedSize = estimatedSize;
            this.language = language != null ? language : "";
            this.osList = osList != null ? osList : "";
        }
    }

    static final class CdnServer {
        final String host;
        final String vhost;
        final String type;
        final float weightedLoad;
        final boolean httpsMandatory;
        final boolean httpsSupported;

        CdnServer(String host, String vhost, String type, float weightedLoad,
                  boolean httpsMandatory, boolean httpsSupported) {
            this.host = host;
            this.vhost = (vhost != null && !vhost.isEmpty()) ? vhost : host;
            this.type = type != null ? type : "";
            this.weightedLoad = weightedLoad;
            this.httpsMandatory = httpsMandatory;
            this.httpsSupported = httpsSupported;
        }
    }

    static final class OwnershipException extends IOException {
        final int eresult;

        OwnershipException(int eresult, String message) {
            super(message);
            this.eresult = eresult;
        }
    }

    private static final class Packet {
        final int emsg;
        final long steamId;
        final int sessionId;
        final long jobIdTarget;
        final int headerEResult;
        final byte[] body;

        Packet(int emsg, long steamId, int sessionId, long jobIdTarget, int headerEResult, byte[] body) {
            this.emsg = emsg;
            this.steamId = steamId;
            this.sessionId = sessionId;
            this.jobIdTarget = jobIdTarget;
            this.headerEResult = headerEResult;
            this.body = body;
        }
    }

    private final SecureRandom rng = new SecureRandom();
    private final AtomicLong jobSeq = new AtomicLong(1);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object sendLock = new Object();
    private final Map<Long, CompletableFuture<Packet>> pendingJobs = new ConcurrentHashMap<>();
    private final Map<Integer, CompletableFuture<Packet>> pendingEmsgs = new ConcurrentHashMap<>();

    private SSLSocket socket;
    private DataInputStream in;
    private OutputStream out;
    private Thread readerThread;
    private Thread heartbeatThread;

    private volatile long steamId;
    private volatile int sessionId;
    private volatile int cellId;
    private volatile int heartbeatSeconds = 30;

    int getCellId() {
        return cellId;
    }

    long getSteamId() {
        return steamId;
    }

    boolean isConnected() {
        return !closed.get() && socket != null && !socket.isClosed();
    }

    void connectAndLogin(String accountName, String refreshToken, long savedSteamId, String language) throws IOException {
        List<String> endpoints = fetchCmEndpoints();
        if (endpoints.isEmpty()) {
            throw new IOException(SteamAuth.tr("Не удалось получить список серверов Steam CM", "Failed to fetch Steam CM server list"));
        }
        IOException lastErr = null;
        for (int i = 0; i < Math.min(6, endpoints.size()); i++) {
            String ep = endpoints.get(i);
            try {
                connectWebSocket(ep);
                break;
            } catch (IOException e) {
                lastErr = e;
                Log.w(TAG, "CM connect failed for " + ep + ": " + e.getMessage());
                closeSocketOnly();
            }
        }
        if (socket == null) {
            throw lastErr != null ? lastErr : new IOException(SteamAuth.tr("Не удалось подключиться к серверам Steam CM", "Failed to connect to Steam CM servers"));
        }

        startReader();

        long sid = savedSteamId != 0L ? savedSteamId : SteamProto.parseJwtSteamId(refreshToken);
        if (sid == 0L) {
            sid = (1L << 56) | (1L << 52) | (1L << 32); // Public Individual Desktop SteamID
        }
        this.steamId = sid;
        this.sessionId = 0;

        byte[] machineId = buildMachineId(accountName);
        SteamProto.Writer ipAddr = new SteamProto.Writer().fixed32(1, 0xBAADF00D);
        SteamProto.Writer logon = new SteamProto.Writer()
            .varint(1, PROTOCOL_VERSION)
            .varint(3, 0)
            .varint(5, CLIENT_PACKAGE_VERSION)
            .string(6, language != null && !language.isEmpty() ? language : "english")
            .varint(7, OS_WINDOWS_10)
            .bool(8, true)
            .message(11, ipAddr)
            .bytes(30, machineId)
            .varint(33, 2)
            .string(50, accountName)
            .string(96, "ForgedAlliance-Android")
            .bool(102, true)
            .string(108, refreshToken);

        CompletableFuture<Packet> logonFut = new CompletableFuture<>();
        pendingEmsgs.put(EMSG_CLIENT_LOGON_RESPONSE, logonFut);
        sendProto(EMSG_CLIENT_LOGON, 0L, null, logon.toByteArray());

        Packet resp = await(logonFut, 25_000, "Steam ClientLogon");
        int eresult = 2;
        int hb = 30;
        int cId = 0;
        SteamProto.Reader r = new SteamProto.Reader(resp.body);
        while (r.next()) {
            switch (r.field) {
                case 1: eresult = r.readInt32(); break;
                case 2:
                case 3:
                    int v = r.readInt32();
                    if (v > 0) hb = v;
                    break;
                case 7: cId = r.readInt32(); break;
                default: r.skip(); break;
            }
        }
        if (eresult != 1) {
            throw new IOException(SteamAuth.tr("Вход в Steam CM отклонён: ", "Steam CM logon rejected: ") + SteamAuth.describeEResult(eresult));
        }
        this.cellId = cId;
        this.heartbeatSeconds = Math.max(10, Math.min(hb, 60));
        startHeartbeat();
    }

    List<DepotInfo> getAppDepots(int appId) throws IOException {
        // 1. Request PICS access token (public apps return 0, which is fine)
        long accessToken = 0L;
        try {
            long tokJob = jobSeq.getAndIncrement();
            CompletableFuture<Packet> tokFut = new CompletableFuture<>();
            pendingJobs.put(tokJob, tokFut);
            pendingEmsgs.put(EMSG_CLIENT_PICS_ACCESS_TOKEN_RESPONSE, tokFut);
            byte[] tokReq = new SteamProto.Writer().varint(2, appId).toByteArray();
            sendProto(EMSG_CLIENT_PICS_ACCESS_TOKEN_REQUEST, tokJob, null, tokReq);
            Packet tokResp = await(tokFut, 15_000, "PICS access token");
            SteamProto.Reader tr = new SteamProto.Reader(tokResp.body);
            while (tr.next()) {
                if (tr.field == 3) {
                    SteamProto.Reader appTok = tr.readSubMessage();
                    int a = 0;
                    long t = 0L;
                    while (appTok.next()) {
                        if (appTok.field == 1) a = appTok.readInt32();
                        else if (appTok.field == 2) t = appTok.readInt64();
                        else appTok.skip();
                    }
                    if (a == appId) {
                        accessToken = t;
                    }
                } else {
                    tr.skip();
                }
            }
        } catch (IOException ignored) {
            // Public apps like 9420 work with accessToken = 0
        }

        // 2. Request PICS product info
        long job = jobSeq.getAndIncrement();
        CompletableFuture<Packet> infoFut = new CompletableFuture<>();
        pendingJobs.put(job, infoFut);
        pendingEmsgs.put(EMSG_CLIENT_PICS_PRODUCT_INFO_RESPONSE, infoFut);
        SteamProto.Writer appReq = new SteamProto.Writer().varint(1, appId);
        if (accessToken != 0L) {
            appReq.varint(2, accessToken);
        }
        byte[] req = new SteamProto.Writer()
            .message(2, appReq)
            .bool(3, false)
            .bool(7, true)
            .toByteArray();
        sendProto(EMSG_CLIENT_PICS_PRODUCT_INFO_REQUEST, job, null, req);

        Packet resp = await(infoFut, 25_000, "PICS product info");
        String vdfText = "";
        SteamProto.Reader r = new SteamProto.Reader(resp.body);
        while (r.next()) {
            if (r.field == 1) {
                SteamProto.Reader app = r.readSubMessage();
                int a = 0;
                byte[] buf = null;
                while (app.next()) {
                    if (app.field == 1) a = app.readInt32();
                    else if (app.field == 5) buf = app.readBytes();
                    else app.skip();
                }
                if (a == appId && buf != null) {
                    vdfText = new String(buf, StandardCharsets.UTF_8);
                }
            } else {
                r.skip();
            }
        }
        if (vdfText.isEmpty()) {
            throw new IOException(SteamAuth.tr("Steam не вернул метаданные игры AppID ", "Steam returned no product info for AppID ") + appId);
        }

        SteamProto.VdfNode root = SteamProto.parseVdf(vdfText);
        SteamProto.VdfNode appNode = root.get("appinfo");
        if (appNode == null) {
            appNode = root;
        }
        SteamProto.VdfNode depotsNode = appNode.get("depots");
        if (depotsNode == null) {
            throw new IOException(SteamAuth.tr("В метаданных AppID " + appId + " не найдены депо", "No depots found in AppID " + appId + " metadata"));
        }

        List<DepotInfo> depots = new ArrayList<>();
        for (SteamProto.VdfNode d : depotsNode.list()) {
            int depotId;
            try {
                depotId = Integer.parseInt(d.name);
            } catch (NumberFormatException ignored) {
                continue;
            }
            if (!d.str("depotfromapp").isEmpty() || "1".equals(d.str("sharedinstall"))) {
                continue;
            }
            SteamProto.VdfNode manifests = d.get("manifests");
            SteamProto.VdfNode pub = manifests != null ? manifests.get("public") : null;
            if (pub == null) continue;
            String gidStr = pub.str("gid");
            if (gidStr.isEmpty() && pub.value != null) {
                gidStr = pub.value; // older manifest format where public is directly the gid string
            }
            if (gidStr.isEmpty()) continue;
            long manifestId;
            try {
                manifestId = Long.parseUnsignedLong(gidStr.trim());
            } catch (NumberFormatException ignored) {
                continue;
            }
            long estSize = 0L;
            String sizeStr = pub.str("size");
            if (!sizeStr.isEmpty()) {
                try {
                    estSize = Long.parseLong(sizeStr.trim());
                } catch (NumberFormatException ignored) {
                }
            }
            SteamProto.VdfNode cfg = d.get("config");
            String lang = cfg != null ? cfg.str("language").toLowerCase(Locale.ROOT) : "";
            String osList = cfg != null ? cfg.str("oslist").toLowerCase(Locale.ROOT) : "";
            if (!osList.isEmpty() && !osList.contains("windows")) {
                continue;
            }
            depots.add(new DepotInfo(depotId, manifestId, estSize, lang, osList));
        }
        Collections.sort(depots, Comparator.comparingInt(a -> a.depotId));
        return depots;
    }

    byte[] getDepotDecryptionKey(int appId, int depotId) throws IOException {
        long job = jobSeq.getAndIncrement();
        CompletableFuture<Packet> fut = new CompletableFuture<>();
        pendingJobs.put(job, fut);
        pendingEmsgs.put(EMSG_CLIENT_GET_DEPOT_DECRYPTION_KEY_RESPONSE, fut);

        byte[] req = new SteamProto.Writer()
            .varint(1, depotId)
            .varint(2, appId)
            .toByteArray();
        sendProto(EMSG_CLIENT_GET_DEPOT_DECRYPTION_KEY, job, null, req);

        Packet resp = await(fut, 20_000, "Depot decryption key " + depotId);
        int eresult = 2;
        byte[] key = null;
        SteamProto.Reader r = new SteamProto.Reader(resp.body);
        while (r.next()) {
            switch (r.field) {
                case 1: eresult = r.readInt32(); break;
                case 3: key = r.readBytes(); break;
                default: r.skip(); break;
            }
        }
        if (eresult == 15 || eresult == 42 || eresult == 8) {
            throw new OwnershipException(eresult,
                SteamAuth.tr(
                    "На этом аккаунте Steam не найдена лицензия на Supreme Commander: Forged Alliance (депо " + depotId + ", EResult " + eresult + ").",
                    "This Steam account does not own Supreme Commander: Forged Alliance (depot " + depotId + ", EResult " + eresult + ")."));
        }
        if (eresult != 1 || key == null || key.length != 32) {
            throw new IOException(SteamAuth.tr("Не удалось получить ключ депо ", "Failed to fetch depot key ") + depotId + " (EResult " + eresult + ")");
        }
        return key;
    }

    List<CdnServer> getContentServers(int appId) throws IOException {
        byte[] req = new SteamProto.Writer()
            .varint(1, cellId)
            .varint(2, 24)
            .toByteArray();
        Packet resp = callServiceMethod("ContentServerDirectory.GetServersForSteamPipe#1", req, 20_000);
        List<CdnServer> servers = new ArrayList<>();
        SteamProto.Reader r = new SteamProto.Reader(resp.body);
        while (r.next()) {
            if (r.field == 1) {
                SteamProto.Reader s = r.readSubMessage();
                String type = "";
                float wload = 999f;
                boolean chinaOnly = false;
                String host = "";
                String vhost = "";
                boolean useProxy = false;
                String httpsSupport = "";
                List<Integer> allowedApps = new ArrayList<>();
                while (s.next()) {
                    switch (s.field) {
                        case 1: type = s.readString(); break;
                        case 5: wload = s.readFloat(); break;
                        case 7: chinaOnly = s.readBool(); break;
                        case 8: host = s.readString(); break;
                        case 9: vhost = s.readString(); break;
                        case 10: useProxy = s.readBool(); break;
                        case 12: httpsSupport = s.readString(); break;
                        case 13: allowedApps.add(s.readInt32()); break;
                        default: s.skip(); break;
                    }
                }
                if (host.isEmpty() || chinaOnly || useProxy) continue;
                if (!("SteamCache".equalsIgnoreCase(type) || "CDN".equalsIgnoreCase(type)
                    || "OpenCache".equalsIgnoreCase(type))) {
                    continue;
                }
                if (!allowedApps.isEmpty() && !allowedApps.contains(appId)) continue;
                boolean mandatory = "mandatory".equalsIgnoreCase(httpsSupport);
                boolean supported = mandatory || "optional".equalsIgnoreCase(httpsSupport);
                servers.add(new CdnServer(host, vhost, type, wload, mandatory, supported));
            } else {
                r.skip();
            }
        }
        Collections.sort(servers, (a, b) -> {
            int cmp = Float.compare(a.weightedLoad, b.weightedLoad);
            if (cmp != 0) return cmp;
            return Boolean.compare(b.httpsSupported, a.httpsSupported);
        });
        return servers;
    }

    long getManifestRequestCode(int appId, int depotId, long manifestId) throws IOException {
        byte[] req = new SteamProto.Writer()
            .varint(1, appId)
            .varint(2, depotId)
            .varint(3, manifestId)
            .string(4, "public")
            .toByteArray();
        Packet resp = callServiceMethod("ContentServerDirectory.GetManifestRequestCode#1", req, 20_000);
        long code = 0L;
        SteamProto.Reader r = new SteamProto.Reader(resp.body);
        while (r.next()) {
            if (r.field == 1) code = r.readInt64();
            else r.skip();
        }
        if (code == 0L) {
            throw new IOException(SteamAuth.tr("Steam не выдал код доступа к манифесту депо ", "Steam denied manifest request code for depot ") + depotId
                + " (EResult " + resp.headerEResult + ")");
        }
        return code;
    }

    private Packet callServiceMethod(String methodName, byte[] body, long timeoutMs) throws IOException {
        long job = jobSeq.getAndIncrement();
        CompletableFuture<Packet> fut = new CompletableFuture<>();
        pendingJobs.put(job, fut);
        sendProto(EMSG_SERVICE_METHOD_CALL_FROM_CLIENT, job, methodName, body);
        Packet resp = await(fut, timeoutMs, methodName);
        if (resp.headerEResult != 1 && resp.headerEResult != 0) {
            throw new IOException(methodName + " failed: " + SteamAuth.describeEResult(resp.headerEResult));
        }
        return resp;
    }

    private Packet await(CompletableFuture<Packet> fut, long timeoutMs, String what) throws IOException {
        try {
            return fut.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            throw new IOException(SteamAuth.tr("Таймаут или обрыв при запросе ", "Timeout or disconnect during ") + what + ": " + e.getMessage(), e);
        }
    }

    private void sendProto(int emsg, long jobIdSource, String targetJobName, byte[] body) throws IOException {
        SteamProto.Writer hdr = new SteamProto.Writer();
        if (steamId != 0L) hdr.fixed64(1, steamId);
        if (sessionId != 0) hdr.varint(2, sessionId);
        if (jobIdSource != 0L) hdr.fixed64(10, jobIdSource);
        if (targetJobName != null && !targetJobName.isEmpty()) hdr.string(12, targetJobName);
        byte[] hdrBytes = hdr.toByteArray();

        ByteArrayOutputStream pkt = new ByteArrayOutputStream(8 + hdrBytes.length + body.length);
        writeInt32LE(pkt, emsg | PROTO_MASK);
        writeInt32LE(pkt, hdrBytes.length);
        pkt.write(hdrBytes);
        pkt.write(body);
        sendWsFrame(0x02, pkt.toByteArray());
    }

    private void startReader() {
        readerThread = new Thread(() -> {
            try {
                while (!closed.get()) {
                    byte[] payload = readWsMessage();
                    if (payload == null) break;
                    dispatchPacket(payload, 0, payload.length);
                }
            } catch (Throwable t) {
                if (!closed.get()) {
                    Log.w(TAG, "CM reader ended: " + t.getMessage());
                }
            } finally {
                failAllPending(new IOException(SteamAuth.tr("Соединение с Steam CM закрыто", "Steam CM connection closed")));
            }
        }, "SteamCM-Reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    private void startHeartbeat() {
        heartbeatThread = new Thread(() -> {
            while (!closed.get()) {
                try {
                    Thread.sleep(heartbeatSeconds * 1000L);
                    if (closed.get()) break;
                    sendProto(EMSG_CLIENT_HEARTBEAT, 0L, null, new byte[0]);
                } catch (InterruptedException e) {
                    break;
                } catch (IOException e) {
                    break;
                }
            }
        }, "SteamCM-Heartbeat");
        heartbeatThread.setDaemon(true);
        heartbeatThread.start();
    }

    private void dispatchPacket(byte[] data, int off, int len) throws IOException {
        if (len < 8) return;
        int rawEmsg = readInt32LE(data, off);
        if ((rawEmsg & PROTO_MASK) == 0) {
            return; // Ignore non-protobuf legacy messages
        }
        int emsg = rawEmsg & ~PROTO_MASK;
        int hdrLen = readInt32LE(data, off + 4);
        if (hdrLen < 0 || 8 + hdrLen > len) return;

        long hSteamId = 0L;
        int hSessionId = 0;
        long hJobTarget = -1L;
        int hEResult = 1;
        SteamProto.Reader hr = new SteamProto.Reader(data, off + 8, hdrLen);
        while (hr.next()) {
            switch (hr.field) {
                case 1: hSteamId = hr.readFixed64(); break;
                case 2: hSessionId = hr.readInt32(); break;
                case 11: hJobTarget = hr.readFixed64(); break;
                case 13: hEResult = hr.readInt32(); break;
                default: hr.skip(); break;
            }
        }
        if (hSteamId != 0L) this.steamId = hSteamId;
        if (hSessionId != 0) this.sessionId = hSessionId;

        int bodyOff = off + 8 + hdrLen;
        int bodyLen = len - 8 - hdrLen;
        byte[] body = new byte[bodyLen];
        System.arraycopy(data, bodyOff, body, 0, bodyLen);

        if (emsg == EMSG_MULTI) {
            int unzippedSize = 0;
            byte[] inner = null;
            SteamProto.Reader mr = new SteamProto.Reader(body);
            while (mr.next()) {
                if (mr.field == 1) unzippedSize = mr.readInt32();
                else if (mr.field == 2) inner = mr.readBytes();
                else mr.skip();
            }
            if (inner == null) return;
            if (unzippedSize > 0) {
                inner = gunzip(inner);
            }
            int pos = 0;
            while (pos + 4 <= inner.length) {
                int subLen = readInt32LE(inner, pos);
                pos += 4;
                if (subLen <= 0 || pos + subLen > inner.length) break;
                dispatchPacket(inner, pos, subLen);
                pos += subLen;
            }
            return;
        }

        Packet pkt = new Packet(emsg, hSteamId, hSessionId, hJobTarget, hEResult, body);
        if (hJobTarget != -1L && hJobTarget != 0L) {
            CompletableFuture<Packet> jobFut = pendingJobs.remove(hJobTarget);
            if (jobFut != null) {
                pendingEmsgs.remove(emsg, jobFut);
                jobFut.complete(pkt);
                return;
            }
        }
        CompletableFuture<Packet> emsgFut = pendingEmsgs.remove(emsg);
        if (emsgFut != null) {
            emsgFut.complete(pkt);
        }
    }

    private void failAllPending(IOException ex) {
        for (CompletableFuture<Packet> f : pendingJobs.values()) {
            f.completeExceptionally(ex);
        }
        pendingJobs.clear();
        for (CompletableFuture<Packet> f : pendingEmsgs.values()) {
            f.completeExceptionally(ex);
        }
        pendingEmsgs.clear();
    }

    // -------------------------------------------------------------------------
    // RFC 6455 Binary WebSocket over TLS
    // -------------------------------------------------------------------------

    private List<String> fetchCmEndpoints() throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(
            "https://api.steampowered.com/ISteamDirectory/GetCMListForConnect/v1/?cellid=0&cmtype=websockets&maxcount=15")
            .openConnection();
        conn.setConnectTimeout(12_000);
        conn.setReadTimeout(12_000);
        conn.setRequestProperty("User-Agent", "Valve/Steam HTTP Client 1.0");
        try {
            if (conn.getResponseCode() != 200) {
                throw new IOException("GetCMListForConnect HTTP " + conn.getResponseCode());
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (InputStream is = conn.getInputStream()) {
                byte[] tmp = new byte[4096];
                for (int n; (n = is.read(tmp)) > 0; ) baos.write(tmp, 0, n);
            }
            JSONObject root = new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
            JSONArray list = root.getJSONObject("response").getJSONArray("serverlist");
            List<JSONObject> items = new ArrayList<>();
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.getJSONObject(i);
                if (!"steamchina".equalsIgnoreCase(o.optString("realm", ""))) {
                    items.add(o);
                }
            }
            Collections.sort(items, (a, b) -> {
                // Prefer port 443 endpoints slightly when available, otherwise lowest weighted load
                return Double.compare(a.optDouble("wtd_load", 999.0), b.optDouble("wtd_load", 999.0));
            });
            List<String> out = new ArrayList<>();
            for (JSONObject o : items) {
                String ep = o.optString("endpoint", "").trim();
                if (!ep.isEmpty()) out.add(ep);
            }
            return out;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Invalid CM list JSON: " + e.getMessage(), e);
        } finally {
            conn.disconnect();
        }
    }

    private void connectWebSocket(String endpoint) throws IOException {
        int colon = endpoint.lastIndexOf(':');
        String host = colon > 0 ? endpoint.substring(0, colon) : endpoint;
        int port = colon > 0 ? Integer.parseInt(endpoint.substring(colon + 1)) : 443;

        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket s = (SSLSocket) factory.createSocket();
        s.connect(new InetSocketAddress(host, port), 10_000);
        s.setSoTimeout(90_000);
        s.setTcpNoDelay(true);
        s.startHandshake();

        OutputStream os = s.getOutputStream();
        DataInputStream dis = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));

        byte[] keyRaw = new byte[16];
        rng.nextBytes(keyRaw);
        String wsKey = Base64.encodeToString(keyRaw, Base64.NO_WRAP);
        String req = "GET /cmsocket/ HTTP/1.1\r\n"
            + "Host: " + host + ":" + port + "\r\n"
            + "Upgrade: websocket\r\n"
            + "Connection: Upgrade\r\n"
            + "Sec-WebSocket-Key: " + wsKey + "\r\n"
            + "Sec-WebSocket-Version: 13\r\n"
            + "User-Agent: Valve/Steam HTTP Client 1.0\r\n\r\n";
        os.write(req.getBytes(StandardCharsets.US_ASCII));
        os.flush();

        String statusLine = readHttpLine(dis);
        if (statusLine == null || !statusLine.contains("101")) {
            s.close();
            throw new IOException("WebSocket handshake rejected: " + statusLine);
        }
        while (true) {
            String line = readHttpLine(dis);
            if (line == null || line.isEmpty()) break;
        }
        this.socket = s;
        this.in = dis;
        this.out = os;
    }

    private static String readHttpLine(DataInputStream dis) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int prev = -1;
        while (true) {
            int b = dis.read();
            if (b < 0) return buf.size() == 0 ? null : new String(buf.toByteArray(), StandardCharsets.US_ASCII);
            if (b == '\n') {
                byte[] arr = buf.toByteArray();
                int len = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                return new String(arr, 0, len, StandardCharsets.US_ASCII);
            }
            buf.write(b);
            prev = b;
        }
    }

    private void sendWsFrame(int opcode, byte[] payload) throws IOException {
        synchronized (sendLock) {
            if (out == null || closed.get()) {
                throw new IOException("WebSocket is closed");
            }
            byte[] mask = new byte[4];
            rng.nextBytes(mask);
            out.write(0x80 | (opcode & 0x0F));
            int len = payload.length;
            if (len < 126) {
                out.write(0x80 | len);
            } else if (len < 65536) {
                out.write(0x80 | 126);
                out.write((len >>> 8) & 0xFF);
                out.write(len & 0xFF);
            } else {
                out.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) {
                    out.write((int) (((long) len >>> (8 * i)) & 0xFF));
                }
            }
            out.write(mask);
            byte[] masked = new byte[len];
            for (int i = 0; i < len; i++) {
                masked[i] = (byte) (payload[i] ^ mask[i & 3]);
            }
            out.write(masked);
            out.flush();
        }
    }

    private byte[] readWsMessage() throws IOException {
        ByteArrayOutputStream assembled = null;
        while (!closed.get()) {
            int b0;
            try {
                b0 = in.readUnsignedByte();
            } catch (EOFException e) {
                return null;
            }
            int b1 = in.readUnsignedByte();
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                len = in.readUnsignedShort();
            } else if (len == 127) {
                len = in.readLong();
            }
            if (len < 0 || len > (64L << 20)) {
                throw new IOException("Invalid WebSocket frame length: " + len);
            }
            byte[] maskKey = null;
            if (masked) {
                maskKey = new byte[4];
                in.readFully(maskKey);
            }
            byte[] frame = new byte[(int) len];
            in.readFully(frame);
            if (masked) {
                for (int i = 0; i < frame.length; i++) {
                    frame[i] ^= maskKey[i & 3];
                }
            }
            if (opcode == 0x09) { // Ping -> Pong
                sendWsFrame(0x0A, frame);
                continue;
            }
            if (opcode == 0x0A) { // Pong
                continue;
            }
            if (opcode == 0x08) { // Close
                return null;
            }
            if (fin && assembled == null) {
                return frame;
            }
            if (assembled == null) {
                assembled = new ByteArrayOutputStream(frame.length * 2);
            }
            assembled.write(frame);
            if (fin) {
                return assembled.toByteArray();
            }
        }
        return null;
    }

    private static byte[] gunzip(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length * 2);
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(data))) {
            byte[] buf = new byte[16384];
            for (int n; (n = gis.read(buf)) > 0; ) {
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static byte[] buildMachineId(String accountName) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-1");
            byte[] h = sha.digest(("scfa-android:" + accountName).getBytes(StandardCharsets.UTF_8));
            return h;
        } catch (Exception e) {
            return new byte[20];
        }
    }

    private static void writeInt32LE(OutputStream os, int v) throws IOException {
        os.write(v & 0xFF);
        os.write((v >>> 8) & 0xFF);
        os.write((v >>> 16) & 0xFF);
        os.write((v >>> 24) & 0xFF);
    }

    private static int readInt32LE(byte[] b, int off) {
        return (b[off] & 0xFF)
            | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16)
            | ((b[off + 3] & 0xFF) << 24);
    }

    private void closeSocketOnly() {
        try {
            if (socket != null) socket.close();
        } catch (Throwable ignored) {
        }
        socket = null;
        in = null;
        out = null;
    }

    @Override
    public void close() {
        closed.set(true);
        closeSocketOnly();
        if (heartbeatThread != null) heartbeatThread.interrupt();
        if (readerThread != null) readerThread.interrupt();
        failAllPending(new IOException("Steam CM closed"));
    }
}
