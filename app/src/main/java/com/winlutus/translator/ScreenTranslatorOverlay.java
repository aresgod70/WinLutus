package com.winlutus.translator;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
    private static final long MAX_SETTLE_WAIT_MS = 2200L;
    private static final int OCR_MAX_CAPTURE_W = 2560;
    private static final int DIFF_W = 96;
    private static final int DIFF_H = 54;
    private static final float BLOCK_DIFF_THRESHOLD = 4.0f;
    private static final float BLOCK_SETTLE_THRESHOLD = 1.8f;
    /** Block change that counts as text changing: through our 83%-opaque boxes (peek) and without them. */
    private static final float PEEK_TEXT_CHANGE_THRESHOLD = 4.0f;
    private static final float SURFACE_TEXT_CHANGE_THRESHOLD = 8.0f;

    public static final class TranslatedBox {
        final Rect rect;
        final String sourceText;
        final String text;
        final int bgColor;
        final int textColor;
        /** Rows the original text has. */
        final int lineCount;
        /** Where the letters of the original text are; null when they could not be told apart. */
        volatile LetterPoints letters;
        TranslatedBox(Rect rect, String sourceText, String text, int bgColor, int textColor, int lineCount, LetterPoints letters) {
            this.rect = rect;
            this.sourceText = sourceText;
            this.text = text;
            this.bgColor = bgColor;
            this.textColor = textColor;
            this.lineCount = lineCount;
            this.letters = letters;
        }
    }

    private final Activity activity;
    private final View captureTarget;
    private final String gameKey;
    private final String gameDisplayName;
    private final FrameLayout overlayRoot;
    private final BoxCanvasView canvasView;
    private final RegionSelectView regionView;
    private final LinearLayout toolbar;
    private final TextView btnHandle;
    private final LinearLayout menuGroup;
    private final TextView btnTranslate;
    private final TextView btnLive;
    private final TextView btnRegion;
    private final TextView btnPrompt;
    private final TextView btnRecords;
    private final TextView btnClearCtx;
    private final TextView btnClose;
    private boolean menuExpanded = false;
    private boolean toolbarPositioned = false;
    private float savedCollapsedX = -1f;
    private float savedCollapsedY = -1f;
    private int menuCorner = 0; // 0=TopRight, 1=TopLeft, 2=BottomRight, 3=BottomLeft
    private volatile String gamePrompt = "";

    private static final int MAX_RECORDS = 500;
    private static final class TranslationRecord {
        final int number;
        final String source;
        final String translated;
        TranslationRecord(int number, String source, String translated) {
            this.number = number;
            this.source = source;
            this.translated = translated;
        }
    }
    private final List<TranslationRecord> translationRecords = new ArrayList<>();
    private final java.util.HashSet<String> recordedSources = new java.util.HashSet<>();
    private int nextRecordNumber = 1;
    private volatile boolean recordingEnabled = false;
    private java.io.File recordFile = null;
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
    private volatile long noisySurfaceMask = 0L;
    private volatile long pendingSurfaceChangeMask = 0L;
    private byte[] lastPeekLuma = null;
    private boolean peekPendingSettle = false;
    private int peekQuietCount = 0;
    private long peekSettleStartMs = 0L;
    private volatile long noisyPeekMask = 0L;
    private volatile long pendingPeekChangeMask = 0L;
    private List<TranslatedBox> lastRenderedBoxes = Collections.emptyList();
    private int emptyLiveStreak = 0;
    /** Live passes in a row where a shown box was not read again (OCR misses a line now and then). */
    private int missedBoxStreak = 0;
    /** Diff-grid blocks (8x6 over the read area) under the boxes on screen. */
    private volatile long shownTextMask = 0L;

    /**
     * Without a tap or key press the translation stays up until the text under it changes: at least
     * two blocks under the shown boxes changed strongly (a blinking "next" arrow is one block; an
     * animation elsewhere is none). A one-block text needs a big change.
     */
    private boolean textAreaChanged(long strongMask, float diff) {
        long text = shownTextMask;
        if (text == 0L) return diff >= 10.0f;
        int hit = Long.bitCount(strongMask & text);
        return hit >= 2 || (hit == 1 && Long.bitCount(text) == 1 && diff >= 10.0f);
    }

    /** Longest pause between two reads of a text that is still there while the picture behind it moves. */
    private static final long MAX_RECHECK_MS = 6000L;
    /** Live reads in a row that found the shown text unchanged, and when the next such read is due. */
    private int unchangedReads = 0;
    private volatile long nextRecheckMs = 0L;
    /** The picture was still moving when the current read was started. */
    private volatile boolean readWhileMoving = false;
    /** New texts seen once over a moving picture; translated only when the next read finds them too. */
    private List<String> unconfirmedTexts = Collections.emptyList();
    private boolean confirmRead = false;

    private boolean recheckDue() {
        return System.currentTimeMillis() >= nextRecheckMs;
    }

    private long settlePollMs() {
        return recheckDue() ? LIVE_SETTLE_POLL_MS : LIVE_POLL_MS;
    }

    private void resetRecheck() {
        unchangedReads = 0;
        nextRecheckMs = 0L;
        unconfirmedTexts = Collections.emptyList();
    }

    /**
     * What became of the texts under the shown boxes, judged by their letters. The frame is either free
     * of our boxes or shows the game through them. Mostly gone counts as gone, a few changed as partly.
     */
    private int shownTextState(Bitmap frame, boolean throughBoxes) {
        int held = 0, gone = 0, unknown = 0;
        for (TranslatedBox tb : lastRenderedBoxes) {
            int state = letterState(tb, frame, throughBoxes);
            if (state == LetterPoints.HELD) held++;
            else if (state == LetterPoints.GONE) gone++;
            else unknown++;
        }
        if (held + gone == 0 || unknown > held + gone) return LetterPoints.UNKNOWN;
        if (gone == 0) return unknown == 0 ? LetterPoints.HELD : LetterPoints.PARTLY;
        return gone > held ? LetterPoints.GONE : LetterPoints.PARTLY;
    }

    private static int letterState(TranslatedBox tb, Bitmap frame, boolean throughBoxes) {
        LetterPoints letters = tb.letters;
        if (letters == null) return LetterPoints.UNKNOWN;
        if (throughBoxes) return letters.seenThrough(framePixels(frame), tb.bgColor);
        return letters.heldIn(framePixels(frame)) ? LetterPoints.HELD : LetterPoints.GONE;
    }

    private static LetterPoints.Frame framePixels(Bitmap frame) {
        int w = frame.getWidth(), h = frame.getHeight();
        return (x, y) -> x >= 0 && y >= 0 && x < w && y < h ? frame.getPixel(x, y) : 0;
    }

    private static LetterPoints findLetters(Bitmap bmp, Rect r, int textColor) {
        int left = Math.max(0, r.left), top = Math.max(0, r.top);
        int w = Math.min(bmp.getWidth(), r.right) - left, h = Math.min(bmp.getHeight(), r.bottom) - top;
        if (w <= 0 || h <= 0) return null;
        int[] pixels = new int[w * h];
        bmp.getPixels(pixels, 0, w, left, top, w, h);
        return LetterPoints.find(pixels, w, h, left, top, textColor);
    }

    private final Runnable liveTick = new Runnable() {
        @Override
        public void run() {
            if (!liveMode || !visible || released) return;
            runPass(true);
            long delay = (pendingSettle || peekPendingSettle) ? settlePollMs() : LIVE_POLL_MS;
            ui.postDelayed(this, delay);
        }
    };

    /** Live-mode decisions, written next to the app log when "save logs to file" is on */
    private static volatile java.io.PrintStream traceOut;
    private volatile long busySinceMs;
    private volatile long lastBusyTraceMs;
    private static volatile boolean traceChecked;

    private void trace(String line) {
        if (!traceChecked) {
            traceChecked = true;
            try {
                android.content.SharedPreferences prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(activity);
                if (prefs.getBoolean("save_logs_to_file", false)) {
                    java.io.File log = new java.io.File(prefs.getString("log_file", com.winlator.widget.LogView.getLogFile().getPath()));
                    java.io.File out = new java.io.File(log.getParentFile(), "translator_log.txt");
                    traceOut = new java.io.PrintStream(new java.io.FileOutputStream(out), true, "UTF-8");
                }
            }
            catch (Throwable t) {
                traceOut = null;
            }
        }
        java.io.PrintStream out = traceOut;
        if (out == null) return;
        String time = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.ENGLISH).format(new java.util.Date());
        synchronized (ScreenTranslatorOverlay.class) {
            out.println(time + "  " + line);
        }
    }

    private static String clip(String s) {
        if (s == null) return "null";
        s = s.replace('\n', ' ');
        return s.length() > 40 ? s.substring(0, 40) + "…" : s;
    }

    private ScreenTranslatorOverlay(Activity activity, View captureTarget, String gameKey) {
        this.activity = activity;
        this.captureTarget = captureTarget;
        this.gameKey = gameKey != null ? gameKey.trim() : "";
        this.gameDisplayName = deriveGameDisplayName(this.gameKey);
        this.gamePrompt = TranslatorConfig.loadGamePrompt(this.gameKey);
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

        regionView = new RegionSelectView(activity, new RegionCallback() {
            @Override
            public void onConfirm(Rect rect) {
                toolbar.setVisibility(View.VISIBLE);
                cropRegion = rect;
                updateButtons();
                lastLuma = null;
                lastPeekLuma = null;
                peekPendingSettle = false;
                peekQuietCount = 0;
                noisyPeekMask = 0L;
                pendingPeekChangeMask = 0L;
                noisySurfaceMask = 0L;
                pendingSurfaceChangeMask = 0L;
                lastRenderedBoxes = Collections.emptyList();
                resetRecheck();
                canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
                if (liveMode) runPass(false);
                else Toast.makeText(activity, rect != null ? "Region set" : "Region reset to full screen", Toast.LENGTH_SHORT).show();
            }

            @Override
            public void onCancel() {
                toolbar.setVisibility(View.VISIBLE);
            }
        });
        regionView.setVisibility(View.GONE);
        overlayRoot.addView(regionView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        toolbar = new LinearLayout(activity);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(dp(4), dp(4), dp(4), dp(4));

        btnHandle = new TextView(activity);
        btnHandle.setText("文A");
        btnHandle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btnHandle.setTypeface(Typeface.DEFAULT_BOLD);
        btnHandle.setTextColor(Color.WHITE);
        btnHandle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        btnHandle.setLayoutParams(handleLp);

        // Make the floating button draggable anywhere on screen; tapping toggles expand/retract
        final float[] dragState = new float[5]; // downRawX, downRawY, startX, startY, moved(0/1)
        final int touchSlop = dp(6);
        btnHandle.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    dragState[0] = ev.getRawX();
                    dragState[1] = ev.getRawY();
                    dragState[2] = toolbar.getX();
                    dragState[3] = toolbar.getY();
                    dragState[4] = 0f;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = ev.getRawX() - dragState[0];
                    float dy = ev.getRawY() - dragState[1];
                    if (dragState[4] == 0f && Math.hypot(dx, dy) > touchSlop) {
                        dragState[4] = 1f;
                        savedCollapsedX = -1f;
                        savedCollapsedY = -1f;
                    }
                    if (dragState[4] != 0f) {
                        int pw = overlayRoot.getWidth();
                        int ph = overlayRoot.getHeight();
                        int m = dp(6);
                        float nx = Math.max(m, Math.min(Math.max(m, pw - toolbar.getWidth() - m), dragState[2] + dx));
                        float ny = Math.max(m, Math.min(Math.max(m, ph - toolbar.getHeight() - m), dragState[3] + dy));
                        toolbar.setX(nx);
                        toolbar.setY(ny);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (dragState[4] == 0f) {
                        setMenuExpanded(!menuExpanded);
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    return true;
            }
            return false;
        });

        menuGroup = new LinearLayout(activity);
        menuGroup.setOrientation(LinearLayout.HORIZONTAL);
        menuGroup.setGravity(Gravity.CENTER_VERTICAL);
        menuGroup.setPadding(dp(4), 0, dp(2), 0);
        menuGroup.setVisibility(View.GONE);

        btnTranslate = makePillButton("Translate");
        btnTranslate.setOnClickListener(v -> {
            setMenuExpanded(false);
            lastLuma = null;
            lastPeekLuma = null;
            pendingSettle = false;
            settleQuietCount = 0;
            peekPendingSettle = false;
            peekQuietCount = 0;
            noisyPeekMask = 0L;
            pendingPeekChangeMask = 0L;
            noisySurfaceMask = 0L;
            pendingSurfaceChangeMask = 0L;
            lastRenderedBoxes = Collections.emptyList();
            resetRecheck();
            canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
            runPass(false);
        });

        btnLive = makePillButton("Live");
        btnLive.setOnClickListener(v -> {
            setMenuExpanded(false);
            liveMode = !liveMode;
            lastLuma = null;
            pendingSettle = false;
            settleQuietCount = 0;
            lastPeekLuma = null;
            peekPendingSettle = false;
            peekQuietCount = 0;
            noisyPeekMask = 0L;
            pendingPeekChangeMask = 0L;
            noisySurfaceMask = 0L;
            pendingSurfaceChangeMask = 0L;
            lastRenderedBoxes = Collections.emptyList();
            resetRecheck();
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
            setMenuExpanded(false);
            toolbar.setVisibility(View.GONE);
            regionView.open(cropRegion);
        });

        btnPrompt = makePillButton("Prompt");
        btnPrompt.setOnClickListener(v -> {
            setMenuExpanded(false);
            showGamePromptDialog();
        });

        btnRecords = makePillButton("Record");
        btnRecords.setOnClickListener(v -> {
            setMenuExpanded(false);
            recordingEnabled = !recordingEnabled;
            if (recordingEnabled) {
                recordFile = TranslatorConfig.getTranslationRecordFile(gameDisplayName, gameKey);
                java.io.File dir = recordFile.getParentFile();
                if (dir != null && !dir.isDirectory()) dir.mkdirs();
                synchronized (translationRecords) {
                    recordedSources.clear();
                    int existing = TranslatorConfig.loadRecordedSources(recordFile, recordedSources);
                    nextRecordNumber = existing + 1;
                }
                Toast.makeText(activity, "Recording: Winlutus/translation/" + recordFile.getName(), Toast.LENGTH_SHORT).show();
            }
            else {
                Toast.makeText(activity, "Recording stopped", Toast.LENGTH_SHORT).show();
            }
            updateButtons();
        });
        btnRecords.setOnLongClickListener(v -> {
            setMenuExpanded(false);
            showRecordsDialog();
            return true;
        });

        btnClearCtx = makePillButton("Clear");
        btnClearCtx.setOnClickListener(v -> {
            setMenuExpanded(false);
            if (translator != null) {
                translator.clearContext();
                translator.clearCache();
            }
            Toast.makeText(activity, "Translation context cleared", Toast.LENGTH_SHORT).show();
        });

        btnClose = makePillButton("Close");
        btnClose.setOnClickListener(v -> hide());

        menuGroup.addView(btnTranslate);
        menuGroup.addView(btnLive);
        menuGroup.addView(btnRegion);
        menuGroup.addView(btnPrompt);
        menuGroup.addView(btnRecords);
        menuGroup.addView(btnClearCtx);
        menuGroup.addView(btnClose);

        toolbar.addView(btnHandle);
        toolbar.addView(menuGroup);

        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        overlayRoot.addView(toolbar, barLp);

        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content != null) {
            content.addView(overlayRoot, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        updateButtons();
    }

    public static ScreenTranslatorOverlay create(Activity activity, View captureTarget) {
        return new ScreenTranslatorOverlay(activity, captureTarget, "");
    }

    public static ScreenTranslatorOverlay create(Activity activity, View captureTarget, String gameKey) {
        return new ScreenTranslatorOverlay(activity, captureTarget, gameKey);
    }

    private static String deriveGameDisplayName(String key) {
        if (key == null || key.isEmpty()) return "This Game";
        String clean = key.replace('\\', '/');
        while (clean.endsWith("/") && clean.length() > 1) {
            clean = clean.substring(0, clean.length() - 1);
        }
        int slash = clean.lastIndexOf('/');
        String base = (slash >= 0 && slash + 1 < clean.length()) ? clean.substring(slash + 1) : clean;
        return base.isEmpty() ? "This Game" : base;
    }

    private void showGamePromptDialog() {
        String key = !gameKey.isEmpty() ? gameKey : "default";
        final EditText input = new EditText(activity);
        input.setText(gamePrompt);
        input.setHint("e.g. Main character is female (she/her).\nNames, one per line: ルイナ = Luina");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(3);
        input.setMaxLines(6);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(0x88CCCCCC);
        int pad = dp(14);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, dp(8), pad, dp(4));
        box.addView(input, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        String normKey = TranslatorConfig.normalizeGameKey(key);
        AlertDialog dlg = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Game Prompt: " + gameDisplayName)
            .setMessage("Saved under ID: " + normKey + "\nExtra LLM instructions for this game (character genders, tone)."
                + "\nLines like \"ルイナ = Luina\" are names: every model keeps that spelling.")
            .setView(box)
            .setPositiveButton("Save", (d, w) -> {
                String text = input.getText() != null ? input.getText().toString().trim() : "";
                applyGamePrompt(key, text);
            })
            .setNeutralButton("Clear", (d, w) -> applyGamePrompt(key, ""))
            .setNegativeButton("Cancel", null)
            .create();
        dlg.show();
        styleDarkDialogWindow(dlg);
    }

    private void applyGamePrompt(String key, String text) {
        gamePrompt = text;
        TranslatorConfig.saveGamePrompt(key, text);
        if (translator != null) {
            translator.setGamePrompt(text);
            translator.clearContext();
        }
        updateButtons();
        lastLuma = null;
        lastPeekLuma = null;
        pendingSettle = false;
        peekPendingSettle = false;
        lastRenderedBoxes = Collections.emptyList();
        resetRecheck();
        if (liveMode) {
            canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
            runPass(false);
        }
        Toast.makeText(activity,
            text.isEmpty() ? "Game prompt cleared" : "Game prompt saved",
            Toast.LENGTH_SHORT).show();
    }

    private void recordTranslation(String source, String translated) {
        if (!recordingEnabled) return;
        if (translated == null || translated.trim().isEmpty()) return;
        String src = source != null ? source.replace('\r', ' ').replace('\n', ' ').trim() : "";
        String tr = translated.replace('\r', ' ').replace('\n', ' ').trim();
        String uniqueKey = !src.isEmpty() ? src : tr;
        int num;
        synchronized (translationRecords) {
            if (!recordedSources.add(uniqueKey)) return; // Already recorded in this game's file
            if (translationRecords.size() >= MAX_RECORDS) {
                translationRecords.remove(0);
            }
            num = nextRecordNumber++;
            translationRecords.add(new TranslationRecord(num, src, tr));
        }
        java.io.File f = recordFile;
        if (f == null) {
            f = TranslatorConfig.getTranslationRecordFile(gameDisplayName, gameKey);
            recordFile = f;
        }
        TranslatorConfig.appendTranslationRecord(f, num, src, tr);
    }

    private void showRecordsDialog() {
        List<TranslationRecord> snapshot;
        synchronized (translationRecords) {
            snapshot = new ArrayList<>(translationRecords);
        }

        ScrollView scroll = new ScrollView(activity);
        TextView tv = new TextView(activity);
        int pad = dp(14);
        tv.setPadding(pad, dp(10), pad, dp(10));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTextColor(Color.WHITE);
        tv.setTextIsSelectable(true);

        final StringBuilder plainCopy = new StringBuilder();
        if (snapshot.isEmpty()) {
            tv.setText("No translations recorded yet.");
            tv.setTextColor(0xAAFFFFFF);
        }
        else {
            SpannableStringBuilder ssb = new SpannableStringBuilder();
            for (int i = 0; i < snapshot.size(); i++) {
                TranslationRecord rec = snapshot.get(i);
                if (i > 0) ssb.append("\n\n");
                int numStart = ssb.length();
                ssb.append("#").append(String.valueOf(rec.number)).append("  ");
                ssb.setSpan(new ForegroundColorSpan(0xFF4FC3F7), numStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ssb.setSpan(new StyleSpan(Typeface.BOLD), numStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ssb.append(rec.translated);
                if (!rec.source.isEmpty() && !rec.source.equals(rec.translated)) {
                    int srcStart = ssb.length();
                    ssb.append("\n").append(rec.source);
                    ssb.setSpan(new ForegroundColorSpan(0x99CCCCCC), srcStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                if (plainCopy.length() > 0) plainCopy.append("\n");
                plainCopy.append("#").append(rec.number).append(" ").append(rec.translated);
            }
            tv.setText(ssb);
        }
        scroll.addView(tv, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));

        AlertDialog dlg = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Translation Records (" + snapshot.size() + ")")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy All", (d, w) -> {
                if (plainCopy.length() == 0) return;
                ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("WinLutus Translations", plainCopy.toString()));
                    Toast.makeText(activity, "Copied " + snapshot.size() + " records", Toast.LENGTH_SHORT).show();
                }
            })
            .setNegativeButton("Clear Log", (d, w) -> {
                synchronized (translationRecords) {
                    translationRecords.clear();
                    nextRecordNumber = 1;
                }
                Toast.makeText(activity, "Records cleared", Toast.LENGTH_SHORT).show();
            })
            .create();
        dlg.show();
        styleDarkDialogWindow(dlg);
    }

    private void styleDarkDialogWindow(AlertDialog dlg) {
        if (dlg == null || dlg.getWindow() == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF13161B);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), 0xFF2B313C);
        dlg.getWindow().setBackgroundDrawable(bg);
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

    public void setMenuCorner(int corner) {
        this.menuCorner = corner;
    }

    public boolean isVisible() {
        return visible;
    }

    public void show() {
        if (released) return;
        config = TranslatorConfig.load();
        gamePrompt = TranslatorConfig.loadGamePrompt(!gameKey.isEmpty() ? gameKey : "default");
        if (translator != null) translator.setGamePrompt(gamePrompt);
        visible = true;
        overlayRoot.setVisibility(View.VISIBLE);
        overlayRoot.bringToFront();
        setMenuExpanded(false);

        // Auto-start Live mode when activating translator
        liveMode = true;
        lastLuma = null;
        pendingSettle = false;
        settleQuietCount = 0;
        lastPeekLuma = null;
        peekPendingSettle = false;
        peekQuietCount = 0;
        lastRenderedBoxes = Collections.emptyList();
        resetRecheck();
        emptyLiveStreak = 0;
        if (translator != null) translator.clearContext();
        updateButtons();

        ui.removeCallbacks(liveTick);
        overlayRoot.post(() -> {
            if (!visible || released) return;
            if (!toolbarPositioned) {
                int pw = overlayRoot.getWidth();
                int ph = overlayRoot.getHeight();
                int tw = toolbar.getWidth();
                int th = toolbar.getHeight();
                if (pw > 0 && ph > 0 && tw > 0 && th > 0) {
                    boolean right = (menuCorner == 0 || menuCorner == 2);
                    boolean bottom = (menuCorner == 2 || menuCorner == 3);
                    float x = right
                        ? Math.max(dp(8), pw - dp(16) - (dp(44) + tw) / 2f)
                        : Math.max(dp(8), dp(16) + (dp(44) - tw) / 2f);
                    float y = bottom
                        ? Math.max(dp(8), ph - dp(16 + 44 + 8) - th)
                        : dp(16 + 44 + 8);
                    toolbar.setX(x);
                    toolbar.setY(y);
                    toolbarPositioned = true;
                }
            }
            if (liveMode) {
                runPass(false);
                ui.postDelayed(liveTick, LIVE_POLL_MS);
            }
        });
    }

    public void hide() {
        visible = false;
        liveMode = false;
        ui.removeCallbacks(liveTick);
        canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
        regionView.setVisibility(View.GONE);
        setMenuExpanded(false);
        toolbar.setVisibility(View.VISIBLE);
        overlayRoot.setVisibility(View.GONE);
        lastLuma = null;
        pendingSettle = false;
        settleQuietCount = 0;
        lastPeekLuma = null;
        peekPendingSettle = false;
        peekQuietCount = 0;
        lastRenderedBoxes = Collections.emptyList();
        resetRecheck();
        emptyLiveStreak = 0;
        if (translator != null) translator.clearContext();
        updateButtons();
    }

    public void toggle() {
        if (visible) hide();
        else show();
    }

    /** Hides currently displayed translated text immediately (e.g. on user click/button press)
     *  while keeping the translator overlay active and waiting for the next frame to finish settling. */
    public void clearDisplayedText() {
        if (!visible || released) return;
        Runnable clear = () -> {
            if (!visible || released) return;
            if (canvasView.hasBoxes()) {
                canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
            }
            lastRenderedBoxes = Collections.emptyList();
            resetRecheck();
            if (liveMode) {
                long now = System.currentTimeMillis();
                lastPeekLuma = null;
                lastLuma = null;
                peekPendingSettle = true;
                pendingSettle = true;
                peekSettleStartMs = now;
                settleStartMs = now;
                peekQuietCount = 0;
                settleQuietCount = 0;
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) clear.run();
        else ui.post(clear);
    }

    /** Called by host activities on touch events; clears stale translation when touching outside translator UI. */
    public void onActivityTouch(MotionEvent ev) {
        if (ev == null || ev.getActionMasked() != MotionEvent.ACTION_DOWN) return;
        if (!visible || released || !canvasView.hasBoxes()) return;
        if (isPointInsideView(toolbar, ev.getRawX(), ev.getRawY())) return;
        if (regionView.getVisibility() == View.VISIBLE) return;
        clearDisplayedText();
    }

    /** Called by host activities on key/gamepad presses; clears stale translation immediately. */
    public void onActivityKeyEvent(KeyEvent ev) {
        if (ev == null || ev.getAction() != KeyEvent.ACTION_DOWN || ev.getRepeatCount() > 0) return;
        if (!visible || released || !canvasView.hasBoxes()) return;
        int code = ev.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_MUTE) return;
        clearDisplayedText();
    }

    private static boolean isPointInsideView(View view, float rawX, float rawY) {
        if (view == null || view.getVisibility() != View.VISIBLE) return false;
        int[] loc = new int[2];
        view.getLocationOnScreen(loc);
        return rawX >= loc[0] && rawX <= loc[0] + view.getWidth()
            && rawY >= loc[1] && rawY <= loc[1] + view.getHeight();
    }

    /** Triggered from a mapped virtual or gamepad Translate button:
     *  runs a one-shot translation (showing the overlay if hidden), or pauses Live if Live is active. */
    public void triggerTranslateAction() {
        if (released) return;
        if (!visible) {
            config = TranslatorConfig.load();
            gamePrompt = TranslatorConfig.loadGamePrompt(!gameKey.isEmpty() ? gameKey : "default");
            if (translator != null) translator.setGamePrompt(gamePrompt);
            visible = true;
            liveMode = false;
            overlayRoot.setVisibility(View.VISIBLE);
            overlayRoot.bringToFront();
            setMenuExpanded(false);
            updateButtons();
            ui.removeCallbacks(liveTick);
            overlayRoot.post(() -> {
                if (!visible || released) return;
                if (!toolbarPositioned) {
                    int pw = overlayRoot.getWidth();
                    int ph = overlayRoot.getHeight();
                    int tw = toolbar.getWidth();
                    int th = toolbar.getHeight();
                    if (pw > 0 && ph > 0 && tw > 0 && th > 0) {
                        boolean right = (menuCorner == 0 || menuCorner == 2);
                        boolean bottom = (menuCorner == 2 || menuCorner == 3);
                        float x = right
                            ? Math.max(dp(8), pw - dp(16) - (dp(44) + tw) / 2f)
                            : Math.max(dp(8), dp(16) + (dp(44) - tw) / 2f);
                        float y = bottom
                            ? Math.max(dp(8), ph - dp(16 + 44 + 8) - th)
                            : dp(16 + 44 + 8);
                        toolbar.setX(x);
                        toolbar.setY(y);
                        toolbarPositioned = true;
                    }
                }
                runPass(false);
            });
            return;
        }
        if (liveMode) {
            liveMode = false;
            ui.removeCallbacks(liveTick);
            updateButtons();
            return;
        }
        runPass(false);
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

    private void setMenuExpanded(boolean expanded) {
        menuExpanded = expanded;
        if (expanded) {
            savedCollapsedX = toolbar.getX();
            savedCollapsedY = toolbar.getY();
            final float anchorRight = savedCollapsedX + toolbar.getWidth();
            int pw = overlayRoot.getWidth();
            final boolean expandLeft = pw > 0 && (savedCollapsedX + toolbar.getWidth() * 0.5f) > pw * 0.5f;

            // Place btnHandle on the anchored side so 文A stays directly under the user's finger
            toolbar.removeAllViews();
            if (expandLeft) {
                menuGroup.setPadding(dp(2), 0, dp(4), 0);
                toolbar.addView(menuGroup);
                toolbar.addView(btnHandle);
            }
            else {
                menuGroup.setPadding(dp(4), 0, dp(2), 0);
                toolbar.addView(btnHandle);
                toolbar.addView(menuGroup);
            }
            menuGroup.setVisibility(View.VISIBLE);
            updateButtons();
            toolbar.post(() -> {
                if (expandLeft && toolbar.getWidth() > 0) {
                    toolbar.setX(anchorRight - toolbar.getWidth());
                }
                clampToolbarToScreen();
            });
        }
        else {
            menuGroup.setVisibility(View.GONE);
            updateButtons();
            if (savedCollapsedX >= 0f || savedCollapsedY >= 0f) {
                final float restoreX = savedCollapsedX;
                final float restoreY = savedCollapsedY;
                savedCollapsedX = -1f;
                savedCollapsedY = -1f;
                toolbar.post(() -> {
                    if (restoreX >= 0f) toolbar.setX(restoreX);
                    if (restoreY >= 0f) toolbar.setY(restoreY);
                    clampToolbarToScreen();
                });
            }
        }
    }

    private void clampToolbarToScreen() {
        int pw = overlayRoot.getWidth();
        int ph = overlayRoot.getHeight();
        int tw = toolbar.getWidth();
        int th = toolbar.getHeight();
        if (pw <= 0 || ph <= 0 || tw <= 0 || th <= 0) return;
        int m = dp(6);
        float nx = Math.max(m, Math.min(Math.max(m, pw - tw - m), toolbar.getX()));
        float ny = Math.max(m, Math.min(Math.max(m, ph - th - m), toolbar.getY()));
        toolbar.setX(nx);
        toolbar.setY(ny);
    }

    private void updateButtons() {
        GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(menuExpanded ? 0xDD181B20 : 0xAA181B20);
        barBg.setCornerRadius(dp(21));
        barBg.setStroke(dp(1), liveMode ? 0xCC00C8E0 : 0x55FFFFFF);
        toolbar.setBackground(barBg);

        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setShape(GradientDrawable.OVAL);
        handleBg.setColor(liveMode ? 0xCC1E88E5 : (menuExpanded ? 0x44FFFFFF : 0x22FFFFFF));
        btnHandle.setBackground(handleBg);

        stylePill(btnTranslate, false);
        stylePill(btnLive, liveMode);
        stylePill(btnRegion, cropRegion != null);
        stylePill(btnPrompt, gamePrompt != null && !gamePrompt.isEmpty());
        stylePill(btnRecords, recordingEnabled);
        stylePill(btnClearCtx, false);
        stylePill(btnClose, false);
    }

    private TextView makePillButton(String label) {
        TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(Color.WHITE);
        tv.setGravity(Gravity.CENTER);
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
        if (!busy.compareAndSet(false, true)) {
            long now = System.currentTimeMillis();
            if (!checkFrameDiff || now - lastBusyTraceMs > 3000) {
                lastBusyTraceMs = now;
                trace("pass skipped: still busy since " + (now - busySinceMs) + " ms (manual=" + !checkFrameDiff + ")");
            }
            return;
        }
        busySinceMs = System.currentTimeMillis();

        final int viewW = captureTarget.getWidth();
        final int viewH = captureTarget.getHeight();
        if (viewW <= 0 || viewH <= 0) {
            busy.set(false);
            return;
        }

        // Capture at full resolution up to 2560px wide: at half size, dakuten/handakuten blur away
        // (ズ -> ス, プ -> ブ). The OCR models take fixed-size inputs, so this costs no OCR time.
        final float capScale = viewW > OCR_MAX_CAPTURE_W ? ((float) OCR_MAX_CAPTURE_W / viewW) : 1f;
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
                    if (result != PixelCopy.SUCCESS) trace("surface copy failed: " + result);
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
                // Idle: 1.8f through 83%-opaque box (2.5f if hidden).
                // Once settling (typewriter in progress): use 0.7f through box / 1.8f if hidden so
                // every new character chunk resets the quiet counter until text finishes drawing.
                float thresh = peekPendingSettle
                    ? (canvasView.hasBoxes() ? 0.7f : 1.8f)
                    : (canvasView.hasBoxes() ? 1.8f : 2.5f);
                long[] changedOut = new long[1];
                float diff = maxBlockMeanAbsDiffMasked(lastPeekLuma, cur, noisyPeekMask, thresh, changedOut);
                long now = System.currentTimeMillis();
                if (diff >= 0.5f || peekPendingSettle) {
                    trace(String.format(java.util.Locale.ENGLISH, "peek diff=%.2f thresh=%.1f boxes=%b settle=%b quiet=%d noisy=%x changed=%x",
                        diff, thresh, canvasView.hasBoxes(), peekPendingSettle, peekQuietCount, noisyPeekMask, changedOut[0]));
                }
                boolean moving = diff >= thresh;
                if (!canvasView.hasBoxes() || (!moving && !peekPendingSettle)) {
                    continuePeek(window, winW, winH, cur, diff, moving, changedOut[0], LetterPoints.UNKNOWN);
                    return;
                }
                // Look at the letters through our boxes: a moving picture behind them is no new text.
                float scale = winW > OCR_MAX_CAPTURE_W ? ((float) OCR_MAX_CAPTURE_W / winW) : 1f;
                final Bitmap full = Bitmap.createBitmap(Math.max(1, Math.round(winW * scale)),
                    Math.max(1, Math.round(winH * scale)), Bitmap.Config.ARGB_8888);
                try {
                    PixelCopy.request(window, full, copied -> {
                        int state = copied == PixelCopy.SUCCESS && canvasView.hasBoxes()
                            ? shownTextState(full, true) : LetterPoints.UNKNOWN;
                        full.recycle();
                        continuePeek(window, winW, winH, cur, diff, moving, changedOut[0], state);
                    }, ui);
                }
                catch (Throwable t) {
                    full.recycle();
                    continuePeek(window, winW, winH, cur, diff, moving, changedOut[0], LetterPoints.UNKNOWN);
                }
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
        readWhileMoving = false;
        captureWindowClean(window, winW, winH, checkFrameDiff, false);
    }

    /** The rest of a peek, once it is known what became of the text under the boxes. */
    private void continuePeek(Window window, int winW, int winH, byte[] cur, float diff, boolean moving,
                              long changedMask, int textState) {
        if (lastPeekLuma == null) { // a tap cleared the page meanwhile
            busy.set(false);
            return;
        }
        final boolean held = textState == LetterPoints.HELD;
        final long now = System.currentTimeMillis();
        if (textState != LetterPoints.UNKNOWN) trace("letters through the boxes: " + textState);
        if (moving) {
            pendingPeekChangeMask |= changedMask;
            // Cap settle wait so continuously pulsing menu cursors / animations still translate!
            if (peekPendingSettle && (now - peekSettleStartMs) >= MAX_SETTLE_WAIT_MS && !(held && !recheckDue())) {
                peekPendingSettle = false;
                peekQuietCount = 0;
                peekSettleStartMs = 0L;
                lastPeekLuma = null;
                readWhileMoving = true;
                captureWindowClean(window, winW, winH, false, true);
                return;
            }
            // Hide stale boxes early only when the text under them is changing; cursor/arrow and
            // background animations leave them up until OCR confirms the text changed.
            long[] strongOut = new long[1];
            maxBlockMeanAbsDiffMasked(lastPeekLuma, cur, noisyPeekMask, PEEK_TEXT_CHANGE_THRESHOLD, strongOut);
            if (canvasView.hasBoxes() && (textState == LetterPoints.GONE
                || (textState == LetterPoints.UNKNOWN && textAreaChanged(strongOut[0], diff)))) {
                canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
                lastPeekLuma = null; // Re-baseline next tick without our boxes in the way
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
                ui.postDelayed(liveTick, settlePollMs());
            }
            return;
        }
        if (!peekPendingSettle) {
            busy.set(false);
            return; // Completely static -> canvasView was NEVER hidden!
        }
        // Wait for SETTLE_QUIET_TICKS consecutive quiet ticks so typewriter text finishes drawing
        peekQuietCount++;
        if ((peekQuietCount < SETTLE_QUIET_TICKS && (now - peekSettleStartMs) < MAX_SETTLE_WAIT_MS)
            || (held && !recheckDue())) {
            busy.set(false);
            if (liveMode) {
                ui.removeCallbacks(liveTick);
                ui.postDelayed(liveTick, settlePollMs());
            }
            return;
        }
        peekPendingSettle = false;
        peekQuietCount = 0;
        peekSettleStartMs = 0L;
        lastPeekLuma = null;
        readWhileMoving = false;
        captureWindowClean(window, winW, winH, false, true);
    }

    /**
     * keepBoxes: a Live re-read after the screen settled. The boxes are only hidden for the copy, so an
     * unchanged page does not lose its translation until the next one is ready.
     */
    private void captureWindowClean(Window window, int winW, int winH, boolean checkFrameDiff, boolean keepBoxes) {
        if (!checkFrameDiff && !keepBoxes && canvasView.hasBoxes()) {
            canvasView.setBoxes(Collections.emptyList(), 1f, 1f);
        }
        final float capScale = winW > OCR_MAX_CAPTURE_W ? ((float) OCR_MAX_CAPTURE_W / winW) : 1f;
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

    /**
     * True when the copy holds nothing at all. A sparse grid is not enough: a black screen with one
     * short line of text (prologues, chapter titles) slips between grid points, is taken for a failed
     * copy, and the window fallback then captures no game picture. Every 4th row is read whole.
     */
    private static boolean isBlankBitmap(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        if (w <= 0 || h <= 0) return true;
        int[] row = new int[w];
        for (int y = 1; y < h; y += 4) {
            bmp.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) {
                int p = row[x];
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
            boolean readAgain = false;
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
                    if (lastLuma == null && pendingSettle) {
                        lastLuma = curLuma;
                        settleQuietCount = 0;
                        if (settleStartMs == 0L) settleStartMs = System.currentTimeMillis();
                        return;
                    }
                    if (lastLuma != null) {
                        long now = System.currentTimeMillis();
                        float diffThresh = pendingSettle ? BLOCK_SETTLE_THRESHOLD : BLOCK_DIFF_THRESHOLD;
                        long[] changedOut = new long[1];
                        float maxBlockDiff = maxBlockMeanAbsDiffMasked(lastLuma, curLuma, noisySurfaceMask, diffThresh, changedOut);
                        if (maxBlockDiff >= 0.5f || pendingSettle) {
                            trace(String.format(java.util.Locale.ENGLISH, "frame diff=%.2f thresh=%.1f settle=%b quiet=%d noisy=%x changed=%x",
                                maxBlockDiff, diffThresh, pendingSettle, settleQuietCount, noisySurfaceMask, changedOut[0]));
                        }
                        if (maxBlockDiff < diffThresh) {
                            if (!pendingSettle) return; // unchanged screen, skip OCR
                            settleQuietCount++;
                            if (settleQuietCount < SETTLE_QUIET_TICKS && (now - settleStartMs) < MAX_SETTLE_WAIT_MS) return;
                            if (!recheckDue() && canvasView.hasBoxes()
                                && shownTextState(fullFrame, false) == LetterPoints.HELD) return;
                            readWhileMoving = false;
                            pendingSettle = false;
                            settleQuietCount = 0;
                            settleStartMs = 0L;
                        }
                        else {
                            int textState = canvasView.hasBoxes() ? shownTextState(fullFrame, false) : LetterPoints.UNKNOWN;
                            if (textState != LetterPoints.UNKNOWN) trace("letters under the boxes: " + textState);
                            if (canvasView.hasBoxes()) {
                                long[] strongOut = new long[1];
                                maxBlockMeanAbsDiffMasked(lastLuma, curLuma, noisySurfaceMask, SURFACE_TEXT_CHANGE_THRESHOLD, strongOut);
                                if (textState == LetterPoints.GONE
                                    || (textState == LetterPoints.UNKNOWN && textAreaChanged(strongOut[0], maxBlockDiff))) {
                                    trace("text under the boxes changed; boxes taken down");
                                    ui.post(() -> canvasView.setBoxes(Collections.emptyList(), 1f, 1f));
                                }
                            }
                            lastLuma = curLuma;
                            pendingSurfaceChangeMask |= changedOut[0];
                            if (pendingSettle && (now - settleStartMs) >= MAX_SETTLE_WAIT_MS) {
                                // Cap settle wait so pulsing cursors / animated menus still translate; a text
                                // that is still there is read again ever more rarely.
                                if (textState == LetterPoints.HELD && !recheckDue()) {
                                    settleQuietCount = 0;
                                    return;
                                }
                                readWhileMoving = true;
                                pendingSettle = false;
                                settleQuietCount = 0;
                                settleStartMs = 0L;
                            }
                            else {
                                if (!pendingSettle) settleStartMs = now;
                                pendingSettle = true;
                                settleQuietCount = 0;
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
                {
                    StringBuilder sb = new StringBuilder("ocr checkDiff=" + checkFrameDiff + " blocks=" + blocks.size());
                    for (MeikiOcrEngine.TextBlock tb : blocks) sb.append(" | ").append(clip(tb.text));
                    trace(sb.toString());
                }
                // Shown boxes whose letters are still there, whatever OCR makes of them over this picture.
                final List<TranslatedBox> held = new ArrayList<>();
                if (liveMode && canvasView.hasBoxes()) {
                    for (TranslatedBox tb : lastRenderedBoxes) {
                        if (letterState(tb, fullFrame, false) == LetterPoints.HELD) held.add(tb);
                    }
                }
                if (blocks.isEmpty() && !held.isEmpty() && held.size() == lastRenderedBoxes.size()) {
                    trace("no text read, but the letters are still there; boxes kept");
                    textUnchanged();
                    return;
                }
                if (blocks.isEmpty() && liveMode && canvasView.hasBoxes() && missedBoxStreak == 0) {
                    missedBoxStreak = 1;
                    trace("no text read; boxes kept for one more pass");
                    return;
                }
                if (blocks.isEmpty()) {
                    missedBoxStreak = 0;
                    emptyLiveStreak = 0;
                    noisyPeekMask = 0L;
                    pendingPeekChangeMask = 0L;
                    noisySurfaceMask = 0L;
                    pendingSurfaceChangeMask = 0L;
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
                            spec.displayName + " not downloaded — open Settings → Translator",
                            Toast.LENGTH_LONG).show());
                        return;
                    }
                }
                if (translator == null) {
                    LineLogger.initDeviceName(activity);
                    translator = new TextTranslator(cfg, activity.getCacheDir());
                    translator.setGamePrompt(gamePrompt);
                }
                if (!held.isEmpty() && readWhileMoving && dropUnconfirmed(blocks, held, offsetX, offsetY)) {
                    trace("new text over a moving picture; waiting for a second read");
                    readAgain = !confirmRead;
                    if (blocks.isEmpty()) {
                        confirmRead = readAgain;
                        if (!readAgain) textUnchanged();
                        return;
                    }
                }
                confirmRead = readAgain;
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
                        if (existing != null && existing.letters != null) {
                            existing.letters = existing.letters.refined(framePixels(fullFrame));
                        }
                        if (existing == null) existing = findHeldBox(held, rects[i], b.text);
                        if (existing != null) {
                            reused[i] = existing;
                            reusedCount++;
                        }
                    }
                }

                // If every box matched an already-rendered box in Live mode, keep overlay completely static
                // and mask ONLY the specific 8x6 block(s) that triggered this no-op check (e.g. bouncing
                // continue arrow, pulsing menu cursor, or idle background animation).
                if (liveMode) trace("reused " + reusedCount + "/" + blockCount + " shown=" + lastRenderedBoxes.size() + " hasBoxes=" + canvasView.hasBoxes());
                // Held boxes that were not read this time stay, unless something else was read in their place.
                final List<TranslatedBox> missedHeld = new ArrayList<>();
                for (TranslatedBox tb : held) {
                    boolean covered = java.util.Arrays.asList(reused).contains(tb);
                    for (Rect r : rects) covered |= Rect.intersects(r, tb.rect);
                    if (!covered) missedHeld.add(tb);
                }
                int accounted = missedHeld.size();
                for (TranslatedBox tb : lastRenderedBoxes) if (java.util.Arrays.asList(reused).contains(tb)) accounted++;
                final boolean allShown = accounted == lastRenderedBoxes.size();
                // Every line read again matches a shown box, but a shown box was not read this time: keep it
                // for one more pass. OCR misses a line now and then, and dropping it makes boxes blink.
                boolean onlyMissed = liveMode && reusedCount == blockCount && blockCount > 0
                    && !allShown && blockCount < lastRenderedBoxes.size() && canvasView.hasBoxes();
                if (onlyMissed && missedBoxStreak == 0) {
                    missedBoxStreak = 1;
                    trace("shown box not read again; kept for one more pass");
                    return;
                }
                missedBoxStreak = 0;
                if (liveMode && reusedCount == blockCount && allShown && canvasView.hasBoxes()) {
                    // Never mask the blocks under the text itself: text that fades in finishes drawing
                    // after it was read, and with its blocks masked the next page written in the same
                    // place (seen only faintly through our box) would never count as a change.
                    long textBlocks = gridMaskOf(rects, offsetX, offsetY, targetBmp.getWidth(), targetBmp.getHeight());
                    long candPeek = (noisyPeekMask | pendingPeekChangeMask) & ~textBlocks;
                    if (Long.bitCount(candPeek) <= 16) noisyPeekMask = candPeek;
                    pendingPeekChangeMask = 0L;
                    long candSurf = (noisySurfaceMask | pendingSurfaceChangeMask) & ~textBlocks;
                    if (Long.bitCount(candSurf) <= 16) noisySurfaceMask = candSurf;
                    pendingSurfaceChangeMask = 0L;
                    textUnchanged();
                    return;
                }
                unchangedReads = 0;
                nextRecheckMs = 0L;
                noisyPeekMask = 0L;
                pendingPeekChangeMask = 0L;
                noisySurfaceMask = 0L;
                pendingSurfaceChangeMask = 0L;

                // Before translating the new lines, take down only the boxes that are gone: lines that are
                // still on screen keep their translation instead of blinking off until the pass ends.
                if (canvasView.hasBoxes() || reusedCount > 0) {
                    List<TranslatedBox> keep = new ArrayList<>(missedHeld);
                    for (TranslatedBox tb : reused) if (tb != null && !keep.contains(tb)) keep.add(tb);
                    ui.post(() -> canvasView.setBoxes(keep, scaleX, scaleY, viewOffX, viewOffY));
                }

                // Speaker name headers go first and teach the translator their English name, so a line
                // above that mentions the name (another speaker's box) already gets it right.
                boolean[] header = new boolean[blockCount];
                for (int i = 0; i < blockCount; i++) {
                    for (int j = 0; j < blockCount; j++) {
                        if (j != i && isSpeakerHeader(blocks.get(i), blocks.get(j))) {
                            header[i] = true;
                            break;
                        }
                    }
                }
                TranslatedBox[] done = new TranslatedBox[blockCount];
                for (int pass = 0; pass < 2; pass++) {
                    for (int i = 0; i < blockCount; i++) {
                        if (header[i] != (pass == 0)) continue;
                        MeikiOcrEngine.TextBlock b = blocks.get(i);
                        if (reused[i] != null) {
                            done[i] = reused[i];
                            if (header[i]) translator.learnSpeakerName(b.text, reused[i].text);
                            continue;
                        }
                        String tr;
                        long trStart = System.currentTimeMillis();
                        trace("translating: " + clip(b.text));
                        try {
                            tr = translator.translate(b.text);
                        }
                        catch (Exception e) {
                            Log.w(TAG, "Translate failed: " + e.getMessage());
                            trace("translate failed: " + clip(b.text) + ": " + e);
                            tr = b.text;
                        }
                        trace("translated in " + (System.currentTimeMillis() - trStart) + " ms: " + clip(b.text) + " -> " + clip(tr));
                        if (!tr.equals(b.text)) {
                            recordTranslation(b.text, tr);
                            if (header[i]) translator.learnSpeakerName(b.text, tr);
                        }
                        int[] colors = pickBoxColors(fullFrame, rects[i]);
                        done[i] = new TranslatedBox(rects[i], b.text, tr, colors[0], colors[1], b.lineCount,
                            findLetters(fullFrame, rects[i], colors[1]));
                    }
                }
                // One box may have been read in two pieces.
                List<TranslatedBox> out = new ArrayList<>(missedHeld);
                for (TranslatedBox tb : done) if (!out.contains(tb)) out.add(tb);
                Rect[] shownRects = new Rect[out.size()];
                for (int i = 0; i < shownRects.length; i++) shownRects[i] = out.get(i).rect;

                lastRenderedBoxes = out;
                shownTextMask = gridMaskOf(shownRects, offsetX, offsetY, targetBmp.getWidth(), targetBmp.getHeight());
                ui.post(() -> canvasView.setBoxes(out, scaleX, scaleY, viewOffX, viewOffY));
            }
            catch (Throwable t) {
                Log.e(TAG, "OCR/translate pass failed", t);
                trace("pass failed: " + t);
                if (!checkFrameDiff) {
                    ui.post(() -> Toast.makeText(activity, "Translate error: " + t.getMessage(), Toast.LENGTH_SHORT).show());
                }
            }
            finally {
                if (targetBmp != fullFrame && !targetBmp.isRecycled()) targetBmp.recycle();
                if (!fullFrame.isRecycled()) fullFrame.recycle();
                if (readAgain) {
                    // Not left to the next change: the picture may stop moving now.
                    long now = System.currentTimeMillis();
                    nextRecheckMs = now + 800L;
                    pendingSettle = peekPendingSettle = true;
                    settleStartMs = peekSettleStartMs = now - MAX_SETTLE_WAIT_MS;
                }
                busy.set(false);
            }
        });
    }

    /** A short name line sitting right above a line that opens with a quote bracket. */
    private static boolean isSpeakerHeader(MeikiOcrEngine.TextBlock name, MeikiOcrEngine.TextBlock line) {
        if (name.vertical || line.vertical) return false;
        String n = name.text.trim();
        String l = line.text.trim();
        if (n.isEmpty() || n.length() > 10 || l.isEmpty()) return false;
        char first = l.charAt(0);
        if (first != '\u300c' && first != '\u300e' && first != '\uff08') return false;
        int h = Math.max(1, name.bounds.height());
        int gap = line.bounds.top - name.bounds.bottom;
        return gap > -h / 2 && gap < h * 2 && Math.abs(line.bounds.left - name.bounds.left) < h * 3;
    }

    private List<MeikiOcrEngine.TextBlock> filterBlocksForLanguage(
            List<MeikiOcrEngine.TextBlock> blocks, String sourceLang,
            int bmpOffX, int bmpOffY, float scaleX, float scaleY, int viewOffX, int viewOffY) {
        if (blocks == null || blocks.isEmpty()) return Collections.emptyList();
        boolean requireCjk = "ja".equalsIgnoreCase(sourceLang)
            || "zh".equalsIgnoreCase(sourceLang)
            || "ko".equalsIgnoreCase(sourceLang);
        int ovW = overlayRoot.getWidth();
        int ovH = overlayRoot.getHeight();
        int exSize = dp(72);
        boolean menuRight = (menuCorner == 0 || menuCorner == 2);
        boolean menuBottom = (menuCorner == 2 || menuCorner == 3);
        // Also exclude our own floating translator handle/toolbar so "文A" / pills are never OCR'd
        boolean hasToolbarBounds = toolbar.getVisibility() == View.VISIBLE && toolbar.getWidth() > 0;
        float tbL = toolbar.getX() - dp(4);
        float tbT = toolbar.getY() - dp(4);
        float tbR = toolbar.getX() + toolbar.getWidth() + dp(4);
        float tbB = toolbar.getY() + toolbar.getHeight() + dp(4);
        List<MeikiOcrEngine.TextBlock> out = new ArrayList<>(blocks.size());
        for (MeikiOcrEngine.TextBlock b : blocks) {
            if (b.text == null) continue;
            String s = b.text.trim();
            if (s.isEmpty()) continue;
            if (requireCjk && !isLikelyCjkText(s)) continue;
            // Skip OCR artifacts over our own 3-dots menu button (in whichever corner it's parked) or floating translator button
            float scrCx = ((b.bounds.left + b.bounds.right) * 0.5f + bmpOffX) * scaleX + viewOffX;
            float scrCy = ((b.bounds.top + b.bounds.bottom) * 0.5f + bmpOffY) * scaleY + viewOffY;
            boolean inMenuX = menuRight ? (ovW > 0 && scrCx >= ovW - exSize) : (scrCx <= exSize);
            boolean inMenuY = menuBottom ? (ovH > 0 && scrCy >= ovH - exSize) : (scrCy <= exSize);
            if (inMenuX && inMenuY) continue;
            if (hasToolbarBounds && scrCx >= tbL && scrCx <= tbR && scrCy >= tbT && scrCy <= tbB) continue;
            out.add(b);
        }
        return out;
    }

    private static boolean isLikelyCjkText(String s) {
        int cjkCount = 0;
        int latinCount = 0;
        int nonSpace = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) continue;
            nonSpace++;
            // Hiragana, Katakana, CJK Unified Ideographs, Hangul Syllables
            if ((c >= 0x3040 && c <= 0x30FF)
                || (c >= 0x4E00 && c <= 0x9FFF)
                || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0xAC00 && c <= 0xD7AF)) {
                cjkCount++;
            } else if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
                latinCount++;
            }
        }
        if (cjkCount == 0) return false;
        // Drop short UI-button misreads where English text like "auto" gets partially mis-OCR'd as 1-2 CJK chars (e.g. "a石の" -> "a Ishino")
        if (nonSpace <= 5 && latinCount >= 1 && cjkCount <= 2) return false;
        return true;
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

    /** Box and text color for a translation: the original text's color, on a box it can be read on. */
    private static int[] pickBoxColors(Bitmap bmp, Rect r) {
        int box = sampleBoxBgColor(bmp, r);
        int left = Math.max(0, r.left - 4), top = Math.max(0, r.top - 4);
        // The start of a long text shows its color as well as all of it.
        int w = Math.min(640, Math.min(bmp.getWidth(), r.right + 4) - left);
        int h = Math.min(200, Math.min(bmp.getHeight(), r.bottom + 4) - top);
        if (w <= 0 || h <= 0) return TextColorPicker.pick(new int[0], 0, 0, box);
        int[] pixels = new int[w * h];
        bmp.getPixels(pixels, 0, w, left, top, w, h);
        return TextColorPicker.pick(pixels, w, h, box);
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

    /** A shown box whose letters are still there, for a block read inside it with
     *  mostly the same characters and no more of them. */
    private static TranslatedBox findHeldBox(List<TranslatedBox> held, Rect r, String ocrText) {
        String text = normalizeForMatch(ocrText);
        for (TranslatedBox tb : held) {
            if (tb.rect.contains(r.centerX(), r.centerY())
                && r.width() <= tb.rect.width() * 1.15f && r.height() <= tb.rect.height() * 1.3f
                && text.length() <= normalizeForMatch(tb.sourceText).length() + 2) {
                String shown = normalizeForMatch(tb.sourceText);
                int known = 0;
                for (int i = 0; i < text.length(); i++) if (shown.indexOf(text.charAt(i)) >= 0) known++;
                if (known >= text.length() * 0.6f) return tb;
            }
        }
        return null;
    }

    /** A Live read found the shown text unchanged: wait longer before the next one. */
    private void textUnchanged() {
        unchangedReads = Math.min(unchangedReads + 1, 4);
        nextRecheckMs = System.currentTimeMillis() + Math.min(MAX_RECHECK_MS, 1500L << unchangedReads);
    }

    /**
     * Over a moving picture OCR now and then reads text that is not there. Takes out the blocks that match
     * no shown box and were not in the previous read either; true when there were any.
     */
    private boolean dropUnconfirmed(List<MeikiOcrEngine.TextBlock> blocks, List<TranslatedBox> held, int offsetX, int offsetY) {
        List<String> seen = new ArrayList<>();
        boolean dropped = false;
        for (int i = blocks.size() - 1; i >= 0; i--) {
            MeikiOcrEngine.TextBlock b = blocks.get(i);
            Rect r = new Rect(b.bounds);
            r.offset(offsetX, offsetY);
            if (findMatchingBox(lastRenderedBoxes, r, b.text) != null || findHeldBox(held, r, b.text) != null) continue;
            // Text growing out of a shown line, or written where a shown text is gone, is real.
            boolean overShown = false;
            for (TranslatedBox tb : lastRenderedBoxes) overShown |= Rect.intersects(r, tb.rect);
            if (overShown) continue;
            String text = normalizeForMatch(b.text);
            seen.add(text);
            boolean confirmed = false;
            for (String old : unconfirmedTexts) confirmed |= textSimilarity(old, text) >= 0.7f;
            if (confirmed) continue;
            blocks.remove(i);
            dropped = true;
        }
        unconfirmedTexts = seen;
        return dropped;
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
        return maxBlockMeanAbsDiffMasked(a, b, 0L, 0f, null);
    }

    /**
     * Same 8x6 local-block luma diff, but skips known animated noise blocks (ignoreMask) unless
     * they experience a major change (>= 18.0f), and records which blocks exceeded thresh.
     */
    /** the 8x6 change-detection blocks that the given rects (in capture pixels) touch */
    private static long gridMaskOf(Rect[] rects, int offX, int offY, int w, int h) {
        if (w <= 0 || h <= 0) return 0L;
        final int cols = 8;
        final int rows = 6;
        long mask = 0L;
        for (Rect r : rects) {
            if (r == null) continue;
            int c0 = Math.max(0, Math.min(cols - 1, (r.left - offX) * cols / w));
            int c1 = Math.max(0, Math.min(cols - 1, (r.right - 1 - offX) * cols / w));
            int r0 = Math.max(0, Math.min(rows - 1, (r.top - offY) * rows / h));
            int r1 = Math.max(0, Math.min(rows - 1, (r.bottom - 1 - offY) * rows / h));
            for (int by = r0; by <= r1; by++) {
                for (int bx = c0; bx <= c1; bx++) mask |= 1L << (by * cols + bx);
            }
        }
        return mask;
    }

    private static float maxBlockMeanAbsDiffMasked(byte[] a, byte[] b, long ignoreMask, float thresh, long[] outChangedMask) {
        if (a.length != b.length || a.length != DIFF_W * DIFF_H) return 255f;
        final int cols = 8;
        final int rows = 6;
        final int bw = DIFF_W / cols; // 12
        final int bh = DIFF_H / rows; // 9
        final float blockPixels = bw * bh;
        float maxDiff = 0f;
        long changed = 0L;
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
                long bit = 1L << (by * cols + bx);
                if ((ignoreMask & bit) != 0L && d < 18.0f) continue;
                if (d > maxDiff) maxDiff = d;
                if (d >= thresh) changed |= bit;
            }
        }
        if (outChangedMask != null && outChangedMask.length > 0) outChangedMask[0] = changed;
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
                if (tb.lineCount > 1 && drawInRows(canvas, tb, srcRects[i], rf, innerW, inset, textPaint.getTextSize())) continue;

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

        /**
         * Draws the translation on the rows of the original text. False when that would make it much
         * smaller than wrapping it freely (wrappedSize), or when it cannot be split.
         */
        private boolean drawInRows(Canvas canvas, TranslatedBox tb, RectF src, RectF box, int width, float inset, float wrappedSize) {
            final float unit = 100f;
            textPaint.setTextSize(unit);
            String[] lines = LineSplitter.split(tb.text, tb.lineCount, textPaint::measureText);
            if (lines == null) {
                textPaint.setTextSize(wrappedSize);
                return false;
            }
            float widest = 1f;
            for (String line : lines) widest = Math.max(widest, textPaint.measureText(line));
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float row = src.height() / tb.lineCount;
            float rowSize = Math.min(unit * row / (fm.descent - fm.ascent), 34f * getResources().getDisplayMetrics().scaledDensity);
            float size = Math.min(rowSize, unit * width * 0.99f / widest);
            if (size < rowSize * 0.9f && size < wrappedSize * 0.8f) {
                textPaint.setTextSize(wrappedSize);
                return false;
            }
            bgPaint.setColor(tb.bgColor);
            canvas.drawRoundRect(box, dp(3), dp(3), bgPaint);
            textPaint.setTextSize(size);
            textPaint.getFontMetrics(fm);
            for (int l = 0; l < lines.length; l++) {
                float middle = src.top + row * (l + 0.5f);
                canvas.drawText(lines[l], box.left + inset, middle - (fm.ascent + fm.descent) / 2f, textPaint);
            }
            return true;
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

    private interface RegionCallback {
        void onConfirm(Rect rect);
        void onCancel();
    }

    /**
     * PlayTranslate-style interactive region selector: dimmed outside mask, dashed cyan border,
     * 8 corner/edge drag handles, drag-inside to move, top hint pill, and floating Cancel/Clear/Confirm bar.
     */
    private final class RegionSelectView extends View {
        private static final int MODE_NONE = 0;
        private static final int MODE_MOVE = 1;
        private static final int MODE_L = 2;
        private static final int MODE_R = 3;
        private static final int MODE_T = 4;
        private static final int MODE_B = 5;
        private static final int MODE_TL = 6;
        private static final int MODE_TR = 7;
        private static final int MODE_BL = 8;
        private static final int MODE_BR = 9;

        private final RegionCallback callback;
        private final Paint dimPaint = new Paint();
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint handleFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint handleStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pillBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pillStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hintTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint btnBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint confirmBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private final RectF box = new RectF();
        private final RectF barRect = new RectF();
        private final RectF btnCancelRect = new RectF();
        private final RectF btnClearRect = new RectF();
        private final RectF btnConfirmRect = new RectF();
        private Rect pendingInitial = null;
        private boolean initialized = false;
        private int dragMode = MODE_NONE;
        private float lastTouchX, lastTouchY;

        RegionSelectView(Context context, RegionCallback callback) {
            super(context);
            this.callback = callback;
            dimPaint.setColor(0xA6000000);

            borderPaint.setColor(0xFF00D4E8);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(dp(2.5f));
            borderPaint.setPathEffect(new DashPathEffect(new float[]{dp(10), dp(6)}, 0f));

            handleFillPaint.setColor(Color.WHITE);
            handleFillPaint.setStyle(Paint.Style.FILL);
            handleStrokePaint.setColor(0xFF00D4E8);
            handleStrokePaint.setStyle(Paint.Style.STROKE);
            handleStrokePaint.setStrokeWidth(dp(2.2f));

            pillBgPaint.setColor(0xDD1A1E24);
            pillBgPaint.setStyle(Paint.Style.FILL);
            pillStrokePaint.setColor(0x38FFFFFF);
            pillStrokePaint.setStyle(Paint.Style.STROKE);
            pillStrokePaint.setStrokeWidth(dp(1));

            hintTextPaint.setColor(0xFFEAECEF);
            hintTextPaint.setTextSize(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 13, getResources().getDisplayMetrics()));
            hintTextPaint.setTextAlign(Paint.Align.CENTER);

            btnBgPaint.setColor(0xFF262B33);
            btnBgPaint.setStyle(Paint.Style.FILL);
            confirmBgPaint.setColor(0xFF00C8E0);
            confirmBgPaint.setStyle(Paint.Style.FILL);

            iconPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStrokeWidth(dp(2.2f));
            iconPaint.setStrokeCap(Paint.Cap.ROUND);
            iconPaint.setStrokeJoin(Paint.Join.ROUND);
        }

        void open(Rect existing) {
            pendingInitial = existing != null ? new Rect(existing) : null;
            initialized = false;
            dragMode = MODE_NONE;
            setVisibility(View.VISIBLE);
            bringToFront();
            if (getWidth() > 0 && getHeight() > 0) {
                initBox(getWidth(), getHeight());
            }
            invalidate();
        }

        private void initBox(int w, int h) {
            if (pendingInitial != null && pendingInitial.width() >= dp(40) && pendingInitial.height() >= dp(40)) {
                box.set(
                    Math.max(0, Math.min(w - dp(40), pendingInitial.left)),
                    Math.max(0, Math.min(h - dp(40), pendingInitial.top)),
                    Math.max(dp(40), Math.min(w, pendingInitial.right)),
                    Math.max(dp(40), Math.min(h, pendingInitial.bottom))
                );
            }
            else {
                // Default centered lower-half dialogue region
                box.set(w * 0.22f, h * 0.44f, w * 0.78f, h * 0.94f);
            }
            initialized = true;
            updateActionBarRects(w, h);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (getVisibility() == View.VISIBLE && !initialized && w > 0 && h > 0) {
                initBox(w, h);
            }
        }

        private void updateActionBarRects(int w, int h) {
            float btnW = dp(44);
            float confirmW = dp(48);
            float btnH = dp(40);
            float gap = dp(10);
            float padX = dp(10);
            float padY = dp(8);
            float barW = padX * 2 + btnW + gap + btnW + gap + confirmW;
            float barH = padY * 2 + btnH;

            float cx = box.centerX();
            float barLeft = Math.max(dp(12), Math.min(w - dp(12) - barW, cx - barW / 2f));
            float hintBottom = dp(58);
            float barTop = box.top - dp(14) - barH;
            if (barTop < hintBottom) {
                barTop = box.bottom + dp(14);
                if (barTop + barH > h - dp(12)) {
                    barTop = Math.max(hintBottom, box.top + dp(14));
                }
            }
            barRect.set(barLeft, barTop, barLeft + barW, barTop + barH);

            float bx = barLeft + padX;
            float by = barTop + padY;
            btnCancelRect.set(bx, by, bx + btnW, by + btnH);
            bx += btnW + gap;
            btnClearRect.set(bx, by, bx + btnW, by + btnH);
            bx += btnW + gap;
            btnConfirmRect.set(bx, by, bx + confirmW, by + btnH);
        }

        private int hitTest(float x, float y) {
            float r = dp(26);
            if (dist(x, y, box.left, box.top) <= r) return MODE_TL;
            if (dist(x, y, box.right, box.top) <= r) return MODE_TR;
            if (dist(x, y, box.left, box.bottom) <= r) return MODE_BL;
            if (dist(x, y, box.right, box.bottom) <= r) return MODE_BR;

            float edgeR = dp(22);
            boolean inY = y >= box.top - edgeR && y <= box.bottom + edgeR;
            boolean inX = x >= box.left - edgeR && x <= box.right + edgeR;
            if (inY && Math.abs(x - box.left) <= edgeR) return MODE_L;
            if (inY && Math.abs(x - box.right) <= edgeR) return MODE_R;
            if (inX && Math.abs(y - box.top) <= edgeR) return MODE_T;
            if (inX && Math.abs(y - box.bottom) <= edgeR) return MODE_B;

            if (box.contains(x, y)) return MODE_MOVE;
            return MODE_NONE;
        }

        private float dist(float x1, float y1, float x2, float y2) {
            return (float) Math.hypot(x1 - x2, y1 - y2);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX();
            float y = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (btnCancelRect.contains(x, y)) {
                        setVisibility(View.GONE);
                        callback.onCancel();
                        return true;
                    }
                    if (btnClearRect.contains(x, y)) {
                        setVisibility(View.GONE);
                        callback.onConfirm(null);
                        return true;
                    }
                    if (btnConfirmRect.contains(x, y)) {
                        setVisibility(View.GONE);
                        callback.onConfirm(new Rect(
                            Math.round(box.left), Math.round(box.top),
                            Math.round(box.right), Math.round(box.bottom)));
                        return true;
                    }
                    dragMode = hitTest(x, y);
                    lastTouchX = x;
                    lastTouchY = y;
                    return true;

                case MotionEvent.ACTION_MOVE:
                    if (dragMode == MODE_NONE) return true;
                    float dx = x - lastTouchX;
                    float dy = y - lastTouchY;
                    lastTouchX = x;
                    lastTouchY = y;
                    float minW = dp(64);
                    float minH = dp(48);
                    float maxW = getWidth();
                    float maxH = getHeight();
                    if (dragMode == MODE_MOVE) {
                        float bw = box.width();
                        float bh = box.height();
                        float nl = Math.max(0f, Math.min(maxW - bw, box.left + dx));
                        float nt = Math.max(0f, Math.min(maxH - bh, box.top + dy));
                        box.set(nl, nt, nl + bw, nt + bh);
                    }
                    else {
                        if (dragMode == MODE_L || dragMode == MODE_TL || dragMode == MODE_BL) {
                            box.left = Math.max(0f, Math.min(box.right - minW, box.left + dx));
                        }
                        if (dragMode == MODE_R || dragMode == MODE_TR || dragMode == MODE_BR) {
                            box.right = Math.min(maxW, Math.max(box.left + minW, box.right + dx));
                        }
                        if (dragMode == MODE_T || dragMode == MODE_TL || dragMode == MODE_TR) {
                            box.top = Math.max(0f, Math.min(box.bottom - minH, box.top + dy));
                        }
                        if (dragMode == MODE_B || dragMode == MODE_BL || dragMode == MODE_BR) {
                            box.bottom = Math.min(maxH, Math.max(box.top + minH, box.bottom + dy));
                        }
                    }
                    updateActionBarRects(getWidth(), getHeight());
                    invalidate();
                    return true;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragMode = MODE_NONE;
                    return true;
            }
            return true;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (!initialized) initBox(w, h);
            updateActionBarRects(w, h);

            // 1. Dim everything outside the selected region (4 outer strips)
            canvas.drawRect(0, 0, w, box.top, dimPaint);
            canvas.drawRect(0, box.bottom, w, h, dimPaint);
            canvas.drawRect(0, box.top, box.left, box.bottom, dimPaint);
            canvas.drawRect(box.right, box.top, w, box.bottom, dimPaint);

            // 2. Dashed cyan border
            canvas.drawRect(box, borderPaint);

            // 3. 8 circular handles (corners + edge midpoints)
            float hr = dp(5.5f);
            float midX = box.centerX();
            float midY = box.centerY();
            float[][] pts = {
                {box.left, box.top}, {midX, box.top}, {box.right, box.top},
                {box.left, midY},                     {box.right, midY},
                {box.left, box.bottom}, {midX, box.bottom}, {box.right, box.bottom}
            };
            for (float[] p : pts) {
                canvas.drawCircle(p[0], p[1], hr, handleFillPaint);
                canvas.drawCircle(p[0], p[1], hr, handleStrokePaint);
            }

            // 4. Top hint pill
            String hint = "Drag edges to restrict screen captures to this region";
            float textW = hintTextPaint.measureText(hint);
            float pillW = Math.min(w - dp(24), textW + dp(32));
            float pillH = dp(36);
            float pillLeft = (w - pillW) / 2f;
            float pillTop = dp(14);
            RectF hintRect = new RectF(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH);
            canvas.drawRoundRect(hintRect, pillH / 2f, pillH / 2f, pillBgPaint);
            canvas.drawRoundRect(hintRect, pillH / 2f, pillH / 2f, pillStrokePaint);
            Paint.FontMetrics fm = hintTextPaint.getFontMetrics();
            float textY = hintRect.centerY() - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(hint, hintRect.centerX(), textY, hintTextPaint);

            // 5. Floating action bar (Cancel × | Clear Trash | Confirm ✓)
            float barRadius = dp(16);
            canvas.drawRoundRect(barRect, barRadius, barRadius, pillBgPaint);
            canvas.drawRoundRect(barRect, barRadius, barRadius, pillStrokePaint);

            float btnRadius = dp(12);
            canvas.drawRoundRect(btnCancelRect, btnRadius, btnRadius, btnBgPaint);
            canvas.drawRoundRect(btnClearRect, btnRadius, btnRadius, btnBgPaint);
            canvas.drawRoundRect(btnConfirmRect, btnRadius, btnRadius, confirmBgPaint);

            // Cancel × icon
            iconPaint.setColor(Color.WHITE);
            float s = dp(7);
            float cx = btnCancelRect.centerX();
            float cy = btnCancelRect.centerY();
            canvas.drawLine(cx - s, cy - s, cx + s, cy + s, iconPaint);
            canvas.drawLine(cx + s, cy - s, cx - s, cy + s, iconPaint);

            // Clear Trash icon
            cx = btnClearRect.centerX();
            cy = btnClearRect.centerY();
            float tw = dp(6.5f);
            float th = dp(7.5f);
            // Lid
            canvas.drawLine(cx - tw - dp(1.5f), cy - th + dp(2), cx + tw + dp(1.5f), cy - th + dp(2), iconPaint);
            canvas.drawLine(cx - dp(2.5f), cy - th - dp(1), cx + dp(2.5f), cy - th - dp(1), iconPaint);
            // Bin body
            Path bin = new Path();
            bin.moveTo(cx - tw, cy - th + dp(2.5f));
            bin.lineTo(cx - tw + dp(1.2f), cy + th);
            bin.lineTo(cx + tw - dp(1.2f), cy + th);
            bin.lineTo(cx + tw, cy - th + dp(2.5f));
            canvas.drawPath(bin, iconPaint);

            // Confirm ✓ icon
            iconPaint.setColor(0xFF0D1117);
            cx = btnConfirmRect.centerX();
            cy = btnConfirmRect.centerY();
            Path check = new Path();
            check.moveTo(cx - dp(7), cy + dp(0.5f));
            check.lineTo(cx - dp(2), cy + dp(5.5f));
            check.lineTo(cx + dp(7.5f), cy - dp(5.5f));
            canvas.drawPath(check, iconPaint);
        }

        private float dp(float v) {
            return v * getResources().getDisplayMetrics().density;
        }
    }
}
