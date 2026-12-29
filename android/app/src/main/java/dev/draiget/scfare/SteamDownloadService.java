package dev.draiget.scfare;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Background SteamPipe download Foreground Service for Supreme Commander: Forged Alliance (AppID 9420):
 *  - Keeps download running when screen is off or user leaves the app (WakeLock + WifiLock + Foreground Service)
 *  - Shows live progress in Android notification shade (%, MB/total, MB/s, ETA, Cancel / Retry actions)
 *  - Monitors network connectivity and automatically reconnects & resumes via SHA-1 chunk verification
 *  - Extracts bundled offline FAF 3841 automatically if FAF is not installed yet
 *  - Posts completion notification with one-tap "Play" action
 */
public final class SteamDownloadService extends Service {
    private static final String TAG = "scfa-steam-svc";

    static final String ACTION_START = "dev.draiget.scfare.action.STEAM_DL_START";
    static final String ACTION_CANCEL = "dev.draiget.scfare.action.STEAM_DL_CANCEL";
    static final String ACTION_RETRY = "dev.draiget.scfare.action.STEAM_DL_RETRY";
    static final String EXTRA_LANGUAGE = "game_language";

    private static final String PREFS = "scfa_steam_bg";
    private static final String KEY_ACTIVE = "active";
    private static final String KEY_LANG = "lang";

    private static final String CH_PROGRESS = "steam_dl_progress";
    private static final String CH_DONE = "steam_dl_done";
    private static final int NOTIF_PROGRESS = 3041;
    private static final int NOTIF_DONE = 3042;
    private static final int[] RETRY_BACKOFF_SEC = {3, 5, 8, 12, 15};

    enum State {
        IDLE,
        ACTIVE,
        WAITING_NETWORK,
        RECONNECTING,
        DONE,
        ERROR,
        CANCELLED
    }

    static final class Snapshot {
        final State state;
        final String stage;
        final String currentFile;
        final String error;
        final long bytesDone;
        final long bytesTotal;
        final int filesDone;
        final int filesTotal;
        final int filesSkipped;
        final double speedBps;
        final long etaSec;
        final int retryAttempt;
        final long nextRetryMs;

        Snapshot(State state, String stage, String currentFile, String error,
                 long bytesDone, long bytesTotal, int filesDone, int filesTotal, int filesSkipped,
                 double speedBps, long etaSec, int retryAttempt, long nextRetryMs) {
            this.state = state;
            this.stage = stage;
            this.currentFile = currentFile;
            this.error = error;
            this.bytesDone = bytesDone;
            this.bytesTotal = bytesTotal;
            this.filesDone = filesDone;
            this.filesTotal = filesTotal;
            this.filesSkipped = filesSkipped;
            this.speedBps = speedBps;
            this.etaSec = etaSec;
            this.retryAttempt = retryAttempt;
            this.nextRetryMs = nextRetryMs;
        }
    }

    private static volatile State sState = State.IDLE;
    private static volatile String sStage = "";
    private static volatile String sCurrentFile = "";
    private static volatile String sError = "";
    private static volatile long sBytesDone = 0L;
    private static volatile long sBytesTotal = 0L;
    private static volatile int sFilesDone = 0;
    private static volatile int sFilesTotal = 0;
    private static volatile int sFilesSkipped = 0;
    private static volatile double sSpeedBps = 0.0;
    private static volatile long sEtaSec = -1L;
    private static volatile int sRetryAttempt = 0;
    private static volatile long sNextRetryElapsed = 0L;
    private static volatile String sLanguage = "russian";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile Thread workerThread;
    private volatile boolean networkOnline = true;
    private volatile boolean destroyed = false;

    private NotificationManager notifMgr;
    private ConnectivityManager connMgr;
    private ConnectivityManager.NetworkCallback netCallback;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private long speedWindowAtMs = 0L;
    private long speedWindowBytes = 0L;
    private long lastNotifAtMs = 0L;

    static boolean isRunning() {
        State st = sState;
        return st == State.ACTIVE || st == State.WAITING_NETWORK || st == State.RECONNECTING;
    }

    static Snapshot snapshot() {
        long rem = Math.max(0L, sNextRetryElapsed - SystemClock.elapsedRealtime());
        return new Snapshot(sState, sStage, sCurrentFile, sError,
            sBytesDone, sBytesTotal, sFilesDone, sFilesTotal, sFilesSkipped,
            sSpeedBps, sEtaSec, sRetryAttempt, rem);
    }

    static void startDownload(Context ctx, String gameLanguage) {
        SteamAuth.setUiRussian(UpdateChecker.isRussian(ctx));
        String lang = "english".equalsIgnoreCase(gameLanguage) ? "english" : "russian";
        sLanguage = lang;
        sError = "";
        sStage = SteamAuth.tr("Запуск загрузки из Steam...", "Starting Steam download...");
        sState = State.ACTIVE;
        saveBgState(ctx, true, lang);

        Intent i = new Intent(ctx.getApplicationContext(), SteamDownloadService.class);
        i.setAction(ACTION_START);
        i.putExtra(EXTRA_LANGUAGE, lang);
        try {
            ctx.getApplicationContext().startForegroundService(i);
        } catch (Throwable t) {
            Log.w(TAG, "startForegroundService failed, fallback startService", t);
            try {
                ctx.getApplicationContext().startService(i);
            } catch (Throwable ignored) {
            }
        }
    }

    static void cancelDownload(Context ctx) {
        saveBgState(ctx, false, sLanguage);
        Intent i = new Intent(ctx.getApplicationContext(), SteamDownloadService.class);
        i.setAction(ACTION_CANCEL);
        try {
            ctx.getApplicationContext().startService(i);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        SteamAuth.setUiRussian(UpdateChecker.isRussian(this));
        destroyed = false;
        notifMgr = getSystemService(NotificationManager.class);
        connMgr = getSystemService(ConnectivityManager.class);
        ensureChannels();
        registerNetworkMonitor();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_CANCEL.equals(action)) {
            cancelled.set(true);
            ui.removeCallbacks(retryRunnable);
            saveBgState(this, false, sLanguage);
            sState = State.CANCELLED;
            sStage = SteamAuth.tr("Загрузка отменена", "Download cancelled");
            sSpeedBps = 0.0;
            sEtaSec = -1L;
            releaseLocks();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_RETRY.equals(action)) {
            if (!cancelled.get()) {
                ui.removeCallbacks(retryRunnable);
                sNextRetryElapsed = 0L;
                launchWorker();
            }
            return START_STICKY;
        }

        String lang = intent != null ? intent.getStringExtra(EXTRA_LANGUAGE) : null;
        if (lang == null || lang.isEmpty()) {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (p.getBoolean(KEY_ACTIVE, false)) {
                lang = p.getString(KEY_LANG, "russian");
            } else {
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        sLanguage = lang;
        cancelled.set(false);
        sRetryAttempt = 0;
        sError = "";
        sState = State.ACTIVE;
        sStage = SteamAuth.tr("Подготовка фоновой загрузки Steam...", "Preparing background Steam download...");
        acquireLocks();
        startForegroundSafe(buildProgressNotification(sStage, "", -1, true));
        launchWorker();
        return START_STICKY;
    }

    private void launchWorker() {
        Thread prev = workerThread;
        if (prev != null && prev.isAlive()) {
            return;
        }
        if (!isNetworkConnected()) {
            sState = State.WAITING_NETWORK;
            sStage = SteamAuth.tr("Нет подключения к сети — продолжим автоматически...", "No network connection — will resume automatically...");
            sSpeedBps = 0.0;
            sEtaSec = -1L;
            updateNotification(true);
            return;
        }
        sState = State.ACTIVE;
        sNextRetryElapsed = 0L;
        speedWindowAtMs = SystemClock.elapsedRealtime();
        speedWindowBytes = sBytesDone;

        Thread t = new Thread(() -> runDownloadLoop(), "SteamPipe-BgWorker");
        workerThread = t;
        t.start();
    }

    private void runDownloadLoop() {
        try {
            SteamAuth.SavedSession session = SteamAuth.loadSession(this);
            if (!session.isValid()) {
                throw new FatalAuthException(SteamAuth.tr("Нет сохранённого входа в Steam — войдите в аккаунт.", "No saved Steam sign-in — please sign in first."));
            }
            SteamPipeDownloader.downloadGame(
                this,
                session.accountName,
                session.refreshToken,
                session.steamId,
                sLanguage,
                cancelled,
                new SteamPipeDownloader.Listener() {
                    @Override
                    public void onStage(String stageText) {
                        sStage = stageText;
                        updateNotification(true);
                    }

                    @Override
                    public void onProgress(long bytesDone, long bytesTotal, int filesDone, int filesTotal,
                                           int filesSkipped, String currentFile) {
                        sBytesDone = bytesDone;
                        sBytesTotal = bytesTotal;
                        sFilesDone = filesDone;
                        sFilesTotal = filesTotal;
                        sFilesSkipped = filesSkipped;
                        if (currentFile != null && !currentFile.isEmpty()) {
                            sCurrentFile = currentFile;
                        }
                        long now = SystemClock.elapsedRealtime();
                        long dt = now - speedWindowAtMs;
                        if (dt >= 1000L) {
                            long deltaBytes = Math.max(0L, bytesDone - speedWindowBytes);
                            double inst = (deltaBytes * 1000.0) / dt;
                            sSpeedBps = sSpeedBps <= 0.0 ? inst : (sSpeedBps * 0.65 + inst * 0.35);
                            speedWindowAtMs = now;
                            speedWindowBytes = bytesDone;
                            long left = Math.max(0L, bytesTotal - bytesDone);
                            sEtaSec = sSpeedBps > 1024.0 ? (long) (left / sSpeedBps) : -1L;
                        }
                        updateNotification(false);
                    }
                }
            );

            // Auto-extract bundled offline FAF 3841 if FAF isn't installed yet so user can play immediately!
            if (!cancelled.get() && !GameFiles.ready(this, GameFiles.Kind.FAF) && FafFiles.hasBundled(this)) {
                sStage = SteamAuth.tr("Распаковка встроенного FAF 3841...", "Extracting bundled FAF 3841...");
                updateNotification(true);
                String appVer = "1.0.0";
                try {
                    String vn = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
                    if (vn != null && !vn.isEmpty()) appVer = vn;
                } catch (Throwable ignored) {
                }
                FafFiles.installBundled(this, appVer, cancelled, (done, total) -> {});
            }

            if (cancelled.get()) {
                return;
            }
            saveBgState(this, false, sLanguage);
            sState = State.DONE;
            sStage = SteamAuth.tr("Supreme Commander: Forged Alliance загружена!", "Supreme Commander: Forged Alliance downloaded!");
            sSpeedBps = 0.0;
            sEtaSec = 0L;
            if (sBytesTotal > 0L) sBytesDone = sBytesTotal;
            postResultNotification(
                SteamAuth.tr("Forged Alliance готова к запуску", "Forged Alliance is ready to play"),
                SteamAuth.tr("Загрузка из Steam завершена. Нажмите, чтобы запустить игру.", "Steam download complete. Tap to launch the game."),
                true
            );
            releaseLocks();
            ui.post(() -> {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            });
        } catch (SteamPipeDownloader.CancelledException ce) {
            saveBgState(this, false, sLanguage);
            sState = State.CANCELLED;
            sStage = SteamAuth.tr("Загрузка отменена", "Download cancelled");
            releaseLocks();
            ui.post(() -> {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            });
        } catch (SteamCmClient.OwnershipException | FatalAuthException fatal) {
            Log.e(TAG, "Non-retryable Steam download error: " + fatal.getMessage());
            saveBgState(this, false, sLanguage);
            sState = State.ERROR;
            sError = fatal.getMessage();
            sStage = fatal.getMessage();
            sSpeedBps = 0.0;
            sEtaSec = -1L;
            postResultNotification(SteamAuth.tr("Ошибка загрузки Steam", "Steam Download Error"), sError, false);
            releaseLocks();
            ui.post(() -> {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            });
        } catch (Throwable t) {
            if (cancelled.get() || destroyed) {
                return;
            }
            String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            Log.w(TAG, "Transient Steam download error, scheduling auto-resume: " + msg);
            sSpeedBps = 0.0;
            sEtaSec = -1L;
            if (!isNetworkConnected()) {
                sState = State.WAITING_NETWORK;
                sStage = SteamAuth.tr("Нет подключения к сети — загрузка продолжится автоматически...", "Waiting for network — download will resume automatically...");
                updateNotification(true);
            } else {
                sRetryAttempt++;
                int delaySec = RETRY_BACKOFF_SEC[Math.min(sRetryAttempt - 1, RETRY_BACKOFF_SEC.length - 1)];
                sState = State.RECONNECTING;
                sNextRetryElapsed = SystemClock.elapsedRealtime() + delaySec * 1000L;
                sStage = SteamAuth.tr(
                    "Обрыв сети (" + msg + ") — автоповтор через " + delaySec + " с...",
                    "Connection lost (" + msg + ") — retrying in " + delaySec + "s...");
                updateNotification(true);
                ui.removeCallbacks(retryRunnable);
                ui.postDelayed(retryRunnable, delaySec * 1000L);
            }
        }
    }

    private final Runnable retryRunnable = () -> {
        if (!cancelled.get() && !destroyed && isRunning()) {
            launchWorker();
        }
    };

    private void registerNetworkMonitor() {
        if (connMgr == null) return;
        networkOnline = isNetworkConnected();
        netCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                networkOnline = true;
                if (!cancelled.get() && !destroyed
                    && (sState == State.WAITING_NETWORK || sState == State.RECONNECTING)) {
                    ui.removeCallbacks(retryRunnable);
                    ui.postDelayed(() -> {
                        if (!cancelled.get() && !destroyed && isRunning()) {
                            launchWorker();
                        }
                    }, 1500L);
                }
            }

            @Override
            public void onLost(Network network) {
                if (!isNetworkConnected()) {
                    networkOnline = false;
                }
            }
        };
        try {
            connMgr.registerDefaultNetworkCallback(netCallback);
        } catch (Throwable ignored) {
        }
    }

    private boolean isNetworkConnected() {
        if (connMgr == null) return true;
        try {
            Network net = connMgr.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = connMgr.getNetworkCapabilities(net);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable ignored) {
            return networkOnline;
        }
    }

    private void updateNotification(boolean force) {
        long now = SystemClock.elapsedRealtime();
        if (!force && now - lastNotifAtMs < 1000L) {
            return;
        }
        lastNotifAtMs = now;
        int permille = sBytesTotal > 0L ? (int) Math.min(1000L, (sBytesDone * 1000L) / sBytesTotal) : -1;
        String title;
        String detail;
        boolean ru = UpdateChecker.isRussian(this);
        if (sState == State.WAITING_NETWORK) {
            title = ru ? "Forged Alliance • Ожидание сети" : "Forged Alliance • Waiting for network";
            detail = ru ? "Загрузка продолжится автоматически при появлении интернета" : "Download will resume automatically once back online";
        } else if (sState == State.RECONNECTING) {
            title = ru ? "Forged Alliance • Переподключение..." : "Forged Alliance • Reconnecting...";
            detail = sStage;
        } else if (permille >= 0) {
            int pct = permille / 10;
            title = String.format(Locale.US, ru ? "Forged Alliance • %d%% (%.1f МБ/с)" : "Forged Alliance • %d%% (%.1f MB/s)",
                pct, sSpeedBps / (1024.0 * 1024.0));
            String etaStr = formatEta(sEtaSec);
            detail = String.format(Locale.US, ru ? "%.0f / %.0f МБ • Файлы %d/%d%s" : "%.0f / %.0f MB • Files %d/%d%s",
                sBytesDone / (1024.0 * 1024.0),
                sBytesTotal / (1024.0 * 1024.0),
                sFilesDone, sFilesTotal,
                etaStr.isEmpty() ? "" : (" • " + etaStr));
        } else {
            title = "Forged Alliance • Steam";
            detail = sStage;
        }
        Notification n = buildProgressNotification(title, detail, permille, permille < 0);
        try {
            if (notifMgr != null) notifMgr.notify(NOTIF_PROGRESS, n);
        } catch (SecurityException ignored) {
        }
    }

    private Notification buildProgressNotification(String title, String text, int permille, boolean indeterminate) {
        Intent openIntent = new Intent(this, SteamDownloadActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 10, openIntent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent cancelIntent = new Intent(this, SteamDownloadService.class).setAction(ACTION_CANCEL);
        PendingIntent cancelPi = PendingIntent.getService(this, 11, cancelIntent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder b = new Notification.Builder(this, CH_PROGRESS)
            .setSmallIcon(R.drawable.notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(new Notification.Action.Builder(null, SteamAuth.tr("Отмена", "Cancel"), cancelPi).build());

        if (sState == State.RECONNECTING || sState == State.WAITING_NETWORK) {
            Intent retryIntent = new Intent(this, SteamDownloadService.class).setAction(ACTION_RETRY);
            PendingIntent retryPi = PendingIntent.getService(this, 12, retryIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            b.addAction(new Notification.Action.Builder(null, SteamAuth.tr("Повтор", "Retry"), retryPi).build());
        }

        if (indeterminate) {
            b.setProgress(1000, 0, true);
        } else {
            b.setProgress(1000, Math.max(0, Math.min(1000, permille)), false);
        }
        return b.build();
    }

    private void postResultNotification(String title, String text, boolean readyToPlay) {
        if (notifMgr == null) return;
        Intent openIntent = new Intent(this, SetupActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 20, openIntent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder b = new Notification.Builder(this, CH_DONE)
            .setSmallIcon(R.drawable.notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openPi);

        if (readyToPlay) {
            Intent playIntent = new Intent(this, SetupActivity.class)
                .putExtra(SetupActivity.EXTRA_AUTO_PLAY, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent playPi = PendingIntent.getActivity(this, 21, playIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            b.addAction(new Notification.Action.Builder(null, getString(R.string.play), playPi).build());
        }
        try {
            notifMgr.notify(NOTIF_DONE, b.build());
        } catch (SecurityException ignored) {
        }
    }

    private void ensureChannels() {
        if (notifMgr == null) return;
        notifMgr.createNotificationChannel(
            new NotificationChannel(CH_PROGRESS, SteamAuth.tr("Загрузка из Steam", "Steam Download"), NotificationManager.IMPORTANCE_LOW));
        notifMgr.createNotificationChannel(
            new NotificationChannel(CH_DONE, SteamAuth.tr("Завершение загрузки Steam", "Steam Download Complete"), NotificationManager.IMPORTANCE_HIGH));
    }

    private void startForegroundSafe(Notification n) {
        try {
            startForeground(NOTIF_PROGRESS, n);
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed: " + t.getMessage());
        }
    }

    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = getSystemService(PowerManager.class);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "scfa-re:steam-dl");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire(4L * 60L * 60L * 1000L);
            }
            if (wifiLock == null) {
                WifiManager wm = getApplicationContext().getSystemService(WifiManager.class);
                if (wm != null) {
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "scfa-re:steam-wifi");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Throwable ignored) {
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {
        }
    }

    private static void saveBgState(Context ctx, boolean active, String lang) {
        ctx.getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_ACTIVE, active)
            .putString(KEY_LANG, lang != null ? lang : "russian")
            .apply();
    }

    static String formatEta(long sec) {
        if (sec < 0L) return "";
        if (sec < 60L) return sec + (SteamAuth.isUiRussian() ? " с" : "s");
        long min = sec / 60L;
        long rem = sec % 60L;
        if (min < 60L) return String.format(Locale.US, "%d:%02d", min, rem);
        return String.format(Locale.US, SteamAuth.isUiRussian() ? "%dч %02dм" : "%dh %02dm", min / 60L, min % 60L);
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        ui.removeCallbacks(retryRunnable);
        if (connMgr != null && netCallback != null) {
            try {
                connMgr.unregisterNetworkCallback(netCallback);
            } catch (Throwable ignored) {
            }
        }
        releaseLocks();
        super.onDestroy();
    }

    private static final class FatalAuthException extends IOException {
        FatalAuthException(String msg) {
            super(msg);
        }
    }
}
