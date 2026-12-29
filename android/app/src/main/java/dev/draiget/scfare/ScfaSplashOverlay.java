package dev.draiget.scfare;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.io.InputStream;

/**
 * Animated AAA startup splash screen ("Ported by Tsifrokayf") for Forged Alliance Android.
 * Covers the initial Vulkan shader/pipeline startup window with smooth Ken Burns artwork zoom,
 * subtle orbital cyan scanline, and metallic light-sweep shimmer across the hero typography.
 * Fades out smoothly after ~2.6 s or immediately on tap.
 */
final class ScfaSplashOverlay extends View {
    private static final String ASSET_NAME = "splash_tsifrokayf.jpg";
    private static final long HOLD_MS = 2300L;
    private static final long FADE_MS = 500L;

    private final long startMs = SystemClock.uptimeMillis();
    private long dismissStartMs = -1L;
    private boolean finished = false;

    private Bitmap bgBitmap;
    private final Paint imgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint scrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint heroPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF dstRect = new RectF();
    private final Runnable onDone;

    private ScfaSplashOverlay(Context context, Runnable onDone) {
        super(context);
        this.onDone = onDone;
        setClickable(true);
        setFocusable(false);
        setElevation(24f * context.getResources().getDisplayMetrics().density);
        setZ(100f);
        loadBackground(context);
    }

    static ScfaSplashOverlay attach(Activity activity, ViewGroup host) {
        if (activity == null || host == null) {
            return null;
        }
        final ScfaSplashOverlay[] holder = new ScfaSplashOverlay[1];
        ScfaSplashOverlay view = new ScfaSplashOverlay(activity, () -> {
            ScfaSplashOverlay v = holder[0];
            if (v != null && v.getParent() instanceof ViewGroup) {
                ((ViewGroup) v.getParent()).removeView(v);
            }
        });
        holder[0] = view;
        ViewGroup.LayoutParams lp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        );
        host.addView(view, lp);
        view.bringToFront();
        return view;
    }

    private void loadBackground(Context context) {
        try (InputStream is = context.getAssets().open(ASSET_NAME)) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.RGB_565;
            bgBitmap = BitmapFactory.decodeStream(is, null, opts);
        } catch (Throwable ignored) {
            bgBitmap = null;
        }
    }

    void dismissNow() {
        if (dismissStartMs < 0L) {
            dismissStartMs = SystemClock.uptimeMillis();
            postInvalidateOnAnimation();
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_DOWN) {
            dismissNow();
            return true;
        }
        return true;
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (bgBitmap != null && !bgBitmap.isRecycled()) {
            bgBitmap.recycle();
            bgBitmap = null;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (finished) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        long elapsed = now - startMs;
        if (dismissStartMs < 0L && elapsed >= HOLD_MS) {
            dismissStartMs = now;
        }

        float masterAlpha = 1f;
        if (dismissStartMs >= 0L) {
            float ft = Math.min(1f, (now - dismissStartMs) / (float) FADE_MS);
            masterAlpha = 1f - (ft * ft * (3f - 2f * ft));
            if (ft >= 1f) {
                finished = true;
                post(onDone);
                return;
            }
        }

        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            postInvalidateOnAnimation();
            return;
        }

        int save = canvas.saveLayerAlpha(0, 0, w, h, Math.round(masterAlpha * 255f));
        canvas.drawColor(Color.rgb(6, 12, 18));

        // Subtle Ken Burns zoom on custom Forged Alliance backdrop
        float progress = Math.min(1f, elapsed / (float) (HOLD_MS + FADE_MS));
        if (bgBitmap != null && !bgBitmap.isRecycled()) {
            float bw = bgBitmap.getWidth();
            float bh = bgBitmap.getHeight();
            float scale = Math.max(w / bw, h / bh) * (1.0f + 0.045f * progress);
            float dw = bw * scale;
            float dh = bh * scale;
            float left = (w - dw) * 0.5f;
            float top = (h - dh) * 0.46f;
            dstRect.set(left, top, left + dw, top + dh);
            imgPaint.setAlpha(245);
            canvas.drawBitmap(bgBitmap, null, dstRect, imgPaint);
        }

        // Cinematic dark gradient scrim across lower band for ultra-legible typography
        scrimPaint.setShader(new LinearGradient(
            0, h * 0.35f, 0, h,
            new int[] { Color.TRANSPARENT, Color.argb(145, 5, 11, 18), Color.argb(238, 4, 9, 15) },
            new float[] { 0f, 0.58f, 1f },
            Shader.TileMode.CLAMP
        ));
        canvas.drawRect(0, 0, w, h, scrimPaint);

        // Subtle cyan orbital radar sweep line
        float scanPhase = ((elapsed % 2600L) / 2600f);
        float scanY = h * (0.08f + 0.84f * scanPhase);
        scrimPaint.setShader(new LinearGradient(
            0, scanY - h * 0.03f, 0, scanY + h * 0.01f,
            new int[] { Color.TRANSPARENT, Color.argb(38, 69, 212, 255), Color.TRANSPARENT },
            new float[] { 0f, 0.85f, 1f },
            Shader.TileMode.CLAMP
        ));
        canvas.drawRect(0, scanY - h * 0.03f, w, scanY + h * 0.01f, scrimPaint);

        // Entrance fade/slide
        float intro = Math.min(1f, elapsed / 520f);
        float ease = 1f - (1f - intro) * (1f - intro) * (1f - intro);
        float slideY = (1f - ease) * (h * 0.035f);
        int textAlpha = Math.round(255f * ease);

        float cx = w * 0.5f;
        float baseY = h * 0.75f + slideY;

        // Top eyebrow: SUPREME COMMANDER · FORGED ALLIANCE
        titlePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        titlePaint.setTextAlign(Paint.Align.CENTER);
        titlePaint.setTextSize(Math.max(18f, h * 0.025f));
        titlePaint.setLetterSpacing(0.28f);
        titlePaint.setColor(Color.argb(Math.round(textAlpha * 0.90f), 115, 224, 255));
        titlePaint.setShadowLayer(12f, 0f, 0f, Color.argb(140, 69, 212, 255));
        canvas.drawText("SUPREME COMMANDER · FORGED ALLIANCE", cx, baseY - h * 0.075f, titlePaint);

        // Glowing cyan-to-amber tactical divider
        float halfLine = w * 0.22f * ease;
        linePaint.setStrokeWidth(Math.max(2f, h * 0.0028f));
        linePaint.setShader(new LinearGradient(
            cx - halfLine, 0, cx + halfLine, 0,
            new int[] { Color.TRANSPARENT, Color.rgb(69, 212, 255), Color.rgb(255, 196, 86), Color.rgb(69, 212, 255), Color.TRANSPARENT },
            new float[] { 0f, 0.22f, 0.5f, 0.78f, 1f },
            Shader.TileMode.CLAMP
        ));
        float divY = baseY - h * 0.048f;
        canvas.drawLine(cx - halfLine, divY, cx + halfLine, divY, linePaint);

        // Hero title: PORTED BY TSIFROKAYF with sweeping metallic highlight
        String hero = "PORTED BY TSIFROKAYF";
        float heroSize = Math.max(30f, Math.min(w * 0.046f, h * 0.068f));
        heroPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        heroPaint.setTextAlign(Paint.Align.CENTER);
        heroPaint.setTextSize(heroSize);
        heroPaint.setLetterSpacing(0.14f);
        heroPaint.setColor(Color.argb(textAlpha, 238, 248, 255));
        heroPaint.setShadowLayer(18f, 0f, 4f, Color.argb(Math.round(textAlpha * 0.85f), 0, 0, 0));
        canvas.drawText(hero, cx, baseY + heroSize * 0.35f, heroPaint);

        // Sweeping cyan/gold metallic sheen over hero text
        float sweep = ((elapsed - 280L) % 1900L) / 1900f;
        if (elapsed > 280L && sweep >= 0f && sweep <= 1f) {
            float textW = heroPaint.measureText(hero);
            float sx = (cx - textW * 0.65f) + sweep * (textW * 1.3f);
            float band = textW * 0.16f;
            sheenPaint.set(heroPaint);
            sheenPaint.clearShadowLayer();
            sheenPaint.setShader(new LinearGradient(
                sx - band, 0, sx + band, 0,
                new int[] { Color.TRANSPARENT, Color.argb(Math.round(textAlpha * 0.92f), 255, 224, 150), Color.TRANSPARENT },
                new float[] { 0f, 0.5f, 1f },
                Shader.TileMode.CLAMP
            ));
            canvas.drawText(hero, cx, baseY + heroSize * 0.35f, sheenPaint);
        }

        // Subtle cyan glow halo behind center
        badgePaint.setShader(new RadialGradient(
            cx, baseY, w * 0.28f,
            Color.argb(Math.round(32 * ease), 69, 212, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP
        ));
        canvas.drawCircle(cx, baseY, w * 0.28f, badgePaint);

        // Footer credit & AGPL attribution
        subPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        subPaint.setTextAlign(Paint.Align.CENTER);
        subPaint.setTextSize(Math.max(13f, h * 0.0185f));
        subPaint.setLetterSpacing(0.08f);
        subPaint.setColor(Color.argb(Math.round(textAlpha * 0.70f), 174, 204, 224));
        canvas.drawText("ARM64 Vulkan · based on scfa-re (AGPL-3.0)", cx, baseY + heroSize * 0.95f, subPaint);

        canvas.restoreToCount(save);
        postInvalidateOnAnimation();
    }
}
