package dev.draiget.scfare;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * Compact, zero-GPU-overhead draggable live telemetry pill showing REAL Vulkan engine FPS,
 * average frame time (ms), battery temperature (°C), battery level (%), and Android thermal status.
 */
final class ScfaTelemetryOverlay {
    private static final String PREFS = "tsifrokayf_hud";
    private static final String KEY_ENABLED = "hud_enabled";
    private static final String KEY_POS_X = "hud_x";
    private static final String KEY_POS_Y = "hud_y";

    private final Activity activity;
    private final TextView pill;
    private final boolean russian;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean running;

    private volatile int engineFps = -1;
    private volatile float engineFrameMs = 0f;
    private float batteryTempC = 0f;
    private int batteryPct = -1;
    private int thermalStatus = PowerManager.THERMAL_STATUS_NONE;

    private float downRawX, downRawY, startX, startY;
    private boolean dragging;

    private final Runnable batteryPoller = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            readSystemSensors();
            renderText();
            mainHandler.postDelayed(this, 2000L);
        }
    };

    static boolean isEnabled(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false);
    }

    static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    static ScfaTelemetryOverlay attach(Activity activity, ViewGroup host, boolean initiallyVisible) {
        if (activity == null || host == null) {
            return null;
        }
        ScfaTelemetryOverlay overlay = new ScfaTelemetryOverlay(activity, host);
        overlay.setVisible(initiallyVisible);
        return overlay;
    }

    static ScfaTelemetryOverlay attachIfEnabled(Activity activity, ViewGroup host) {
        return attach(activity, host, isEnabled(activity));
    }

    private ScfaTelemetryOverlay(Activity activity, ViewGroup host) {
        this.activity = activity;
        String lang = activity.getResources().getConfiguration().getLocales().get(0).getLanguage();
        this.russian = lang != null && lang.toLowerCase(Locale.ROOT).startsWith("ru");

        pill = new TextView(activity);
        pill.setTextColor(Color.rgb(218, 242, 255));
        pill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setSingleLine(true);

        int padH = dp(7);
        int padV = dp(2);
        pill.setPadding(padH, padV, padH, padV);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(158, 8, 17, 26));
        bg.setCornerRadius(dp(7));
        bg.setStroke(Math.max(1, dp(1)), Color.argb(128, 69, 212, 255));
        pill.setBackground(bg);
        pill.setElevation(dp(8));
        pill.setText("-- FPS · --.-°C");

        ViewGroup.LayoutParams lp;
        if (host instanceof RelativeLayout) {
            RelativeLayout.LayoutParams rlp = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
            rlp.addRule(RelativeLayout.ALIGN_PARENT_START);
            lp = rlp;
        } else {
            FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
            lp = flp;
        }
        host.addView(pill, lp);

        // Restore saved position or place unobtrusively clear of SupCom economy & top-center tabs panels
        host.post(() -> {
            SharedPreferences sp = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int pw = host.getWidth();
            int ph = host.getHeight();
            float defaultX = Math.max(dp(12), pw * 0.28f);
            float defaultY = dp(2);
            float x = sp.getFloat(KEY_POS_X, defaultX);
            float y = sp.getFloat(KEY_POS_Y, defaultY);
            pill.setX(clamp(x, dp(4), Math.max(dp(4), pw - pill.getWidth() - dp(4))));
            pill.setY(clamp(y, dp(4), Math.max(dp(4), ph - pill.getHeight() - dp(4))));
        });

        pill.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = e.getRawX();
                    downRawY = e.getRawY();
                    startX = v.getX();
                    startY = v.getY();
                    dragging = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = e.getRawX() - downRawX;
                    float dy = e.getRawY() - downRawY;
                    if (!dragging && (dx * dx + dy * dy) > dp(6) * dp(6)) {
                        dragging = true;
                    }
                    if (dragging && v.getParent() instanceof View) {
                        View p = (View) v.getParent();
                        v.setX(clamp(startX + dx, dp(4), Math.max(dp(4), p.getWidth() - v.getWidth() - dp(4))));
                        v.setY(clamp(startY + dy, dp(4), Math.max(dp(4), p.getHeight() - v.getHeight() - dp(4))));
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                            .putFloat(KEY_POS_X, v.getX())
                            .putFloat(KEY_POS_Y, v.getY())
                            .apply();
                    }
                    return true;
                default:
                    return false;
            }
        });
    }

    /** Called from CScApp on the engine thread (~2 Hz) with real Vulkan render FPS and average frame ms. */
    void onEngineFps(int fps, float frameMs) {
        this.engineFps = fps;
        this.engineFrameMs = frameMs;
        if (running) {
            mainHandler.post(this::renderText);
        }
    }

    void setVisible(boolean visible) {
        mainHandler.post(() -> {
            pill.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (visible) {
                start();
            } else {
                stop();
            }
        });
    }

    void start() {
        if (running) {
            return;
        }
        running = true;
        mainHandler.removeCallbacks(batteryPoller);
        mainHandler.post(batteryPoller);
    }

    void stop() {
        running = false;
        mainHandler.removeCallbacks(batteryPoller);
    }

    private void readSystemSensors() {
        Intent intent = activity.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (intent != null) {
            int rawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
            batteryTempC = rawTemp / 10f;
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (level >= 0 && scale > 0) {
                batteryPct = Math.round(level * 100f / scale);
            }
        }
        PowerManager pm = activity.getSystemService(PowerManager.class);
        if (pm != null) {
            thermalStatus = pm.getCurrentThermalStatus();
        }
    }

    private void renderText() {
        if (!running) {
            return;
        }
        StringBuilder sb = new StringBuilder(56);
        int fps = engineFps;
        if (fps >= 0) {
            sb.append(fps).append(" FPS");
            if (engineFrameMs > 0f) {
                sb.append(" (").append(String.format(Locale.US, "%.1f", engineFrameMs)).append(" ms)");
            }
        } else {
            sb.append("-- FPS");
        }
        if (batteryTempC > 0f) {
            sb.append(" · ").append(String.format(Locale.US, "%.1f°C", batteryTempC));
        }
        if (batteryPct >= 0) {
            sb.append(" · ").append(batteryPct).append('%');
        }
        if (thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            sb.append(russian ? " · ТРОТЛИНГ" : " · THROTTLE");
        } else if (thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) {
            sb.append(russian ? " · НАГРЕВ" : " · WARM");
        }
        pill.setText(sb.toString());

        int color;
        if (batteryTempC >= 43f || thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            color = Color.rgb(255, 118, 118);
        } else if (batteryTempC >= 38.5f || thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) {
            color = Color.rgb(255, 206, 104);
        } else {
            color = Color.rgb(196, 240, 255);
        }
        pill.setTextColor(color);
    }

    private int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }
}
