package com.winlutus.translator;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.mlkit.common.sdkinternal.MlKitContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Minimal, opt-in in-game Screen Translator overlay.
 * Captures the underlying game SurfaceView (via PixelCopy) or WebView/View directly in-process
 * (zero MediaProjection/Accessibility permissions needed), runs Meiki OCR (Japanese) or ML Kit OCR,
 * translates via ML Kit / online API, and draws readable translated boxes directly over the text.
 */
public final class ScreenTranslatorOverlay {
    private static final String TAG = "WinLutusTranslator";
    private static final long LIVE_POLL_MS = 500L;
    private static final long LIVE_SETTLE_POLL_MS = 200L;
    private static final int SETTLE_QUIET_TICKS = 2;
    private static final long MAX_SETTLE_WAIT_MS = 900L;
    private static final int DIFF_W = 96;
    private static final int DIFF_H = 54;
    private static final float BLOCK_DIFF_THRESHOLD = 4.0f;

    public static final class TranslatedBox {
        final Rect rect;
        final String sourceText;
        final String text;
        final int bgColor;
        final int textColor;
        TranslatedBox(Rect rect, String sourceText, String text, int bgColor, int textColor) {
            this.rect = rect;
            this.sourceText = sourceText;
            this.text = text;
            this.bgColor = bgColor;
            this.textColor = textColor;
        }
    }

    private final Activity activity;
    private final View captureTarget;
    private final FrameLayout overlayRoot;
    private final BoxCanvasView canvasView;
    private final RegionSelectView regionView;
    private final LinearLayout toolbar;
    private final TextView btnTranslate;
    private final TextView btnLive;
    private final TextView btnRegion;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean(false);

    private TranslatorConfig config;
    private MeikiOcrEngine meikiOcr;
    private MlKitOcrEngine mlKitOcr;
    private TextTranslator translator;

    private boolean visible = false;
    private boolean liveMode = false;
    private boolean released = false;
    private Rect cropRegion = null; // in captureTarget coordinates, null = full screen
    private byte[] lastLuma = null;
    private boolean pendingSettle = false;
    private int settleQuietCount = 0;
    private long settleStartMs = 0L;
    private byte[] lastPeekLuma = null;
    private boolean peekPendingSettle = false;
    private int peekQuietCount = 0;
    private long peekSettleStartMs = 0L;
    private volatile int consecutiveUnchangedClean = 0;
    private List<TranslatedBox> lastRenderedBoxes = Collections.emptyList();
    private int emptyLiveStreak = 0;

    private final Runnable liveTick = new Runnable() {
        @Override
        public void run() {
            if (!liveMode || !visible || released) return;
            runPass(true);
            long delay = (pendingSettle || peekPendingSettle) ? LIVE_SETTLE_POLL_MS : LIVE_POLL_MS;
            ui.postDelayed(this, delay);
        }
    };

    private ScreenTranslatorOverlay(Activity activity, View captureTarget) {
        this.activity = activity;
        this.captureTarget = captureTarget;
        this.config = TranslatorConfig.load();
        try {
            MlKitContext.initializeIfNeeded(activity.getApplicationContext());
        }
        catch (Throwable t) {
            Log.w(TAG, "MlKitContext.initializeIfNeeded failed", t);
        }

        overlayRoot = new FrameLayout(activity);
        overlayRoot.setVisibility(View.GONE);

        canvasView = new BoxCanvasView(activity);
        canvasView.setOnClickListener(v -> {
            if (!liveMode && canvasView.hasBoxes()) {
                canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
            }
        });
        overlayRoot.addView(canvasView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        regionView = new RegionSelectView(activity, rect -> {
            cropRegion = rect;
            updateButtons();
            lastLuma = null;
            lastPeekLuma = null;
            peekPendingSettle = false;
            if (liveMode) runPass(false);
            else Toast.makeText(activity, rect != null ? "Region set" : "Region reset to full screen", Toast.LENGTH_SHORT).show();
        });
        regionView.setVisibility(View.GONE);
        overlayRoot.addView(regionView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        toolbar = new LinearLayout(activity);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(0xCC181B20);
        barBg.setCornerRadius(dp(18));
        barBg.setStroke(dp(1), 0x55FFFFFF);
        toolbar.setBackground(barBg);
        toolbar.setPadding(dp(6), dp(4), dp(6), dp(4));

        btnTranslate = makePillButton("Translate");
        btnTranslate.setOnClickListener(v -> {
            lastLuma = null;
            lastPeekLuma = null;
            pendingSettle = false;
            settleQuietCount = 0;
            peekPendingSettle = false;
            peekQuietCount = 0;
            consecutiveUnchangedClean = 0;
            lastRenderedBoxes = Collections.emptyList();
            canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
            runPass(false);
        });

        btnLive = makePillButton("Live");
        btnLive.setOnClickListener(v -> {
            liveMode = !liveMode;
            lastLuma = null;
            pendingSettle = false;
            settleQuietCount = 0;
            lastPeekLuma = null;
            peekPendingSettle = false;
            peekQuietCount = 0;
            consecutiveUnchangedClean = 0;
            lastRenderedBoxes = Collections.emptyList();
            emptyLiveStreak = 0;
            updateButtons();
            ui.removeCallbacks(liveTick);
            if (liveMode) {
                runPass(false);
                ui.postDelayed(liveTick, LIVE_POLL_MS);
            }
            else {
                canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
            }
        });

        btnRegion = makePillButton("Area");
        btnRegion.setOnClickListener(v -> {
            if (cropRegion != null) {
                cropRegion = null;
                lastLuma = null;
                lastPeekLuma = null;
                peekPendingSettle = false;
                updateButtons();
                Toast.makeText(activity, "Region reset to full screen", Toast.LENGTH_SHORT).show();
            }
            else {
                regionView.setVisibility(View.VISIBLE);
                Toast.makeText(activity, "Drag a box over the dialogue area", Toast.LENGTH_SHORT).show();
            }
        });

        TextView btnClose = makePillButton("×");
        btnClose.setOnClickListener(v -> hide());

        toolbar.addView(btnTranslate);
        toolbar.addView(btnLive);
        toolbar.addView(btnRegion);
        toolbar.addView(btnClose);

        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        barLp.topMargin = dp(10);
        overlayRoot.addView(toolbar, barLp);

        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content != null) {
            content.addView(overlayRoot, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        updateButtons();
    }

    public static ScreenTranslatorOverlay create(Activity activity, View captureTarget) {
        return new ScreenTranslatorOverlay(activity, captureTarget);
    }

    /**
     * Locates the primary game rendering view (SurfaceView first, then WebView, fallback to content root).
     */
    public static View findCaptureTarget(Activity activity) {
        View root = activity.findViewById(android.R.id.content);
        if (root == null) return null;
        View surface = findViewByClass(root, SurfaceView.class);
        if (surface != null) return surface;
        View web = findViewByClass(root, android.webkit.WebView.class);
        if (web != null) return web;
        return root;
    }

    private static View findViewByClass(View view, Class<?> cls) {
        if (cls.isInstance(view) && view.getVisibility() == View.VISIBLE && view.getWidth() > 0 && view.getHeight() > 0) {
            return view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findViewByClass(vg.getChildAt(i), cls);
                if (found != null) return found;
            }
        }
        return null;
    }

    public boolean isVisible() {
        return visible;
    }

    public void show() {
        if (released) return;
        config = TranslatorConfig.load();
        visible = true;
        overlayRoot.setVisibility(View.VISIBLE);
        overlayRoot.bringToFront();
        updateButtons();
    }

    public void hide() {
        visible = false;
        liveMode = false;
        ui.removeCallbacks(liveTick);
        canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
        regionView.setVisibility(View.GONE);
        overlayRoot.setVisibility(View.GONE);
        lastLuma = null;
        pendingSettle = false;
        settleQuietCount = 0;
        lastPeekLuma = null;
        peekPendingSettle = false;
        peekQuietCount = 0;
        consecutiveUnchangedClean = 0;
        lastRenderedBoxes = Collections.emptyList();
        emptyLiveStreak = 0;
        updateButtons();
    }

    public void toggle() {
        if (visible) hide();
        else show();
    }

    public void release() {
        released = true;
        hide();
        worker.execute(() -> {
            if (meikiOcr != null) { meikiOcr.close(); meikiOcr = null; }
            if (mlKitOcr != null) { mlKitOcr.close(); mlKitOcr = null; }
            if (translator != null) { translator.close(); translator = null; }
        });
        worker.shutdown();
    }

    private void updateButtons() {
        stylePill(btnTranslate, false);
        stylePill(btnLive, liveMode);
        stylePill(btnRegion, cropRegion != null);
    }

    private TextView makePillButton(String label) {
        TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(Color.WHITE);
        tv.setPadding(dp(10), dp(4), dp(10), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(2);
        lp.rightMargin = dp(2);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void stylePill(TextView tv, boolean active) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(active ? 0xDD1E88E5 : 0x44FFFFFF);
        tv.setBackground(bg);
    }

    private void runPass(boolean checkFrameDiff) {
        if (released || captureTarget == null) return;
        if (!busy.compareAndSet(false, true)) return;

        final int viewW = captureTarget.getWidth();
        final int viewH = captureTarget.getHeight();
        if (viewW <= 0 || viewH <= 0) {
            busy.set(false);
            return;
        }

        // Capture at max 1280px width for crisp OCR + fast PixelCopy
        final float capScale = viewW > 1280 ? (1280f / viewW) : 1f;
        final int bmpW = Math.max(1, Math.round(viewW * capScale));
        final int bmpH = Math.max(1, Math.round(viewH * capScale));
        final Bitmap frame = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888);

        if (captureTarget instanceof SurfaceView) {
            SurfaceView sv = (SurfaceView) captureTarget;
            int[] svLoc = new int[2];
            int[] ovLoc = new int[2];
            sv.getLocationInWindow(svLoc);
            overlayRoot.getLocationInWindow(ovLoc);
            final int viewOffX = svLoc[0] - ovLoc[0];
            final int viewOffY = svLoc[1] - ovLoc[1];
            try {
                PixelCopy.request(sv, frame, result -> {
                    if (result == PixelCopy.SUCCESS && !isBlankBitmap(frame)) {
                        processCapturedBitmap(frame, viewW, viewH, viewOffX, viewOffY, checkFrameDiff);
                    }
                    else {
                        frame.recycle();
                        captureWindowFallback(bmpW, bmpH, viewW, viewH, checkFrameDiff);
                    }
                }, ui);
            }
            catch (Throwable t) {
                frame.recycle();
                captureWindowFallback(bmpW, bmpH, viewW, viewH, checkFrameDiff);
            }
        }
        else {
            frame.recycle();
            captureWindowFallback(bmpW, bmpH, viewW, viewH, checkFrameDiff);
        }
    }

    /**
     * Captures the GPU-composited Activity window via PixelCopy (works for WebGL WebViews and
     * SurfaceViews that return blank on direct SurfaceView PixelCopy), temporarily hiding our
     * overlay for the single copy call so we never OCR our own translated boxes.
     */
    private void captureWindowFallback(int bmpW, int bmpH, int viewW, int viewH, boolean checkFrameDiff) {
        Window window = activity.getWindow();
        if (window == null) {
            busy.set(false);
            return;
        }
        final int winW = overlayRoot.getWidth() > 0 ? overlayRoot.getWidth() : viewW;
        final int winH = overlayRoot.getHeight() > 0 ? overlayRoot.getHeight() : viewH;

        // In Live mode when boxes are already shown (or while waiting for a detected change to settle),
        // peek WITHOUT hiding canvasView first. The moment a change is detected, clear the stale boxes
        // immediately so the user doesn't see old text AND we get an unobstructed view of typewriter text.
        if (checkFrameDiff && (canvasView.hasBoxes() || peekPendingSettle)) {
            final Bitmap peekBmp = Bitmap.createBitmap(DIFF_W, DIFF_H, Bitmap.Config.ARGB_8888);
            final Rect region = cropRegion;
            Rect srcRect = null;
            if (region != null && region.width() >= 4 && region.height() >= 4) {
                int[] ovLoc = new int[2];
                overlayRoot.getLocationInWindow(ovLoc);
                int l = Math.max(0, region.left + ovLoc[0]);
                int t = Math.max(0, region.top + ovLoc[1]);
                int r = Math.min(winW + ovLoc[0], region.right + ovLoc[0]);
                int b = Math.min(winH + ovLoc[1], region.bottom + ovLoc[1]);
                if (r - l >= 4 && b - t >= 4) srcRect = new Rect(l, t, r, b);
            }
            PixelCopy.OnPixelCopyFinishedListener onPeek = result -> {
                if (result != PixelCopy.SUCCESS) {
                    peekBmp.recycle();
                    busy.set(false);
                    return;
                }
                byte[] cur = sampleLuma(peekBmp);
                peekBmp.recycle();
                if (lastPeekLuma == null) {
                    lastPeekLuma = cur;
                    peekQuietCount = 0;
                    busy.set(false);
                    return;
                }
                float diff = maxBlockMeanAbsDiff(lastPeekLuma, cur);
                // Ignore subtle pulsing cursor highlights; adaptively raise threshold after no-op clean captures
                // so a continuously pulsing menu cursor never causes repeated overlay flashes.
                float thresh = canvasView.hasBoxes()
                    ? Math.min(18.0f, 3.2f + consecutiveUnchangedClean * 6.0f)
                    : 3.5f;
                long now = System.currentTimeMillis();
                if (diff >= thresh) {
                    // Cap settle wait so continuously pulsing menu cursors / animations still translate!
                    if (peekPendingSettle && (now - peekSettleStartMs) >= MAX_SETTLE_WAIT_MS) {
                        peekPendingSettle = false;
                        peekQuietCount = 0;
                        peekSettleStartMs = 0L;
                        lastPeekLuma = null;
                        captureWindowClean(window, winW, winH, false);
                        return;
                    }
                    // Only hide stale boxes early on a major visual change (e.g. dialogue box closed / new screen),
                    // NOT on small cursor pulses so menus never flash when text hasn't changed.
                    if (canvasView.hasBoxes() && diff >= 14.0f) {
                        canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
                        lastPeekLuma = null;
                    }
                    else {
                        lastPeekLuma = cur;
                    }
                    if (!peekPendingSettle) peekSettleStartMs = now;
                    peekPendingSettle = true;
                    peekQuietCount = 0;
                    busy.set(false);
                    if (liveMode) {
                        ui.removeCallbacks(liveTick);
                        ui.postDelayed(liveTick, LIVE_SETTLE_POLL_MS);
                    }
                    return;
                }
                if (!peekPendingSettle) {
                    busy.set(false);
                    return; // Completely static -> canvasView was NEVER hidden!
                }
                // Wait for SETTLE_QUIET_TICKS consecutive quiet ticks so typewriter text finishes drawing
                peekQuietCount++;
                if (peekQuietCount < SETTLE_QUIET_TICKS && (now - peekSettleStartMs) < MAX_SETTLE_WAIT_MS) {
                    busy.set(false);
                    if (liveMode) {
                        ui.removeCallbacks(liveTick);
                        ui.postDelayed(liveTick, LIVE_SETTLE_POLL_MS);
                    }
                    return;
                }
                peekPendingSettle = false;
                peekQuietCount = 0;
                peekSettleStartMs = 0L;
                lastPeekLuma = null;
                captureWindowClean(window, winW, winH, false);
            };
            try {
                if (srcRect != null) PixelCopy.request(window, srcRect, peekBmp, onPeek, ui);
                else PixelCopy.request(window, peekBmp, onPeek, ui);
            }
            catch (Throwable t) {
                peekBmp.recycle();
                busy.set(false);
            }
            return;
        }

        lastPeekLuma = null;
        peekPendingSettle = false;
        captureWindowClean(window, winW, winH, checkFrameDiff);
    }

    private void captureWindowClean(Window window, int winW, int winH, boolean checkFrameDiff) {
        final float capScale = winW > 1280 ? (1280f / winW) : 1f;
        final int outW = Math.max(1, Math.round(winW * capScale));
        final int outH = Math.max(1, Math.round(winH * capScale));
        // Hide only canvasView (not the toolbar pill) during the single clean capture.
        // Wait ~45ms (2-3 frames) so SurfaceFlinger finishes compositing without canvasView before PixelCopy.
        final boolean hadBoxes = canvasView.hasBoxes() && canvasView.getVisibility() == View.VISIBLE;
        if (hadBoxes) {
            canvasView.setVisibility(View.INVISIBLE);
            canvasView.invalidate();
        }
        Runnable doCopy = () -> {
            final Bitmap frame = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            try {
                PixelCopy.request(window, frame, result -> {
                    if (hadBoxes && visible && !released) canvasView.setVisibility(View.VISIBLE);
                    if (result == PixelCopy.SUCCESS) {
                        processCapturedBitmap(frame, winW, winH, 0, 0, checkFrameDiff);
                    }
                    else {
                        frame.recycle();
                        busy.set(false);
                    }
                }, ui);
            }
            catch (Throwable t) {
                if (hadBoxes && visible && !released) canvasView.setVisibility(View.VISIBLE);
                frame.recycle();
                busy.set(false);
            }
        };
        if (hadBoxes) ui.postDelayed(doCopy, 45L);
        else overlayRoot.post(doCopy);
    }

    private static boolean isBlankBitmap(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        if (w <= 0 || h <= 0) return true;
        int stepX = Math.max(1, w / 16);
        int stepY = Math.max(1, h / 16);
        for (int y = stepY / 2; y < h; y += stepY) {
            for (int x = stepX / 2; x < w; x += stepX) {
                int p = bmp.getPixel(x, y);
                if (((p >>> 16) & 0xff) > 4 || ((p >>> 8) & 0xff) > 4 || (p & 0xff) > 4) {
                    return false;
                }
            }
        }
        return true;
    }

    private void processCapturedBitmap(Bitmap fullFrame, int viewW, int viewH,
                                       int viewOffX, int viewOffY, boolean checkFrameDiff) {
        final Rect regionInView = cropRegion;
        worker.execute(() -> {
            Bitmap targetBmp = fullFrame;
            int offsetX = 0;
            int offsetY = 0;
            try {
                if (regionInView != null) {
                    float sx = (float) fullFrame.getWidth() / viewW;
                    float sy = (float) fullFrame.getHeight() / viewH;
                    int relLeft = regionInView.left - viewOffX;
                    int relTop = regionInView.top - viewOffY;
                    int x = Math.max(0, Math.min(fullFrame.getWidth() - 2, Math.round(relLeft * sx)));
                    int y = Math.max(0, Math.min(fullFrame.getHeight() - 2, Math.round(relTop * sy)));
                    int w = Math.max(2, Math.min(fullFrame.getWidth() - x, Math.round(regionInView.width() * sx)));
                    int h = Math.max(2, Math.min(fullFrame.getHeight() - y, Math.round(regionInView.height() * sy)));
                    targetBmp = Bitmap.createBitmap(fullFrame, x, y, w, h);
                    offsetX = x;
                    offsetY = y;
                }

                byte[] curLuma = sampleLuma(targetBmp);
                if (checkFrameDiff) {
                    if (lastLuma != null) {
                        float maxBlockDiff = maxBlockMeanAbsDiff(lastLuma, curLuma);
                        long now = System.currentTimeMillis();
                        if (maxBlockDiff < BLOCK_DIFF_THRESHOLD) {
                            if (!pendingSettle) return; // unchanged screen, skip OCR
                            settleQuietCount++;
                            if (settleQuietCount < SETTLE_QUIET_TICKS && (now - settleStartMs) < MAX_SETTLE_WAIT_MS) return;
                            pendingSettle = false;
                            settleQuietCount = 0;
                            settleStartMs = 0L;
                        }
                        else {
                            lastLuma = curLuma;
                            if (pendingSettle && (now - settleStartMs) >= MAX_SETTLE_WAIT_MS) {
                                // Cap settle wait so pulsing cursors / animated menus still translate
                                pendingSettle = false;
                                settleQuietCount = 0;
                                settleStartMs = 0L;
                            }
                            else {
                                if (!pendingSettle) settleStartMs = now;
                                pendingSettle = true;
                                settleQuietCount = 0;
                                // Only hide stale boxes early on a major visual change, not subtle cursor pulses
                                if (canvasView.hasBoxes() && maxBlockDiff >= 14.0f) {
                                    ui.post(() -> canvasView.setBoxes(Collections.emptyList(), 1f, 1f));
                                }
                                return;
                            }
                        }
                    }
                    else {
                        lastLuma = curLuma;
                    }
                }
                else {
                    lastLuma = curLuma;
                    pendingSettle = false;
                    settleQuietCount = 0;
                    settleStartMs = 0L;
                }

                TranslatorConfig cfg = TranslatorConfig.load();
                final float scaleX = (float) viewW / fullFrame.getWidth();
                final float scaleY = (float) viewH / fullFrame.getHeight();
                List<MeikiOcrEngine.TextBlock> blocks = runOcr(targetBmp, cfg);
                blocks = filterBlocksForLanguage(blocks, cfg.sourceLang, offsetX, offsetY, scaleX, scaleY, viewOffX, viewOffY);
                if (blocks.isEmpty()) {
                    emptyLiveStreak = 0;
                    consecutiveUnchangedClean = 0;
                    lastRenderedBoxes = Collections.emptyList();
                    ui.post(() -> {
                        canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
                        if (!liveMode) {
                            Toast.makeText(activity, "No text detected", Toast.LENGTH_SHORT).show();
                        }
                    });
                    return;
                }
                emptyLiveStreak = 0;

                if (TranslatorConfig.isLocalLlmBackend(cfg.backend)) {
                    MnnLlmModels.ModelSpec spec = MnnLlmModels.forBackend(cfg.backend);
                    if (spec != null && !MnnLlmModels.isInstalled(spec)) {
                        ui.post(() -> Toast.makeText(activity,
                            spec.displayName + " not downloaded — open Settings → Screen Translator",
                            Toast.LENGTH_LONG).show());
                        return;
                    }
                }
                if (translator == null) translator = new TextTranslator(cfg, activity.getCacheDir());
                int blockCount = blocks.size();
                Rect[] rects = new Rect[blockCount];
                TranslatedBox[] reused = new TranslatedBox[blockCount];
                int reusedCount = 0;
                for (int i = 0; i < blockCount; i++) {
                    MeikiOcrEngine.TextBlock b = blocks.get(i);
                    rects[i] = new Rect(
                        b.bounds.left + offsetX,
                        b.bounds.top + offsetY,
                        b.bounds.right + offsetX,
                        b.bounds.bottom + offsetY
                    );
                    if (liveMode) {
                        TranslatedBox existing = findMatchingBox(lastRenderedBoxes, rects[i], b.text);
                        if (existing != null) {
                            reused[i] = existing;
                            reusedCount++;
                        }
                    }
                }

                // If every box matched an already-rendered box in Live mode, keep overlay completely static
                // and back off peek sensitivity so pulsing menu cursors don't keep triggering clean captures.
                if (liveMode && reusedCount == blockCount && blockCount == lastRenderedBoxes.size() && canvasView.hasBoxes()) {
                    consecutiveUnchangedClean = Math.min(3, consecutiveUnchangedClean + 1);
                    return;
                }

                // Clear previous translated text before starting translation of the new frame
                if (canvasView.hasBoxes()) {
                    ui.post(() -> canvasView.setBoxes(Collections.emptyList(), 1f, 1f));
                }

                List<TranslatedBox> out = new ArrayList<>(blockCount);
                for (int i = 0; i < blockCount; i++) {
                    if (reused[i] != null) {
                        out.add(reused[i]);
                        continue;
                    }
                    MeikiOcrEngine.TextBlock b = blocks.get(i);
                    String tr;
                    try {
                        tr = translator.translate(b.text);
                    }
                    catch (Exception e) {
                        Log.w(TAG, "Translate failed: " + e.getMessage());
                        tr = b.text;
                    }
                    int sampledBg = sampleBoxBgColor(fullFrame, rects[i]);
                    int textCol = isLightColor(sampledBg) ? 0xFF14161A : Color.WHITE;
                    out.add(new TranslatedBox(rects[i], b.text, tr, sampledBg, textCol));
                }

                consecutiveUnchangedClean = 0;
                lastRenderedBoxes = out;
                ui.post(() -> canvasView.setBoxes(out, scaleX, scaleY, viewOffX, viewOffY));
            }
            catch (Throwable t) {
                Log.e(TAG, "OCR/translate pass failed", t);
                if (!checkFrameDiff) {
                    ui.post(() -> Toast.makeText(activity, "Translate error: " + t.getMessage(), Toast.LENGTH_SHORT).show());
                }
            }
            finally {
                if (targetBmp != fullFrame && !targetBmp.isRecycled()) targetBmp.recycle();
                if (!fullFrame.isRecycled()) fullFrame.recycle();
                busy.set(false);
            }
        });
    }

    private List<MeikiOcrEngine.TextBlock> filterBlocksForLanguage(
            List<MeikiOcrEngine.TextBlock> blocks, String sourceLang,
            int bmpOffX, int bmpOffY, float scaleX, float scaleY, int viewOffX, int viewOffY) {
        if (blocks == null || blocks.isEmpty()) return Collections.emptyList();
        boolean requireCjk = "ja".equalsIgnoreCase(sourceLang)
            || "zh".equalsIgnoreCase(sourceLang)
            || "ko".equalsIgnoreCase(sourceLang);
        int ovW = overlayRoot.getWidth();
        int menuExcludeX = ovW > 0 ? (ovW - dp(72)) : Integer.MAX_VALUE;
        int menuExcludeY = dp(72);
        List<MeikiOcrEngine.TextBlock> out = new ArrayList<>(blocks.size());
        for (MeikiOcrEngine.TextBlock b : blocks) {
            if (b.text == null) continue;
            String s = b.text.trim();
            if (s.isEmpty()) continue;
            if (requireCjk && !containsCjkOrKana(s)) continue;
            // Skip OCR artifacts over our own top-right 3-dots menu button
            float scrLeft = (b.bounds.left + bmpOffX) * scaleX + viewOffX;
            float scrTop = (b.bounds.top + bmpOffY) * scaleY + viewOffY;
            if (scrLeft >= menuExcludeX && scrTop <= menuExcludeY) continue;
            out.add(b);
        }
        return out;
    }

    private static boolean containsCjkOrKana(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            // Hiragana, Katakana, CJK Unified Ideographs, Hangul Syllables
            if ((c >= 0x3040 && c <= 0x30FF)
                || (c >= 0x4E00 && c <= 0x9FFF)
                || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0xAC00 && c <= 0xD7AF)) {
                return true;
            }
        }
        return false;
    }

    private List<MeikiOcrEngine.TextBlock> runOcr(Bitmap bmp, TranslatorConfig cfg) {
        boolean wantMeiki = TranslatorConfig.OCR_MEIKI.equals(cfg.ocrEngine)
            && "ja".equalsIgnoreCase(cfg.sourceLang)
            && MeikiOcrEngine.isInstalled();
        if (wantMeiki) {
            try {
                if (meikiOcr == null) meikiOcr = MeikiOcrEngine.open();
                return meikiOcr.recognizeFrame(bmp);
            }
            catch (Throwable t) {
                Log.w(TAG, "Meiki OCR failed, falling back to ML Kit", t);
            }
        }
        if (mlKitOcr == null || !cfg.sourceLang.equalsIgnoreCase(mlKitOcr.getSourceLang())) {
            if (mlKitOcr != null) mlKitOcr.close();
            mlKitOcr = new MlKitOcrEngine(cfg.sourceLang);
        }
        return mlKitOcr.recognizeFrame(bmp);
    }

    /** Samples the perimeter pixels around an OCR box to blend naturally with the game UI (~83% opacity). */
    private static int sampleBoxBgColor(Bitmap bmp, Rect r) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int x1 = Math.max(0, Math.min(w - 1, r.left));
        int y1 = Math.max(0, Math.min(h - 1, r.top));
        int x2 = Math.max(x1, Math.min(w - 1, r.right - 1));
        int y2 = Math.max(y1, Math.min(h - 1, r.bottom - 1));
        long sumR = 0, sumG = 0, sumB = 0;
        int count = 0;
        int stepX = Math.max(1, (x2 - x1) / 8);
        for (int x = x1; x <= x2; x += stepX) {
            int p1 = bmp.getPixel(x, y1);
            sumR += (p1 >>> 16) & 0xff; sumG += (p1 >>> 8) & 0xff; sumB += p1 & 0xff; count++;
            int p2 = bmp.getPixel(x, y2);
            sumR += (p2 >>> 16) & 0xff; sumG += (p2 >>> 8) & 0xff; sumB += p2 & 0xff; count++;
        }
        int stepY = Math.max(1, (y2 - y1) / 4);
        for (int y = y1; y <= y2; y += stepY) {
            int p1 = bmp.getPixel(x1, y);
            sumR += (p1 >>> 16) & 0xff; sumG += (p1 >>> 8) & 0xff; sumB += p1 & 0xff; count++;
            int p2 = bmp.getPixel(x2, y);
            sumR += (p2 >>> 16) & 0xff; sumG += (p2 >>> 8) & 0xff; sumB += p2 & 0xff; count++;
        }
        if (count == 0) return 0xD4101218;
        int cr = (int) (sumR / count);
        int cg = (int) (sumG / count);
        int cb = (int) (sumB / count);
        return Color.argb(0xD4, cr, cg, cb);
    }

    private static boolean isLightColor(int color) {
        int r = (color >>> 16) & 0xff;
        int g = (color >>> 8) & 0xff;
        int b = color & 0xff;
        return (r * 299 + g * 587 + b * 114) / 1000 > 165;
    }

    /**
     * Reuses an already-rendered TranslatedBox if a new OCR block sits at roughly the same location
     * and has >= 85% similar normalized text (ignoring punctuation/whitespace OCR jitter).
     */
    private static TranslatedBox findMatchingBox(List<TranslatedBox> prev, Rect r, String ocrText) {
        if (prev == null || prev.isEmpty() || ocrText == null) return null;
        String normNew = normalizeForMatch(ocrText);
        if (normNew.isEmpty()) return null;
        for (TranslatedBox tb : prev) {
            if (!rectsNear(tb.rect, r)) continue;
            String normOld = normalizeForMatch(tb.sourceText);
            if (normNew.equals(normOld)) return tb;
            if (textSimilarity(normOld, normNew) >= 0.85f) return tb;
        }
        return null;
    }

    private static boolean rectsNear(Rect a, Rect b) {
        int tol = Math.max(24, Math.min(a.height(), b.height()));
        return Math.abs(a.left - b.left) <= tol
            && Math.abs(a.top - b.top) <= tol
            && Math.abs(a.right - b.right) <= tol * 2
            && Math.abs(a.bottom - b.bottom) <= tol;
    }

    private static String normalizeForMatch(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c) || (c >= 0x3040 && c <= 0x30FF) || (c >= 0x4E00 && c <= 0x9FFF)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    private static float textSimilarity(String a, String b) {
        int la = a.length();
        int lb = b.length();
        if (la == 0 || lb == 0) return 0f;
        int maxL = Math.max(la, lb);
        if (Math.abs(la - lb) > maxL * 0.25f) return 0f;
        int[] prev = new int[lb + 1];
        int[] curr = new int[lb + 1];
        for (int j = 0; j <= lb; j++) prev[j] = j;
        for (int i = 1; i <= la; i++) {
            curr[0] = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= lb; j++) {
                int cost = (ca == b.charAt(j - 1)) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev; prev = curr; curr = tmp;
        }
        return 1f - ((float) prev[lb] / maxL);
    }

    private static byte[] sampleLuma(Bitmap bmp) {
        Bitmap small = Bitmap.createScaledBitmap(bmp, DIFF_W, DIFF_H, false);
        int[] px = new int[DIFF_W * DIFF_H];
        small.getPixels(px, 0, DIFF_W, 0, 0, DIFF_W, DIFF_H);
        if (small != bmp) small.recycle();
        byte[] luma = new byte[px.length];
        for (int i = 0; i < px.length; i++) {
            int p = px[i];
            int y = (((p >>> 16) & 0xff) * 77 + ((p >>> 8) & 0xff) * 150 + (p & 0xff) * 29) >>> 8;
            luma[i] = (byte) y;
        }
        return luma;
    }

    /** Computes the maximum mean absolute luma difference across an 8x6 grid of local blocks. */
    private static float maxBlockMeanAbsDiff(byte[] a, byte[] b) {
        if (a.length != b.length || a.length != DIFF_W * DIFF_H) return 255f;
        final int cols = 8;
        final int rows = 6;
        final int bw = DIFF_W / cols; // 12
        final int bh = DIFF_H / rows; // 9
        final float blockPixels = bw * bh;
        float maxDiff = 0f;
        for (int by = 0; by < rows; by++) {
            int y0 = by * bh;
            for (int bx = 0; bx < cols; bx++) {
                int x0 = bx * bw;
                long sum = 0;
                for (int y = y0; y < y0 + bh; y++) {
                    int row = y * DIFF_W;
                    for (int x = x0; x < x0 + bw; x++) {
                        int idx = row + x;
                        sum += Math.abs((a[idx] & 0xff) - (b[idx] & 0xff));
                    }
                }
                float d = sum / blockPixels;
                if (d > maxDiff) maxDiff = d;
            }
        }
        return maxDiff;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v, activity.getResources().getDisplayMetrics()));
    }

    /**
     * Draws tight, PlayTranslate-style semi-transparent boxes mapped accurately onto OCR bounds:
     * small padding, midline de-overlap between neighbouring boxes, and fine-grained auto-fit
     * text sizing that stays inside the original text's footprint whenever possible.
     */
    private final class BoxCanvasView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private List<TranslatedBox> boxes = Collections.emptyList();
        private float sx = 1f, sy = 1f;
        private float offX = 0f, offY = 0f;

        BoxCanvasView(Context context) {
            super(context);
            bgPaint.setColor(0xF80E1016);
            bgPaint.setStyle(Paint.Style.FILL);
            borderPaint.setColor(0x00000000);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(0f);
            textPaint.setColor(Color.WHITE);
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);
        }

        boolean hasBoxes() {
            return !boxes.isEmpty();
        }

        void setBoxes(List<TranslatedBox> boxes, float sx, float sy) {
            setBoxes(boxes, sx, sy, 0f, 0f);
        }

        void setBoxes(List<TranslatedBox> boxes, float sx, float sy, float offX, float offY) {
            this.boxes = boxes != null ? boxes : Collections.emptyList();
            this.sx = sx;
            this.sy = sy;
            this.offX = offX;
            this.offY = offY;
            setClickable(!this.boxes.isEmpty() && !liveMode);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int n = boxes.size();
            if (n == 0) return;

            float viewW = getWidth();
            float viewH = getHeight();
            float pad = dp(3);
            float inset = dp(3);
            float radius = dp(4);
            float margin = dp(2);

            // 1. Map unpadded OCR source rects and tight padded draw rects
            RectF[] srcRects = new RectF[n];
            RectF[] drawRects = new RectF[n];
            for (int i = 0; i < n; i++) {
                Rect r = boxes.get(i).rect;
                RectF sr = new RectF(
                    Math.max(margin, r.left * sx + offX),
                    Math.max(margin, r.top * sy + offY),
                    Math.min(viewW - margin, r.right * sx + offX),
                    Math.min(viewH - margin, r.bottom * sy + offY)
                );
                srcRects[i] = sr;
                drawRects[i] = new RectF(
                    Math.max(margin, sr.left - pad),
                    Math.max(margin, sr.top - pad),
                    Math.min(viewW - margin, sr.right + pad),
                    Math.min(viewH - margin, sr.bottom + pad)
                );
            }

            // 2. Midline de-overlap pass (PlayTranslate Pass 1): split overlapping padding bands
            //    without carving inside each box's actual OCR text rect.
            Integer[] order = new Integer[n];
            for (int i = 0; i < n; i++) order[i] = i;
            java.util.Arrays.sort(order, (a, b) -> Float.compare(drawRects[a].top, drawRects[b].top));
            for (int a = 0; a < n; a++) {
                int i = order[a];
                RectF ri = drawRects[i];
                RectF si = srcRects[i];
                for (int b = a + 1; b < n; b++) {
                    int j = order[b];
                    RectF rj = drawRects[j];
                    if (ri.bottom <= rj.top || ri.left >= rj.right || ri.right <= rj.left) continue;
                    RectF sj = srcRects[j];
                    boolean yDisjoint = si.bottom <= sj.top || sj.bottom <= si.top;
                    boolean xDisjoint = si.right <= sj.left || sj.right <= si.left;
                    if (yDisjoint || !xDisjoint) {
                        float mid = (ri.bottom + rj.top) / 2f;
                        ri.bottom = Math.min(ri.bottom, Math.max(si.bottom, mid));
                        rj.top = Math.max(rj.top, Math.min(sj.top, mid));
                    }
                    else {
                        boolean iLeft = si.right <= sj.left;
                        RectF lRect = iLeft ? ri : rj;
                        RectF rRect = iLeft ? rj : ri;
                        RectF lSrc = iLeft ? si : sj;
                        RectF rSrc = iLeft ? sj : si;
                        float mid = (lSrc.right + rSrc.left) / 2f;
                        lRect.right = Math.min(lRect.right, Math.max(lSrc.right, mid));
                        rRect.left = Math.max(rRect.left, Math.min(rSrc.left, mid));
                    }
                }
            }

            // 3. Auto-fit text tightly into each resolved box (PlayTranslate-style)
            for (int i = 0; i < n; i++) {
                RectF rf = drawRects[i];
                TranslatedBox tb = boxes.get(i);
                String text = tb.text;
                float boxW = Math.max(dp(24), rf.width());
                float boxH = Math.max(dp(14), rf.height());

                int innerW = Math.max(dp(18), Math.round(boxW - inset * 2));
                int innerH = Math.max(dp(10), Math.round(boxH - inset * 2));
                boolean isShortLabel = boxW < dp(140) && text.length() <= 14;
                Layout.Alignment align = isShortLabel ? Layout.Alignment.ALIGN_CENTER : Layout.Alignment.ALIGN_NORMAL;
                textPaint.setColor(tb.textColor);
                StaticLayout layout = fitText(text, innerW, innerH, align);

                // Only expand height slightly if even at min font size the translation still wraps taller
                float finalH = Math.max(boxH, layout.getHeight() + inset * 2);
                float top = rf.top;
                if (top + finalH > viewH - margin) {
                    top = Math.max(margin, viewH - margin - finalH);
                }
                RectF drawRf = new RectF(rf.left, top, rf.left + boxW, top + finalH);
                bgPaint.setColor(tb.bgColor);
                canvas.drawRoundRect(drawRf, dp(3), dp(3), bgPaint);

                canvas.save();
                canvas.translate(drawRf.left + inset, drawRf.top + (finalH - layout.getHeight()) / 2f);
                layout.draw(canvas);
                canvas.restore();
            }
        }

        private StaticLayout fitText(String text, int width, int maxHeight, Layout.Alignment align) {
            float density = getResources().getDisplayMetrics().scaledDensity;
            // Scale freely up to fill the OCR box height (just like PlayTranslate)
            float maxPx = Math.min(maxHeight * 0.90f, 34f * density);
            float minPx = 7f * density;
            if (maxPx < minPx) maxPx = minPx;

            float lo = minPx;
            float hi = maxPx;
            StaticLayout best = buildLayout(text, width, minPx, align);
            if (best.getHeight() <= maxHeight) {
                for (int iter = 0; iter < 10; iter++) {
                    float mid = (lo + hi) * 0.5f;
                    StaticLayout cand = buildLayout(text, width, mid, align);
                    if (cand.getHeight() <= maxHeight) {
                        best = cand;
                        lo = mid;
                    }
                    else {
                        hi = mid;
                    }
                }
            }
            return best;
        }

        private StaticLayout buildLayout(String text, int width, float textSizePx, Layout.Alignment align) {
            textPaint.setTextSize(textSizePx);
            return StaticLayout.Builder.obtain(text, 0, text.length(), textPaint, width)
                .setAlignment(align)
                .setLineSpacing(0f, 1.02f)
                .setIncludePad(false)
                .build();
        }
    }

    private interface RegionCallback { void onSelected(Rect rect); }

    /** Full-screen drag-to-select dialogue region view. */
    private final class RegionSelectView extends View {
        private final RegionCallback callback;
        private final Paint dimPaint = new Paint();
        private final Paint rectPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float startX, startY, curX, curY;
        private boolean dragging = false;

        RegionSelectView(Context context, RegionCallback callback) {
            super(context);
            this.callback = callback;
            dimPaint.setColor(0x66000000);
            rectPaint.setColor(0xFF4FC3F7);
            rectPaint.setStyle(Paint.Style.STROKE);
            rectPaint.setStrokeWidth(dp(2));
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startX = curX = e.getX();
                    startY = curY = e.getY();
                    dragging = true;
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    curX = e.getX();
                    curY = e.getY();
                    invalidate();
                    return true;
                case MotionEvent.ACTION_UP:
                    dragging = false;
                    int l = Math.round(Math.min(startX, curX));
                    int t = Math.round(Math.min(startY, curY));
                    int r = Math.round(Math.max(startX, curX));
                    int b = Math.round(Math.max(startY, curY));
                    setVisibility(View.GONE);
                    callback.onSelected((r - l > dp(24) && b - t > dp(24)) ? new Rect(l, t, r, b) : null);
                    return true;
            }
            return super.onTouchEvent(e);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.drawRect(0, 0, getWidth(), getHeight(), dimPaint);
            if (dragging) {
                canvas.drawRect(Math.min(startX, curX), Math.min(startY, curY),
                    Math.max(startX, curX), Math.max(startY, curY), rectPaint);
            }
        }
    }
}
