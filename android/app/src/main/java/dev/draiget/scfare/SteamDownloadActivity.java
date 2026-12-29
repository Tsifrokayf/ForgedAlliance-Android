package dev.draiget.scfare;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.format.Formatter;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.io.File;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * Steam Login & SteamPipe Download screen for Supreme Commander: Forged Alliance (AppID 9420):
 *  - QR code sign-in (with "Open in Steam app" deep-link & live scan detection)
 *  - Username / password sign-in with RSA encryption + Steam Guard 2FA code & push confirmation
 *  - Persistent Steam token (remembers login across launches)
 *  - Russian / English depot selector, live progress bar, speed MB/s, ETA, background download service sync
 */
public final class SteamDownloadActivity extends Activity {
    private static final int REQ_NOTIF = 0x51a;

    private static final int COL_BG = 0xFF0A1118;
    private static final int COL_CARD = 0xFF101B26;
    private static final int COL_LINE = 0xFF1E3448;
    private static final int COL_TEXT = 0xFFE6EDF3;
    private static final int COL_MUTED = 0xFF8CA0B3;
    private static final int COL_ACCENT = 0xFF38BDF8;
    private static final int COL_GOOD = 0xFF4ADE80;
    private static final int COL_WARN = 0xFFFACC15;
    private static final int COL_BAD = 0xFFF87171;

    private final Handler ui = new Handler(Looper.getMainLooper());

    // Auth UI
    private TextView accountBadge;
    private Button logoutBtn;
    private LinearLayout loginContainer;
    private Button tabQrBtn;
    private Button tabPassBtn;
    private LinearLayout qrPanel;
    private ImageView qrImage;
    private Button openSteamBtn;
    private Button refreshQrBtn;
    private LinearLayout passPanel;
    private EditText userEdit;
    private EditText passEdit;
    private Button loginSubmitBtn;
    private LinearLayout guardRow;
    private EditText guardCodeEdit;
    private Button guardSubmitBtn;
    private TextView authStatusView;

    // Download UI
    private Button langRuBtn;
    private Button langEnBtn;
    private TextView destInfoView;
    private TextView stageView;
    private ProgressBar progressBar;
    private TextView statsView;
    private TextView fileView;
    private Button mainActionBtn;
    private Button doneBtn;

    // State
    private boolean uiRu = false;
    private boolean qrMode = true;

    private String t(String ruText, String enText) {
        return uiRu ? ruText : enText;
    }
    private String selectedLang = "russian";
    private volatile SteamAuth.AuthSession activeAuth;
    private volatile int pendingGuardType = SteamAuth.GUARD_DEVICE_CODE;
    private volatile boolean pollingAuth = false;
    private volatile boolean qrRequestInFlight = false;
    private String lastQrUrl = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        uiRu = UpdateChecker.isRussian(this);
        SteamAuth.setUiRussian(uiRu);
        selectedLang = uiRu ? "russian" : "english";
        buildUi();
        refreshAuthUi();
        syncDownloadUi();
        ui.postDelayed(dlPollTick, 500L);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAuthUi();
        syncDownloadUi();
    }

    @Override
    protected void onDestroy() {
        pollingAuth = false;
        ui.removeCallbacks(authPollTick);
        ui.removeCallbacks(dlPollTick);
        super.onDestroy();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COL_BG);

        // Top bar
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xFF0D1620);
        bar.setPadding(dp(14), dp(8), dp(14), dp(8));

        Button backBtn = makeButton(t("← Назад", "← Back"), 0xFF172636, COL_LINE, COL_TEXT, 12f);
        backBtn.setOnClickListener(v -> finish());
        bar.addView(backBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));

        TextView title = new TextView(this);
        title.setText(t("СКАЧАТЬ ИЗ STEAM  •  Supreme Commander: Forged Alliance (9420)",
            "STEAM DOWNLOAD  •  Supreme Commander: Forged Alliance (9420)"));
        title.setTextColor(COL_TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        title.setPadding(dp(12), 0, dp(8), 0);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(title, tlp);

        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(makeDivider(1));

        // Main two-column scrollable area
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);

        LinearLayout cols = new LinearLayout(this);
        cols.setOrientation(LinearLayout.HORIZONTAL);
        cols.setPadding(dp(14), dp(12), dp(14), dp(12));

        // Left card: Steam Auth
        LinearLayout leftCard = makeCard();
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.48f);
        leftLp.rightMargin = dp(10);
        buildAuthCard(leftCard);
        cols.addView(leftCard, leftLp);

        // Right card: Game Download
        LinearLayout rightCard = makeCard();
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.52f);
        buildDownloadCard(rightCard);
        cols.addView(rightCard, rightLp);

        scroll.addView(cols, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets clear = insets.getInsets(
                android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
            bar.setPadding(dp(14) + clear.left, dp(8) + clear.top, dp(14) + clear.right, dp(8));
            scroll.setPadding(clear.left, 0, clear.right, clear.bottom);
            return insets;
        });
        setContentView(root);
    }

    private void buildAuthCard(LinearLayout card) {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView h = makeSection(t("АККАУНТ STEAM", "STEAM ACCOUNT"));
        header.addView(h, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        logoutBtn = makeButton(t("Выйти", "Sign out"), 0xFF2B1A1D, 0xFF7F1D1D, COL_BAD, 11f);
        logoutBtn.setVisibility(View.GONE);
        logoutBtn.setOnClickListener(v -> {
            if (SteamDownloadService.isRunning()) {
                Toast.makeText(this, t("Сначала остановите активную загрузку", "Stop the active download first"), Toast.LENGTH_SHORT).show();
                return;
            }
            pollingAuth = false;
            ui.removeCallbacks(authPollTick);
            activeAuth = null;
            SteamAuth.clearSession(this);
            lastQrUrl = "";
            refreshAuthUi();
        });
        header.addView(logoutBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)));
        card.addView(header);

        accountBadge = new TextView(this);
        accountBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        accountBadge.setPadding(0, dp(6), 0, dp(6));
        card.addView(accountBadge);

        loginContainer = new LinearLayout(this);
        loginContainer.setOrientation(LinearLayout.VERTICAL);

        // Tabs: QR / Password
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabQrBtn = makeButton(t("QR-код", "QR Code"), 0xFF15384B, COL_ACCENT, COL_TEXT, 12f);
        tabPassBtn = makeButton(t("Логин и пароль", "Username & Password"), 0xFF14212E, COL_LINE, COL_MUTED, 12f);
        tabQrBtn.setOnClickListener(v -> switchAuthMode(true));
        tabPassBtn.setOnClickListener(v -> switchAuthMode(false));

        LinearLayout.LayoutParams tb1 = new LinearLayout.LayoutParams(0, dp(34), 1f);
        tb1.rightMargin = dp(6);
        tabs.addView(tabQrBtn, tb1);
        tabs.addView(tabPassBtn, new LinearLayout.LayoutParams(0, dp(34), 1f));
        loginContainer.addView(tabs);

        // QR Panel
        qrPanel = new LinearLayout(this);
        qrPanel.setOrientation(LinearLayout.VERTICAL);
        qrPanel.setGravity(Gravity.CENTER_HORIZONTAL);
        qrPanel.setPadding(0, dp(6), 0, dp(2));

        qrImage = new ImageView(this);
        qrImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qrImage.setVisibility(View.GONE);
        int qrBox = dp(152);
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(qrBox, qrBox);
        qLp.bottomMargin = dp(6);
        qrPanel.addView(qrImage, qLp);

        LinearLayout qrActions = new LinearLayout(this);
        qrActions.setOrientation(LinearLayout.HORIZONTAL);
        qrActions.setGravity(Gravity.CENTER);

        openSteamBtn = makeButton(t("Открыть в Steam", "Open in Steam"), 0xFF1D4ED8, 0xFF60A5FA, Color.WHITE, 11.5f);
        openSteamBtn.setVisibility(View.GONE);
        openSteamBtn.setOnClickListener(v -> openChallengeInSteam());

        refreshQrBtn = makeButton(t("Получить QR-код", "Get QR Code"), 0xFF15384B, COL_ACCENT, COL_TEXT, 11.5f);
        refreshQrBtn.setOnClickListener(v -> startQrLogin());

        LinearLayout.LayoutParams qa1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        qa1.rightMargin = dp(8);
        qrActions.addView(openSteamBtn, qa1);
        qrActions.addView(refreshQrBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));
        qrPanel.addView(qrActions);
        loginContainer.addView(qrPanel);

        // Password Panel
        passPanel = new LinearLayout(this);
        passPanel.setOrientation(LinearLayout.VERTICAL);
        passPanel.setPadding(0, dp(10), 0, dp(4));
        passPanel.setVisibility(View.GONE);

        userEdit = makeEditText(t("Логин Steam", "Steam Username"), false);
        passEdit = makeEditText(t("Пароль", "Password"), true);
        LinearLayout.LayoutParams edLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        edLp.bottomMargin = dp(8);
        passPanel.addView(userEdit, edLp);
        passPanel.addView(passEdit, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));

        loginSubmitBtn = makeButton(t("Войти в Steam", "Sign in to Steam"), 0xFF0E4B68, COL_ACCENT, Color.WHITE, 12.5f);
        loginSubmitBtn.setOnClickListener(v -> startPasswordLogin());
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38));
        subLp.topMargin = dp(8);
        passPanel.addView(loginSubmitBtn, subLp);

        // Inline 2FA row
        guardRow = new LinearLayout(this);
        guardRow.setOrientation(LinearLayout.HORIZONTAL);
        guardRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams gRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gRowLp.topMargin = dp(8);
        guardCodeEdit = makeEditText(t("Код Steam Guard", "Steam Guard Code"), false);
        guardCodeEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        guardSubmitBtn = makeButton(t("Отправить", "Submit"), 0xFF14532D, COL_GOOD, Color.WHITE, 12f);
        guardSubmitBtn.setOnClickListener(v -> submitGuardCode());
        LinearLayout.LayoutParams gcLp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        gcLp.rightMargin = dp(6);
        guardRow.addView(guardCodeEdit, gcLp);
        guardRow.addView(guardSubmitBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));
        passPanel.addView(guardRow, gRowLp);

        loginContainer.addView(passPanel);

        authStatusView = new TextView(this);
        authStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        authStatusView.setTextColor(COL_MUTED);
        authStatusView.setPadding(0, dp(8), 0, 0);
        authStatusView.setText(t("Нажмите «Получить QR-код» или войдите по логину и паролю.",
            "Tap \"Get QR Code\" or sign in with your Steam username & password."));
        loginContainer.addView(authStatusView);

        card.addView(loginContainer);
    }

    private void buildDownloadCard(LinearLayout card) {
        card.addView(makeSection(t("ЗАГРУЗКА ИГРЫ (STEAMPIPE)", "GAME DOWNLOAD (STEAMPIPE)")));

        TextView note = new TextView(this);
        note.setText(t(
            "Для скачивания нужна купленная копия Supreme Commander: Forged Alliance в Steam. "
                + "Загрузка работает в фоне с прогрессом в шторке и автодокачкой при обрыве связи.",
            "Requires an owned copy of Supreme Commander: Forged Alliance on Steam (AppID 9420). "
                + "Downloads in the background with notification progress and automatic SHA-1 resume on disconnect."));
        note.setTextColor(COL_MUTED);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        note.setPadding(0, dp(6), 0, dp(10));
        card.addView(note);

        // Language selector row
        LinearLayout langRow = new LinearLayout(this);
        langRow.setOrientation(LinearLayout.HORIZONTAL);
        langRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView langLabel = new TextView(this);
        langLabel.setText(t("Язык озвучки/текста:", "Game audio & text language:"));
        langLabel.setTextColor(COL_TEXT);
        langLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        langRow.addView(langLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        langRuBtn = makeButton("Русский", 0xFF15384B, COL_ACCENT, COL_TEXT, 11.5f);
        langEnBtn = makeButton("English", 0xFF14212E, COL_LINE, COL_MUTED, 11.5f);
        langRuBtn.setOnClickListener(v -> { selectedLang = "russian"; updateLangChips(); });
        langEnBtn.setOnClickListener(v -> { selectedLang = "english"; updateLangChips(); });
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
        l1.rightMargin = dp(6);
        langRow.addView(langRuBtn, l1);
        langRow.addView(langEnBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)));
        card.addView(langRow);
        updateLangChips();

        destInfoView = new TextView(this);
        destInfoView.setTextColor(COL_MUTED);
        destInfoView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        destInfoView.setPadding(0, dp(8), 0, dp(8));
        updateDestInfo();
        card.addView(destInfoView);

        stageView = new TextView(this);
        stageView.setTextColor(COL_TEXT);
        stageView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        stageView.setText(t("Готово к загрузке.", "Ready to download."));
        card.addView(stageView);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        pbLp.topMargin = dp(6);
        pbLp.bottomMargin = dp(6);
        card.addView(progressBar, pbLp);

        statsView = new TextView(this);
        statsView.setTextColor(COL_ACCENT);
        statsView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        card.addView(statsView);

        fileView = new TextView(this);
        fileView.setTextColor(COL_MUTED);
        fileView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        fileView.setMaxLines(2);
        fileView.setPadding(0, dp(2), 0, dp(10));
        card.addView(fileView);

        mainActionBtn = makeButton(t("Скачать из Steam", "Download from Steam"), 0xFF0E4B68, COL_ACCENT, Color.WHITE, 13f);
        mainActionBtn.setOnClickListener(v -> onMainDownloadClicked());
        card.addView(mainActionBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)));

        doneBtn = makeButton(t("Готово — вернуться к запуску", "Done — back to setup"), 0xFF14532D, COL_GOOD, Color.WHITE, 12.5f);
        doneBtn.setVisibility(View.GONE);
        doneBtn.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38));
        dLp.topMargin = dp(8);
        card.addView(doneBtn, dLp);
    }

    private void switchAuthMode(boolean toQr) {
        qrMode = toQr;
        styleButton(tabQrBtn, toQr ? 0xFF15384B : 0xFF14212E, toQr ? COL_ACCENT : COL_LINE, toQr ? COL_TEXT : COL_MUTED);
        styleButton(tabPassBtn, !toQr ? 0xFF15384B : 0xFF14212E, !toQr ? COL_ACCENT : COL_LINE, !toQr ? COL_TEXT : COL_MUTED);
        qrPanel.setVisibility(toQr ? View.VISIBLE : View.GONE);
        passPanel.setVisibility(toQr ? View.GONE : View.VISIBLE);
    }

    private void updateLangChips() {
        boolean ru = "russian".equals(selectedLang);
        styleButton(langRuBtn, ru ? 0xFF15384B : 0xFF14212E, ru ? COL_ACCENT : COL_LINE, ru ? COL_TEXT : COL_MUTED);
        styleButton(langEnBtn, !ru ? 0xFF15384B : 0xFF14212E, !ru ? COL_ACCENT : COL_LINE, !ru ? COL_TEXT : COL_MUTED);
    }

    private void updateDestInfo() {
        File fa = GameFiles.fa(this);
        long avail = GameFiles.storageAccessible(this) ? GameFiles.availableBytes(GameFiles.home(this)) : -1L;
        String free = avail >= 0 ? (t(" • Свободно: ", " • Free: ") + Formatter.formatShortFileSize(this, avail)) : "";
        destInfoView.setText(t("Папка: ", "Folder: ") + fa.getPath() + free);
    }

    private void refreshAuthUi() {
        SteamAuth.SavedSession session = SteamAuth.loadSession(this);
        if (session.isValid()) {
            accountBadge.setTextColor(COL_GOOD);
            accountBadge.setText(t("✓ Вход выполнен: ", "✓ Signed in: ") + session.accountName
                + t(" (токен сохранён)", " (token saved)"));
            logoutBtn.setVisibility(View.VISIBLE);
            loginContainer.setVisibility(View.GONE);
        } else {
            accountBadge.setTextColor(COL_MUTED);
            accountBadge.setText(t("Вход в Steam не выполнен", "Not signed in to Steam"));
            logoutBtn.setVisibility(View.GONE);
            loginContainer.setVisibility(View.VISIBLE);
        }
    }

    // =========================================================================
    // Auth Actions (QR + Password + 2FA)
    // =========================================================================

    private void startQrLogin() {
        if (qrRequestInFlight) return;
        qrRequestInFlight = true;
        pollingAuth = false;
        ui.removeCallbacks(authPollTick);
        hideKeyboard();
        authStatusView.setTextColor(COL_ACCENT);
        authStatusView.setText(t("Подключение к Steam и запрос QR-кода...", "Connecting to Steam and requesting QR code..."));

        new Thread(() -> {
            try {
                SteamAuth.AuthSession sess = SteamAuth.beginQrLogin();
                activeAuth = sess;
                ui.post(() -> {
                    qrRequestInFlight = false;
                    if (isFinishing() || isDestroyed()) return;
                    renderQrChallenge(sess.challengeUrl);
                    authStatusView.setTextColor(COL_ACCENT);
                    authStatusView.setText(t("Отсканируйте QR в приложении Steam или нажмите «Открыть в Steam».",
                        "Scan the QR code in the Steam app or tap \"Open in Steam\"."));
                    refreshQrBtn.setText(t("Обновить QR", "Refresh QR"));
                    pollingAuth = true;
                    ui.postDelayed(authPollTick, 1800L);
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : t.toString();
                ui.post(() -> {
                    qrRequestInFlight = false;
                    if (isFinishing() || isDestroyed()) return;
                    authStatusView.setTextColor(COL_BAD);
                    authStatusView.setText(t("Не удалось получить QR: ", "Failed to fetch QR: ") + msg);
                });
            }
        }, "SteamAuth-QR").start();
    }

    private void renderQrChallenge(String url) {
        if (url == null || url.isEmpty()) return;
        lastQrUrl = url;
        Bitmap bmp = generateQrBitmap(url, dp(200));
        if (bmp != null) {
            qrImage.setPadding(dp(8), dp(8), dp(8), dp(8));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.WHITE);
            bg.setCornerRadius(dp(10));
            qrImage.setBackground(bg);
            BitmapDrawable bd = new BitmapDrawable(getResources(), bmp);
            bd.setFilterBitmap(false);
            qrImage.setImageDrawable(bd);
            qrImage.setVisibility(View.VISIBLE);
            openSteamBtn.setVisibility(View.VISIBLE);
        }
    }

    private void openChallengeInSteam() {
        if (lastQrUrl == null || lastQrUrl.isEmpty()) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(lastQrUrl)));
        } catch (Throwable e) {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Steam QR", lastQrUrl));
            }
            Toast.makeText(this, t("Ссылка скопирована в буфер обмена", "Link copied to clipboard"), Toast.LENGTH_SHORT).show();
        }
    }

    private void startPasswordLogin() {
        String user = userEdit.getText() != null ? userEdit.getText().toString().trim() : "";
        String pass = passEdit.getText() != null ? passEdit.getText().toString() : "";
        if (user.isEmpty() || pass.isEmpty()) {
            authStatusView.setTextColor(COL_BAD);
            authStatusView.setText(t("Введите логин и пароль Steam.", "Enter your Steam username and password."));
            return;
        }
        hideKeyboard();
        pollingAuth = false;
        ui.removeCallbacks(authPollTick);
        guardRow.setVisibility(View.GONE);
        loginSubmitBtn.setEnabled(false);
        authStatusView.setTextColor(COL_ACCENT);
        authStatusView.setText(t("Шифрование пароля и вход в Steam...", "Encrypting password and signing in to Steam..."));

        String savedGuard = SteamAuth.loadSession(this).guardData;
        new Thread(() -> {
            try {
                SteamAuth.AuthSession sess = SteamAuth.beginCredentialsLogin(user, pass, savedGuard);
                activeAuth = sess;
                ui.post(() -> {
                    loginSubmitBtn.setEnabled(true);
                    if (isFinishing() || isDestroyed()) return;
                    if (sess.needsCode()) {
                        pendingGuardType = sess.preferredCodeType();
                        guardRow.setVisibility(View.VISIBLE);
                        guardCodeEdit.setText("");
                        authStatusView.setTextColor(COL_WARN);
                        if (pendingGuardType == SteamAuth.GUARD_EMAIL_CODE) {
                            String hint = sess.emailHint();
                            authStatusView.setText(t("Введите код Steam Guard с почты", "Enter the email Steam Guard code")
                                + (hint.isEmpty() ? "" : (" (" + hint + ")")) + ":");
                        } else if (sess.hasDeviceConfirmation()) {
                            authStatusView.setText(t("Подтвердите вход в приложении Steam ИЛИ введите 2FA-код ниже:",
                                "Approve sign-in in the Steam mobile app OR enter your 2FA code below:"));
                        } else {
                            authStatusView.setText(t("Введите код из мобильного аутентификатора Steam Guard:",
                                "Enter your Steam Guard mobile authenticator code:"));
                        }
                    } else if (sess.hasDeviceConfirmation()) {
                        authStatusView.setTextColor(COL_WARN);
                        authStatusView.setText(t("Подтвердите вход в мобильном приложении Steam...",
                            "Approve the sign-in in the Steam mobile app..."));
                    } else {
                        authStatusView.setTextColor(COL_ACCENT);
                        authStatusView.setText(t("Завершение авторизации Steam...", "Completing Steam sign-in..."));
                    }
                    pollingAuth = true;
                    ui.postDelayed(authPollTick, 1200L);
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : t.toString();
                ui.post(() -> {
                    loginSubmitBtn.setEnabled(true);
                    if (isFinishing() || isDestroyed()) return;
                    authStatusView.setTextColor(COL_BAD);
                    authStatusView.setText(msg);
                });
            }
        }, "SteamAuth-Pass").start();
    }

    private void submitGuardCode() {
        SteamAuth.AuthSession sess = activeAuth;
        String code = guardCodeEdit.getText() != null ? guardCodeEdit.getText().toString().trim() : "";
        if (sess == null || code.isEmpty()) return;
        hideKeyboard();
        guardSubmitBtn.setEnabled(false);
        authStatusView.setTextColor(COL_ACCENT);
        authStatusView.setText(t("Проверка кода Steam Guard...", "Verifying Steam Guard code..."));

        new Thread(() -> {
            try {
                SteamAuth.submitGuardCode(sess.clientId, sess.steamId, code, pendingGuardType);
                ui.post(() -> {
                    guardSubmitBtn.setEnabled(true);
                    if (isFinishing() || isDestroyed()) return;
                    authStatusView.setTextColor(COL_GOOD);
                    authStatusView.setText(t("Код принят — получение токена...", "Code accepted — fetching token..."));
                    pollingAuth = true;
                    ui.removeCallbacks(authPollTick);
                    ui.postDelayed(authPollTick, 500L);
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : t.toString();
                ui.post(() -> {
                    guardSubmitBtn.setEnabled(true);
                    if (isFinishing() || isDestroyed()) return;
                    authStatusView.setTextColor(COL_BAD);
                    authStatusView.setText(msg);
                });
            }
        }, "SteamAuth-Guard").start();
    }

    private final Runnable authPollTick = new Runnable() {
        @Override
        public void run() {
            if (!pollingAuth || isFinishing() || isDestroyed()) return;
            final SteamAuth.AuthSession sess = activeAuth;
            if (sess == null) return;

            new Thread(() -> {
                try {
                    SteamAuth.PollResult res = SteamAuth.pollAuthStatus(sess.clientId, sess.requestId);
                    ui.post(() -> {
                        if (!pollingAuth || isFinishing() || isDestroyed()) return;
                        if (res.isLoggedIn()) {
                            pollingAuth = false;
                            long sid = sess.steamId != 0L ? sess.steamId : SteamProto.parseJwtSteamId(res.refreshToken);
                            SteamAuth.saveSession(SteamDownloadActivity.this,
                                res.accountName, res.refreshToken, sid, res.newGuardData);
                            passEdit.setText("");
                            guardRow.setVisibility(View.GONE);
                            qrImage.setVisibility(View.GONE);
                            openSteamBtn.setVisibility(View.GONE);
                            refreshAuthUi();
                            Toast.makeText(SteamDownloadActivity.this,
                                t("Вход выполнен: ", "Signed in: ") + res.accountName, Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (res.eresult != 1) {
                            pollingAuth = false;
                            authStatusView.setTextColor(COL_BAD);
                            authStatusView.setText(SteamAuth.describeEResult(res.eresult));
                            return;
                        }
                        if (res.newClientId != 0L) {
                            sess.clientId = res.newClientId;
                        }
                        if (res.newChallengeUrl != null && !res.newChallengeUrl.isEmpty()) {
                            sess.challengeUrl = res.newChallengeUrl;
                            renderQrChallenge(res.newChallengeUrl);
                        }
                        if (res.hadRemoteInteraction) {
                            authStatusView.setTextColor(COL_GOOD);
                            authStatusView.setText(t("QR отсканирован! Нажмите «Подтвердить» в приложении Steam...",
                                "QR scanned! Tap Confirm in the Steam mobile app..."));
                        }
                        long intervalMs = Math.max(1500L, Math.min(5000L, (long) (sess.intervalSec * 1000f)));
                        ui.postDelayed(authPollTick, intervalMs);
                    });
                } catch (Throwable t) {
                    ui.post(() -> {
                        if (pollingAuth && !isFinishing() && !isDestroyed()) {
                            ui.postDelayed(authPollTick, 2500L);
                        }
                    });
                }
            }, "SteamAuth-Poll").start();
        }
    };

    // =========================================================================
    // Download Controls & Service Sync
    // =========================================================================

    private void onMainDownloadClicked() {
        if (SteamDownloadService.isRunning()) {
            SteamDownloadService.cancelDownload(this);
            stageView.setTextColor(COL_WARN);
            stageView.setText(t("Остановка загрузки...", "Stopping download..."));
            return;
        }
        SteamAuth.SavedSession session = SteamAuth.loadSession(this);
        if (!session.isValid()) {
            stageView.setTextColor(COL_BAD);
            stageView.setText(t("Сначала выполните вход в аккаунт Steam слева.", "Sign in to your Steam account on the left first."));
            return;
        }
        if (!GameFiles.storageAccessible(this)) {
            stageView.setTextColor(COL_BAD);
            stageView.setText(getString(R.string.storage_permission_needed));
            return;
        }
        requestNotifPermIfNeeded();
        SteamDownloadService.startDownload(this, selectedLang);
        syncDownloadUi();
    }

    private void requestNotifPermIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
            }
        }
    }

    private final Runnable dlPollTick = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) return;
            syncDownloadUi();
            ui.postDelayed(this, 600L);
        }
    };

    private void syncDownloadUi() {
        SteamDownloadService.Snapshot snap = SteamDownloadService.snapshot();
        boolean running = SteamDownloadService.isRunning();

        langRuBtn.setEnabled(!running);
        langEnBtn.setEnabled(!running);
        logoutBtn.setEnabled(!running);

        if (running) {
            mainActionBtn.setText(t("Остановить загрузку", "Stop Download"));
            styleButton(mainActionBtn, 0xFF7F1D1D, COL_BAD, Color.WHITE);
            doneBtn.setVisibility(View.GONE);
            if (snap.state == SteamDownloadService.State.WAITING_NETWORK
                || snap.state == SteamDownloadService.State.RECONNECTING) {
                stageView.setTextColor(COL_WARN);
            } else {
                stageView.setTextColor(COL_ACCENT);
            }
            stageView.setText(snap.stage);
            if (snap.bytesTotal > 0L) {
                progressBar.setIndeterminate(false);
                int permille = (int) Math.min(1000L, (snap.bytesDone * 1000L) / snap.bytesTotal);
                progressBar.setProgress(permille);
                String eta = SteamDownloadService.formatEta(snap.etaSec);
                String skipped = snap.filesSkipped > 0 ? (t(" • проп. ", " • skipped ") + snap.filesSkipped) : "";
                statsView.setText(String.format(Locale.US,
                    t("%.1f%%  •  %.0f / %.0f МБ  •  %.1f МБ/с  •  Файлы %d/%d%s%s",
                      "%.1f%%  •  %.0f / %.0f MB  •  %.1f MB/s  •  Files %d/%d%s%s"),
                    permille / 10.0,
                    snap.bytesDone / (1024.0 * 1024.0),
                    snap.bytesTotal / (1024.0 * 1024.0),
                    snap.speedBps / (1024.0 * 1024.0),
                    snap.filesDone, snap.filesTotal, skipped,
                    eta.isEmpty() ? "" : ("  •  ~" + eta)));
            } else {
                progressBar.setIndeterminate(true);
                statsView.setText("");
            }
            fileView.setText(snap.currentFile);
        } else {
            mainActionBtn.setText(t("Скачать из Steam", "Download from Steam"));
            styleButton(mainActionBtn, 0xFF0E4B68, COL_ACCENT, Color.WHITE);
            progressBar.setIndeterminate(false);
            if (snap.state == SteamDownloadService.State.DONE) {
                stageView.setTextColor(COL_GOOD);
                stageView.setText("✓ " + snap.stage);
                progressBar.setProgress(1000);
                doneBtn.setVisibility(View.VISIBLE);
                updateDestInfo();
            } else if (snap.state == SteamDownloadService.State.ERROR) {
                stageView.setTextColor(COL_BAD);
                stageView.setText(snap.error);
                doneBtn.setVisibility(View.GONE);
            } else if (snap.state == SteamDownloadService.State.CANCELLED) {
                stageView.setTextColor(COL_WARN);
                stageView.setText(t("Загрузка остановлена (прогресс сохранён — можно продолжить).",
                    "Download stopped (progress saved — you can resume anytime)."));
                doneBtn.setVisibility(View.GONE);
            } else {
                boolean faReady = GameFiles.ready(this, GameFiles.Kind.FA);
                stageView.setTextColor(faReady ? COL_GOOD : COL_MUTED);
                stageView.setText(faReady
                    ? t("Файлы игры уже установлены (можно перепроверить/докачать из Steam).",
                        "Game files are already installed (you can verify/repair from Steam).")
                    : t("Войдите в Steam и нажмите «Скачать из Steam».",
                        "Sign in to Steam and tap \"Download from Steam\"."));
                doneBtn.setVisibility(faReady ? View.VISIBLE : View.GONE);
            }
        }
    }

    // =========================================================================
    // UI & QR Helpers
    // =========================================================================

    private static Bitmap generateQrBitmap(String content, int sizePx) {
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
            hints.put(EncodeHintType.MARGIN, 4);
            BitMatrix matrix = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints);
            int w = matrix.getWidth();
            int h = matrix.getHeight();
            int scale = Math.max(4, sizePx / Math.max(w, h));
            int bw = w * scale;
            int bh = h * scale;
            int[] pixels = new int[bw * bh];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int color = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
                    int px0 = x * scale;
                    int py0 = y * scale;
                    for (int dy = 0; dy < scale; dy++) {
                        int row = (py0 + dy) * bw + px0;
                        for (int dx = 0; dx < scale; dx++) {
                            pixels[row + dx] = color;
                        }
                    }
                }
            }
            return Bitmap.createBitmap(pixels, bw, bh, Bitmap.Config.ARGB_8888);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private LinearLayout makeCard() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COL_CARD);
        bg.setCornerRadius(dp(8));
        bg.setStroke(dp(1), COL_LINE);
        box.setBackground(bg);
        return box;
    }

    private TextView makeSection(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COL_ACCENT);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setLetterSpacing(0.08f);
        return tv;
    }

    private EditText makeEditText(String hint, boolean password) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(0xFF64748B);
        et.setTextColor(COL_TEXT);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        et.setSingleLine(true);
        et.setPadding(dp(10), dp(6), dp(10), dp(6));
        if (password) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        } else {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        }
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF0A121B);
        bg.setCornerRadius(dp(6));
        bg.setStroke(dp(1), COL_LINE);
        et.setBackground(bg);
        return et;
    }

    private Button makeButton(String text, int fill, int stroke, int textColor, float sp) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(12), dp(4), dp(12), dp(4));
        styleButton(b, fill, stroke, textColor);
        return b;
    }

    private void styleButton(Button b, int fill, int stroke, int textColor) {
        b.setTextColor(textColor);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(dp(6));
        bg.setStroke(dp(1), stroke);
        b.setBackground(bg);
    }

    private View makeDivider(int dpHeight) {
        View v = new View(this);
        v.setBackgroundColor(COL_LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(dpHeight)));
        return v;
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) {
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
