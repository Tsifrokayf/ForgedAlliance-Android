package dev.draiget.scfare;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * GitHub Self-Updater & 3-Source Update Checker:
 *  1) Port APK releases (Tsifrokayf/ForgedAlliance-Android) with direct in-app APK download + Android installer launch
 *  2) FAF game files releases (FAForever/fa, with GitHub 302 + RU/global CDN probe fallback)
 *  3) Upstream scfa-re engine base releases & master commits (Draiget/scfa-re)
 */
final class UpdateChecker {
    static final String GITHUB_OWNER = "Tsifrokayf";
    static final String GITHUB_PROFILE_URL = "https://github.com/" + GITHUB_OWNER + "/ForgedAlliance-Android";
    static final String GITHUB_REPO = "ForgedAlliance-Android";
    static final String RELEASES_API = "https://api.github.com/repos/" + GITHUB_OWNER + "/" + GITHUB_REPO + "/releases/latest";
    static final String RELEASES_PAGE = "https://github.com/" + GITHUB_OWNER + "/" + GITHUB_REPO + "/releases";

    static final String UPSTREAM_REPO = "Draiget/scfa-re";
    static final String UPSTREAM_RELEASES_API = "https://api.github.com/repos/" + UPSTREAM_REPO + "/releases/latest";
    static final String UPSTREAM_RELEASES_REDIRECT = "https://github.com/" + UPSTREAM_REPO + "/releases/latest";
    static final String UPSTREAM_RELEASES_PAGE = "https://github.com/" + UPSTREAM_REPO + "/releases";
    static final String UPSTREAM_COMPARE_API = "https://api.github.com/repos/" + UPSTREAM_REPO + "/compare/";

    static final String FAF_RELEASES_API = "https://api.github.com/repos/FAForever/fa/releases/latest";
    static final String FAF_RELEASES_REDIRECT = "https://github.com/FAForever/fa/releases/latest";
    static final String FAF_CDN_RU = "https://content.ru.faforever.com/faf/updaterNew/updates_faf_files/";
    static final String FAF_CDN_GLOBAL = "https://content.faforever.com/faf/updaterNew/updates_faf_files/";
    static final String DONATE_URL = "https://pay.cloudtips.ru/p/d783fec6";

    private static final String PREFS = "scfa_github_updater";
    private static final String KEY_LAST_AUTO_CHECK = "last_auto_check_ms";
    private static final String KEY_DISMISSED_TAG = "dismissed_tag";
    private static final long AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L; // 6 hours

    private UpdateChecker() {}

    static void checkInteractive(Activity activity) {
        checkInteractive(activity, null);
    }

    /**
     * Silent startup check (rate-limited to every 6 hours) for newer port APK releases on GitHub.
     * Prompts the user only when a newer release than the installed version (and not dismissed) is found.
     */
    static void checkSilentlyOnStart(Activity activity, Runnable onUpdateFaf) {
        if (activity == null) return;
        SharedPreferences sp = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (now - sp.getLong(KEY_LAST_AUTO_CHECK, 0L) < AUTO_CHECK_INTERVAL_MS) {
            return;
        }
        sp.edit().putLong(KEY_LAST_AUTO_CHECK, now).apply();
        runCheck(activity, onUpdateFaf, true);
    }

    static void checkInteractive(Activity activity, Runnable onUpdateFaf) {
        boolean ru = isRussian(activity);
        Toast.makeText(activity,
            ru ? "Проверка обновлений порта, движка и FAF..." : "Checking port, engine & FAF updates...",
            Toast.LENGTH_SHORT).show();
        runCheck(activity, onUpdateFaf, false);
    }

    private static void runCheck(Activity activity, Runnable onUpdateFaf, boolean silent) {
        boolean ru = isRussian(activity);
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            String currentVersion = currentVersionName(activity);
            String ua = "ForgedAlliance/" + currentVersion;
            String baseCommit = activity.getString(R.string.upstream_engine_commit);
            String baseTag = activity.getString(R.string.upstream_engine_tag);

            // 1. Port APK release (Tsifrokayf/ForgedAlliance-Android)
            boolean newerApk = false;
            String apkTag = "";
            String apkDownloadUrl = "";
            String apkPageUrl = RELEASES_PAGE;
            String apkNotes = "";
            String apkError = null;
            try {
                JSONObject json = fetchJson(RELEASES_API, ua);
                if (json != null) {
                    apkTag = json.optString("tag_name", "").trim();
                    String body = json.optString("body", "").trim();
                    apkPageUrl = json.optString("html_url", RELEASES_PAGE);
                    JSONArray assets = json.optJSONArray("assets");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject a = assets.optJSONObject(i);
                            if (a == null) continue;
                            String name = a.optString("name", "").toLowerCase(Locale.ROOT);
                            String dl = a.optString("browser_download_url", "");
                            if (name.endsWith(".apk") && !dl.isEmpty()) {
                                apkDownloadUrl = dl;
                                if (name.contains("arm64")) {
                                    break;
                                }
                            }
                        }
                    }
                    apkNotes = body.length() > 380 ? body.substring(0, 380) + "..." : body;
                    newerApk = !apkTag.isEmpty() && isNewerTag(apkTag, currentVersion);
                }
            } catch (Exception e) {
                apkError = e.getMessage();
            }

            if (silent) {
                if (!newerApk) {
                    return;
                }
                SharedPreferences sp = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                if (apkTag.equals(sp.getString(KEY_DISMISSED_TAG, ""))) {
                    return;
                }
                final String fTag = apkTag;
                final String fDl = apkDownloadUrl;
                final String fPage = apkPageUrl;
                final String fNotes = apkNotes;
                main.post(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    StringBuilder msg = new StringBuilder();
                    msg.append(ru ? "Доступна новая версия: " : "New version available: ")
                        .append(fTag)
                        .append(ru ? " (установлена " : " (installed ").append(currentVersion).append(")");
                    if (!fNotes.isEmpty()) {
                        msg.append("\n\n").append(fNotes);
                    }
                    AlertDialog.Builder dlg = new AlertDialog.Builder(activity)
                        .setTitle(ru ? "Обновление Forged Alliance" : "Forged Alliance Update")
                        .setMessage(msg.toString())
                        .setNegativeButton(ru ? "Позже" : "Later", (d, w) ->
                            sp.edit().putString(KEY_DISMISSED_TAG, fTag).apply())
                        .setNeutralButton("GitHub", (d, w) -> openUrl(activity, fPage));
                    if (!fDl.isEmpty()) {
                        dlg.setPositiveButton(ru ? "Скачать и установить" : "Download & Install",
                            (d, w) -> downloadAndInstallApk(activity, fDl, fTag));
                    } else {
                        dlg.setPositiveButton(ru ? "Открыть релиз" : "Open Release",
                            (d, w) -> openUrl(activity, fPage));
                    }
                    dlg.show();
                });
                return;
            }

            // 2. FAF game files (interactive check)
            int installedFaf = FafFiles.installedVersion(activity);
            int latestFaf = fetchLatestFafVersion(installedFaf, ua);

            // 3. Upstream engine base (Draiget/scfa-re)
            String upstreamTag = fetchRedirectTag(UPSTREAM_RELEASES_REDIRECT, ua);
            String upstreamUrl = UPSTREAM_RELEASES_PAGE;
            int upstreamAheadCommits = 0;
            if (upstreamTag.isEmpty()) {
                try {
                    JSONObject uJson = fetchJson(UPSTREAM_RELEASES_API, ua);
                    if (uJson != null) {
                        upstreamTag = uJson.optString("tag_name", "").trim();
                        upstreamUrl = uJson.optString("html_url", UPSTREAM_RELEASES_PAGE);
                    }
                } catch (Exception ignored) {
                }
            }
            if (!baseCommit.isEmpty()) {
                try {
                    JSONObject cmp = fetchJson(UPSTREAM_COMPARE_API + baseCommit + "...master", ua);
                    if (cmp != null) {
                        upstreamAheadCommits = Math.max(0, cmp.optInt("ahead_by", 0));
                    }
                } catch (Exception ignored) {
                }
            }
            boolean newerUpstreamTag = !upstreamTag.isEmpty() && !baseTag.isEmpty() && isNewerTag(upstreamTag, baseTag);
            boolean newerUpstream = newerUpstreamTag || upstreamAheadCommits > 0;

            final int finalLatestFaf = latestFaf;
            final boolean newerFaf = latestFaf > 0 && installedFaf > 0 && latestFaf > installedFaf;
            final boolean finalNewerApk = newerApk;
            final String finalTag = apkTag;
            final String finalDlUrl = apkDownloadUrl;
            final String finalPageUrl = apkPageUrl;
            final String finalNotes = apkNotes;
            final String finalApkError = apkError;
            final String finalUpstreamTag = upstreamTag;
            final String finalUpstreamUrl = upstreamUrl;
            final int finalAhead = upstreamAheadCommits;

            main.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                if (finalNewerApk || newerFaf || newerUpstream) {
                    StringBuilder msg = new StringBuilder();
                    if (finalNewerApk) {
                        msg.append(ru ? "Обновление APK порта: " : "Port APK update: ").append(finalTag)
                           .append(ru ? " (установлена " : " (installed ").append(currentVersion).append(")");
                        if (!finalNotes.isEmpty()) {
                            msg.append("\n").append(finalNotes);
                        }
                    }
                    if (newerFaf) {
                        if (msg.length() > 0) msg.append("\n\n");
                        msg.append(ru ? "Обновление файлов FAF: " : "FAF game files update: ")
                           .append(installedFaf).append(" → ").append(finalLatestFaf);
                    }
                    if (newerUpstream) {
                        if (msg.length() > 0) msg.append("\n\n");
                        msg.append(ru ? "База движка Draiget/scfa-re:\n" : "Upstream Draiget/scfa-re engine:\n");
                        if (newerUpstreamTag) {
                            msg.append(ru ? "• Новый релиз: " : "• New release: ")
                               .append(finalUpstreamTag)
                               .append(ru ? " (база порта: " : " (port base: ").append(baseTag).append(")\n");
                        }
                        if (finalAhead > 0) {
                            msg.append(ru
                                ? ("• Новых коммитов в master: " + finalAhead + " (база: " + baseCommit + ")\n")
                                : ("• New commits on master: " + finalAhead + " (base: " + baseCommit + ")\n"));
                        }
                        msg.append(ru
                            ? "Синхронизация базы в порт: sync_upstream.sh или GitHub Actions."
                            : "Sync into port via sync_upstream.sh or GitHub Actions.");
                    }

                    AlertDialog.Builder dlg = new AlertDialog.Builder(activity)
                        .setTitle(ru ? "Доступны обновления" : "Updates Available")
                        .setMessage(msg.toString().trim())
                        .setNegativeButton(ru ? "Позже" : "Later", null);

                    if (finalNewerApk) {
                        if (!finalDlUrl.isEmpty()) {
                            dlg.setPositiveButton(ru ? "Установить APK" : "Install APK",
                                (d, w) -> downloadAndInstallApk(activity, finalDlUrl, finalTag));
                        } else {
                            dlg.setPositiveButton(ru ? "Открыть релиз" : "Open Release",
                                (d, w) -> openUrl(activity, finalPageUrl));
                        }
                        if (newerFaf && onUpdateFaf != null) {
                            dlg.setNeutralButton(
                                ru ? ("Обновить FAF (" + finalLatestFaf + ")") : ("Update FAF (" + finalLatestFaf + ")"),
                                (d, w) -> onUpdateFaf.run());
                        } else {
                            dlg.setNeutralButton("GitHub", (d, w) -> openUrl(activity, finalPageUrl));
                        }
                    } else if (newerFaf && onUpdateFaf != null) {
                        dlg.setPositiveButton(
                            ru ? ("Обновить FAF (" + finalLatestFaf + ")") : ("Update FAF (" + finalLatestFaf + ")"),
                            (d, w) -> onUpdateFaf.run());
                        if (newerUpstream) {
                            dlg.setNeutralButton(ru ? "GitHub движка" : "Engine GitHub",
                                (d, w) -> openUrl(activity, finalUpstreamUrl));
                        }
                    } else if (newerUpstream) {
                        dlg.setPositiveButton(ru ? "Открыть Draiget/scfa-re" : "Open Draiget/scfa-re",
                            (d, w) -> openUrl(activity, finalUpstreamUrl));
                        dlg.setNeutralButton(ru ? "Релизы порта" : "Port Releases",
                            (d, w) -> openUrl(activity, RELEASES_PAGE));
                    }
                    dlg.show();
                } else if (finalApkError != null && finalLatestFaf == 0 && finalUpstreamTag.isEmpty()) {
                    Toast.makeText(activity,
                        (ru ? "Не удалось проверить обновления: " : "Update check failed: ") + finalApkError,
                        Toast.LENGTH_LONG).show();
                } else {
                    String fafInfo = installedFaf > 0
                        ? (" · FAF " + installedFaf)
                        : (finalLatestFaf > 0 ? (" · FAF " + finalLatestFaf) : "");
                    String engInfo = !baseCommit.isEmpty() ? (" · scfa-re " + baseCommit) : "";
                    Toast.makeText(activity,
                        (ru ? "Всё актуально (" : "All up to date (")
                            + currentVersion + fafInfo + engInfo + ")",
                        Toast.LENGTH_LONG).show();
                }
            });
        }, "scfa-update-check").start();
    }

    /**
     * Downloads the release APK directly in-app with live progress bar and triggers Android's package installer.
     */
    static void downloadAndInstallApk(Activity activity, String apkUrl, String tag) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        boolean ru = isRussian(activity);
        Handler main = new Handler(Looper.getMainLooper());
        AtomicBoolean cancelled = new AtomicBoolean(false);

        int pad = Math.round(18 * activity.getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad / 2);

        TextView statusTv = new TextView(activity);
        statusTv.setText(ru ? ("Подключение к GitHub (" + tag + ")...") : ("Connecting to GitHub (" + tag + ")..."));
        statusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        box.addView(statusTv);

        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setIndeterminate(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Math.round(12 * activity.getResources().getDisplayMetrics().density);
        box.addView(bar, lp);

        AlertDialog progressDlg = new AlertDialog.Builder(activity)
            .setTitle(ru ? "Загрузка обновления" : "Downloading Update")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(ru ? "Отмена" : "Cancel", (d, w) -> cancelled.set(true))
            .create();
        progressDlg.show();

        new Thread(() -> {
            File dir = LogProvider.apkUpdatesDir(activity);
            // Remove older cached APKs to avoid wasting storage
            File[] old = dir.listFiles();
            if (old != null) {
                for (File f : old) {
                    f.delete();
                }
            }
            File partFile = new File(dir, "ForgedAlliance-arm64.apk.part");
            File finalFile = new File(dir, "ForgedAlliance-arm64.apk");
            try {
                HttpURLConnection conn = openFollowingRedirects(apkUrl, "ForgedAlliance-Updater/1.0");
                long total = conn.getContentLengthLong();
                long done = 0L;
                long startMs = SystemClock.elapsedRealtime();
                long lastUiMs = 0L;
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(partFile)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (cancelled.get()) {
                            partFile.delete();
                            return;
                        }
                        out.write(buf, 0, n);
                        done += n;
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastUiMs >= 250L) {
                            lastUiMs = now;
                            final long fDone = done;
                            final long fTotal = total;
                            final double mbps = (now > startMs) ? (fDone / (1024.0 * 1024.0)) / ((now - startMs) / 1000.0) : 0.0;
                            main.post(() -> {
                                if (!progressDlg.isShowing()) return;
                                if (fTotal > 0L) {
                                    bar.setIndeterminate(false);
                                    int permille = (int) Math.min(1000L, (fDone * 1000L) / fTotal);
                                    bar.setProgress(permille);
                                    statusTv.setText(String.format(Locale.US,
                                        ru ? "%.1f / %.1f МБ (%d%%) · %.1f МБ/с" : "%.1f / %.1f MB (%d%%) · %.1f MB/s",
                                        fDone / (1024.0 * 1024.0), fTotal / (1024.0 * 1024.0), permille / 10, mbps));
                                } else {
                                    statusTv.setText(String.format(Locale.US,
                                        ru ? "Скачано %.1f МБ · %.1f МБ/с" : "Downloaded %.1f MB · %.1f MB/s",
                                        fDone / (1024.0 * 1024.0), mbps));
                                }
                            });
                        }
                    }
                } finally {
                    conn.disconnect();
                }
                if (cancelled.get()) {
                    partFile.delete();
                    return;
                }
                if (!partFile.renameTo(finalFile)) {
                    throw new Exception(ru ? "Не удалось сохранить APK" : "Failed to save APK");
                }
                main.post(() -> {
                    try { progressDlg.dismiss(); } catch (Throwable ignored) {}
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    launchApkInstaller(activity, finalFile);
                });
            } catch (Throwable t) {
                partFile.delete();
                if (cancelled.get()) return;
                String err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                main.post(() -> {
                    try { progressDlg.dismiss(); } catch (Throwable ignored) {}
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    new AlertDialog.Builder(activity)
                        .setTitle(ru ? "Ошибка загрузки обновления" : "Update Download Failed")
                        .setMessage(err)
                        .setPositiveButton(ru ? "Открыть в браузере" : "Open in Browser",
                            (d, w) -> openUrl(activity, apkUrl))
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
                });
            }
        }, "scfa-apk-download").start();
    }

    private static void launchApkInstaller(Activity activity, File apkFile) {
        boolean ru = isRussian(activity);
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(activity)
                .setTitle(ru ? "Разрешение на установку" : "Install Permission Needed")
                .setMessage(ru
                    ? "Разрешите установку приложений из этого источника, затем вернитесь и нажмите «Установить»."
                    : "Allow installing unknown apps for Forged Alliance, then return and tap Install.")
                .setPositiveButton(ru ? "Открыть настройки" : "Open Settings", (d, w) -> {
                    try {
                        Intent perm = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + activity.getPackageName()));
                        activity.startActivity(perm);
                    } catch (Throwable ignored) {}
                })
                .setNeutralButton(ru ? "Установить" : "Install", (d, w) -> launchApkInstaller(activity, apkFile))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
            return;
        }
        try {
            Uri uri = LogProvider.apkUri(activity, apkFile);
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(install);
        } catch (Throwable t) {
            Toast.makeText(activity,
                (ru ? "Не удалось запустить установщик: " : "Installer failed: ") + t.getMessage(),
                Toast.LENGTH_LONG).show();
        }
    }

    private static HttpURLConnection openFollowingRedirects(String urlStr, String ua) throws Exception {
        String current = urlStr;
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("User-Agent", ua);
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new Exception("Empty redirect");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect();
                throw new Exception("HTTP " + code);
            }
            return conn;
        }
        throw new Exception("Too many redirects");
    }

    private static String fetchRedirectTag(String url, String userAgent) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("HEAD");
            conn.setConnectTimeout(6_000);
            conn.setReadTimeout(6_000);
            conn.setRequestProperty("User-Agent", userAgent);
            try {
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc != null) {
                        int slash = loc.lastIndexOf('/');
                        if (slash >= 0) {
                            return loc.substring(slash + 1).trim();
                        }
                    }
                }
            } finally {
                conn.disconnect();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static int fetchLatestFafVersion(int installedFaf, String userAgent) {
        // Tier 1: GitHub /releases/latest 302 redirect (no API rate limit).
        String redirTag = fetchRedirectTag(FAF_RELEASES_REDIRECT, userAgent);
        if (redirTag.matches("\\d{4,6}")) {
            return Integer.parseInt(redirTag);
        }
        // Tier 2: GitHub JSON API.
        try {
            JSONObject fafJson = fetchJson(FAF_RELEASES_API, userAgent);
            if (fafJson != null) {
                String fafTag = fafJson.optString("tag_name", "").trim();
                if (fafTag.matches("\\d{4,6}")) {
                    return Integer.parseInt(fafTag);
                }
            }
        } catch (Exception ignored) {
        }
        // Tier 3: Direct FAF updater CDN probe (RU mirror + global CDN).
        int baseVer = Math.max(installedFaf, 3841);
        for (String base : new String[] {FAF_CDN_RU, FAF_CDN_GLOBAL}) {
            try {
                int code = headStatus(base + "init_faf_" + baseVer + ".lua", userAgent);
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_NOT_FOUND) {
                    continue;
                }
                int found = (code == HttpURLConnection.HTTP_OK) ? baseVer : installedFaf;
                int misses = 0;
                for (int v = baseVer + 1; v <= baseVer + 12 && misses < 2; ++v) {
                    int st = headStatus(base + "init_faf_" + v + ".lua", userAgent);
                    if (st == HttpURLConnection.HTTP_OK) {
                        found = v;
                        misses = 0;
                    } else if (st == HttpURLConnection.HTTP_NOT_FOUND) {
                        misses++;
                    } else {
                        break;
                    }
                }
                if (found > 0) {
                    return found;
                }
            } catch (Exception ignored) {
            }
        }
        return 0;
    }

    private static int headStatus(String url, String userAgent) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("HEAD");
        conn.setConnectTimeout(5_000);
        conn.setReadTimeout(5_000);
        conn.setRequestProperty("User-Agent", userAgent);
        try {
            return conn.getResponseCode();
        } finally {
            conn.disconnect();
        }
    }

    private static JSONObject fetchJson(String url, String userAgent) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(10_000);
        conn.setRequestProperty("User-Agent", userAgent);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        int code = conn.getResponseCode();
        if (code == 404) {
            conn.disconnect();
            return null;
        }
        if (code != HttpURLConnection.HTTP_OK) {
            conn.disconnect();
            throw new Exception("HTTP " + code);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = conn.getInputStream()) {
            byte[] buf = new byte[16 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
            }
        } finally {
            conn.disconnect();
        }
        return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    static void openUrl(Activity activity, String url) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable ignored) {}
    }

    static boolean isRussian(Context context) {
        if (context == null) return false;
        String lang = context.getResources().getConfiguration().getLocales().get(0).getLanguage();
        return lang != null && lang.toLowerCase(Locale.ROOT).startsWith("ru");
    }

    private static String currentVersionName(Activity activity) {
        try {
            PackageInfo pi = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "2026.12.100";
        } catch (Throwable ignored) {
            return "2026.12.100";
        }
    }

    private static boolean isNewerTag(String tag, String current) {
        int[] a = parseSemver(tag);
        int[] b = parseSemver(current);
        for (int i = 0; i < 3; i++) {
            if (a[i] != b[i]) {
                return a[i] > b[i];
            }
        }
        return false;
    }

    private static int[] parseSemver(String s) {
        int[] out = {0, 0, 0};
        if (s == null) return out;
        String clean = s.replaceFirst("^[^0-9]*", "");
        String[] parts = clean.split("[^0-9]+");
        for (int i = 0; i < Math.min(3, parts.length); i++) {
            try {
                out[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }
}
