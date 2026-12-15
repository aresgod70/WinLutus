package com.winlator.widget;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.ewt45.winlator.E02_KeyInput;
import com.winlator.xserver.XKeycode;
import com.winlator.xserver.XServer;

import java.util.HashMap;
import java.util.Map;

/**
 * Lightweight on-screen Japanese keyboard for Wine containers.
 * Supports 50-on Hiragana/Katakana grids (with dakuten/handakuten/small-kana cycling)
 * and a QWERTY Romaji-to-Kana mode, injecting characters via X11 Unicode keysyms.
 */
public class JapaneseKeyboardView extends LinearLayout {
    private static final int MODE_HIRAGANA = 0;
    private static final int MODE_KATAKANA = 1;
    private static final int MODE_ROMAJI = 2;

    private static final String[][] HIRAGANA_GRID = {
        {"あ", "か", "さ", "た", "な", "は", "ま", "や", "ら", "わ", "⌫"},
        {"い", "き", "し", "ち", "に", "ひ", "み", "ゆ", "り", "を", "ー"},
        {"う", "く", "す", "つ", "ぬ", "ふ", "む", "よ", "る", "ん", "゛゜"},
        {"え", "け", "せ", "て", "ね", "へ", "め", "っ", "、", "。", "小"},
        {"お", "こ", "そ", "と", "の", "ほ", "も", "ゃ", "ゅ", "ょ", "↵"}
    };

    private static final String[][] KATAKANA_GRID = {
        {"ア", "カ", "サ", "タ", "ナ", "ハ", "マ", "ヤ", "ラ", "ワ", "⌫"},
        {"イ", "キ", "シ", "チ", "ニ", "ヒ", "ミ", "ユ", "リ", "ヲ", "ー"},
        {"ウ", "ク", "ス", "ツ", "ヌ", "フ", "ム", "ヨ", "ル", "ン", "゛゜"},
        {"エ", "ケ", "セ", "テ", "ネ", "ヘ", "メ", "ッ", "、", "。", "小"},
        {"オ", "コ", "ソ", "ト", "ノ", "ホ", "モ", "ャ", "ュ", "ョ", "↵"}
    };

    private static final String[][] ROMAJI_ROWS = {
        {"q", "w", "e", "r", "t", "y", "u", "i", "o", "p"},
        {"a", "s", "d", "f", "g", "h", "j", "k", "l", "⌫"},
        {"z", "x", "c", "v", "b", "n", "m", "ー", "、", "。", "↵"}
    };

    private static final Map<String, String> DAKUTEN_CYCLE = new HashMap<>();
    private static final Map<String, String> SMALL_CYCLE = new HashMap<>();
    private static final Map<String, String> ROMAJI_TABLE = new HashMap<>();

    static {
        addCycle(DAKUTEN_CYCLE, "か", "が"); addCycle(DAKUTEN_CYCLE, "き", "ぎ");
        addCycle(DAKUTEN_CYCLE, "く", "ぐ"); addCycle(DAKUTEN_CYCLE, "け", "げ");
        addCycle(DAKUTEN_CYCLE, "こ", "ご");
        addCycle(DAKUTEN_CYCLE, "さ", "ざ"); addCycle(DAKUTEN_CYCLE, "し", "じ");
        addCycle(DAKUTEN_CYCLE, "す", "ず"); addCycle(DAKUTEN_CYCLE, "せ", "ぜ");
        addCycle(DAKUTEN_CYCLE, "そ", "ぞ");
        addCycle(DAKUTEN_CYCLE, "た", "だ"); addCycle(DAKUTEN_CYCLE, "ち", "ぢ");
        addCycle(DAKUTEN_CYCLE, "つ", "づ"); addCycle(DAKUTEN_CYCLE, "て", "で");
        addCycle(DAKUTEN_CYCLE, "と", "ど");
        addCycle(DAKUTEN_CYCLE, "は", "ば", "ぱ"); addCycle(DAKUTEN_CYCLE, "ひ", "び", "ぴ");
        addCycle(DAKUTEN_CYCLE, "ふ", "ぶ", "ぷ"); addCycle(DAKUTEN_CYCLE, "へ", "べ", "ぺ");
        addCycle(DAKUTEN_CYCLE, "ほ", "ぼ", "ぽ");
        addCycle(DAKUTEN_CYCLE, "う", "ゔ");

        addCycle(DAKUTEN_CYCLE, "カ", "ガ"); addCycle(DAKUTEN_CYCLE, "キ", "ギ");
        addCycle(DAKUTEN_CYCLE, "ク", "グ"); addCycle(DAKUTEN_CYCLE, "ケ", "ゲ");
        addCycle(DAKUTEN_CYCLE, "コ", "ゴ");
        addCycle(DAKUTEN_CYCLE, "サ", "ザ"); addCycle(DAKUTEN_CYCLE, "シ", "ジ");
        addCycle(DAKUTEN_CYCLE, "ス", "ズ"); addCycle(DAKUTEN_CYCLE, "セ", "ゼ");
        addCycle(DAKUTEN_CYCLE, "ソ", "ゾ");
        addCycle(DAKUTEN_CYCLE, "タ", "ダ"); addCycle(DAKUTEN_CYCLE, "チ", "ヂ");
        addCycle(DAKUTEN_CYCLE, "ツ", "ヅ"); addCycle(DAKUTEN_CYCLE, "テ", "デ");
        addCycle(DAKUTEN_CYCLE, "ト", "ド");
        addCycle(DAKUTEN_CYCLE, "ハ", "バ", "パ"); addCycle(DAKUTEN_CYCLE, "ヒ", "ビ", "ピ");
        addCycle(DAKUTEN_CYCLE, "フ", "ブ", "プ"); addCycle(DAKUTEN_CYCLE, "ヘ", "ベ", "ペ");
        addCycle(DAKUTEN_CYCLE, "ホ", "ボ", "ポ");
        addCycle(DAKUTEN_CYCLE, "ウ", "ヴ");

        addCycle(SMALL_CYCLE, "あ", "ぁ"); addCycle(SMALL_CYCLE, "い", "ぃ");
        addCycle(SMALL_CYCLE, "う", "ぅ"); addCycle(SMALL_CYCLE, "え", "ぇ");
        addCycle(SMALL_CYCLE, "お", "ぉ"); addCycle(SMALL_CYCLE, "つ", "っ");
        addCycle(SMALL_CYCLE, "や", "ゃ"); addCycle(SMALL_CYCLE, "ゆ", "ゅ");
        addCycle(SMALL_CYCLE, "よ", "ょ"); addCycle(SMALL_CYCLE, "わ", "ゎ");

        addCycle(SMALL_CYCLE, "ア", "ァ"); addCycle(SMALL_CYCLE, "イ", "ィ");
        addCycle(SMALL_CYCLE, "ウ", "ゥ"); addCycle(SMALL_CYCLE, "エ", "ェ");
        addCycle(SMALL_CYCLE, "オ", "ォ"); addCycle(SMALL_CYCLE, "ツ", "ッ");
        addCycle(SMALL_CYCLE, "ヤ", "ャ"); addCycle(SMALL_CYCLE, "ユ", "ュ");
        addCycle(SMALL_CYCLE, "ヨ", "ョ"); addCycle(SMALL_CYCLE, "ワ", "ヮ");

        String[][] romajiPairs = {
            {"a", "あ"}, {"i", "い"}, {"u", "う"}, {"e", "え"}, {"o", "お"},
            {"ka", "か"}, {"ki", "き"}, {"ku", "く"}, {"ke", "け"}, {"ko", "こ"},
            {"sa", "さ"}, {"si", "し"}, {"shi", "し"}, {"su", "す"}, {"se", "せ"}, {"so", "そ"},
            {"ta", "た"}, {"ti", "ち"}, {"chi", "ち"}, {"tu", "つ"}, {"tsu", "つ"}, {"te", "て"}, {"to", "と"},
            {"na", "な"}, {"ni", "に"}, {"nu", "ぬ"}, {"ne", "ね"}, {"no", "の"},
            {"ha", "は"}, {"hi", "ひ"}, {"hu", "ふ"}, {"fu", "ふ"}, {"he", "へ"}, {"ho", "ほ"},
            {"ma", "ま"}, {"mi", "み"}, {"mu", "む"}, {"me", "め"}, {"mo", "も"},
            {"ya", "や"}, {"yu", "ゆ"}, {"yo", "よ"},
            {"ra", "ら"}, {"ri", "り"}, {"ru", "る"}, {"re", "れ"}, {"ro", "ろ"},
            {"wa", "わ"}, {"wo", "を"}, {"nn", "ん"}, {"n'", "ん"},
            {"ga", "が"}, {"gi", "ぎ"}, {"gu", "ぐ"}, {"ge", "げ"}, {"go", "ご"},
            {"za", "ざ"}, {"zi", "じ"}, {"ji", "じ"}, {"zu", "ず"}, {"ze", "ぜ"}, {"zo", "ぞ"},
            {"da", "だ"}, {"di", "ぢ"}, {"du", "づ"}, {"de", "で"}, {"do", "ど"},
            {"ba", "ば"}, {"bi", "び"}, {"bu", "ぶ"}, {"be", "べ"}, {"bo", "ぼ"},
            {"pa", "ぱ"}, {"pi", "ぴ"}, {"pu", "ぷ"}, {"pe", "ぺ"}, {"po", "ぽ"},
            {"vu", "ゔ"},
            {"kya", "きゃ"}, {"kyu", "きゅ"}, {"kyo", "きょ"},
            {"sha", "しゃ"}, {"shu", "しゅ"}, {"sho", "しょ"}, {"sya", "しゃ"}, {"syu", "しゅ"}, {"syo", "しょ"},
            {"cha", "ちゃ"}, {"chu", "ちゅ"}, {"cho", "ちょ"}, {"tya", "ちゃ"}, {"tyu", "ちゅ"}, {"tyo", "ちょ"},
            {"nya", "にゃ"}, {"nyu", "にゅ"}, {"nyo", "にょ"},
            {"hya", "ひゃ"}, {"hyu", "ひゅ"}, {"hyo", "ひょ"},
            {"mya", "みゃ"}, {"myu", "みゅ"}, {"myo", "みょ"},
            {"rya", "りゃ"}, {"ryu", "りゅ"}, {"ryo", "りょ"},
            {"gya", "ぎゃ"}, {"gyu", "ぎゅ"}, {"gyo", "ぎょ"},
            {"ja", "じゃ"}, {"ju", "じゅ"}, {"jo", "じょ"}, {"jya", "じゃ"}, {"jyu", "じゅ"}, {"jyo", "じょ"},
            {"zya", "じゃ"}, {"zyu", "じゅ"}, {"zyo", "じょ"},
            {"bya", "びゃ"}, {"byu", "びゅ"}, {"byo", "びょ"},
            {"pya", "ぴゃ"}, {"pyu", "ぴゅ"}, {"pyo", "ぴょ"},
            {"fa", "ふぁ"}, {"fi", "ふぃ"}, {"fe", "ふぇ"}, {"fo", "ふぉ"},
            {"xa", "ぁ"}, {"xi", "ぃ"}, {"xu", "ぅ"}, {"xe", "ぇ"}, {"xo", "ぉ"},
            {"la", "ぁ"}, {"li", "ぃ"}, {"lu", "ぅ"}, {"le", "ぇ"}, {"lo", "ぉ"},
            {"xtu", "っ"}, {"xtsu", "っ"}, {"ltu", "っ"}, {"ltsu", "っ"},
            {"xya", "ゃ"}, {"xyu", "ゅ"}, {"xyo", "ょ"}, {"lya", "ゃ"}, {"lyu", "ゅ"}, {"lyo", "ょ"}
        };
        for (String[] pair : romajiPairs) ROMAJI_TABLE.put(pair[0], pair[1]);
    }

    private static void addCycle(Map<String, String> map, String... items) {
        for (int i = 0; i < items.length; i++) {
            map.put(items[i], items[(i + 1) % items.length]);
        }
    }

    private final XServer xServer;
    private final Runnable onClose;
    private final LinearLayout keysContainer;
    private final TextView tvRomajiBuffer;
    private final TextView btnHiragana;
    private final TextView btnKatakana;
    private final TextView btnRomaji;
    private final TextView btnRomajiScript;

    private int mode = MODE_HIRAGANA;
    private boolean romajiKatakana = false;
    private final StringBuilder romajiBuffer = new StringBuilder();
    private String lastCommitted = null;

    public JapaneseKeyboardView(Context context, XServer xServer, Runnable onClose) {
        super(context);
        this.xServer = xServer;
        this.onClose = onClose;

        setOrientation(VERTICAL);
        setClickable(true);
        setFocusable(false);

        int padH = dp(8);
        int padV = dp(6);
        setPadding(padH, padV, padH, dp(10));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE6141922);
        bg.setCornerRadii(new float[]{dp(16), dp(16), dp(16), dp(16), 0, 0, 0, 0});
        bg.setStroke(dp(1), 0x33FFFFFF);
        setBackground(bg);

        // Top toolbar: mode tabs + romaji preview + space/close
        LinearLayout topBar = new LinearLayout(context);
        topBar.setOrientation(HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        LayoutParams topLp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        topLp.bottomMargin = dp(6);
        addView(topBar, topLp);

        btnHiragana = makePillButton(context, "あ", v -> setMode(MODE_HIRAGANA));
        btnKatakana = makePillButton(context, "ア", v -> setMode(MODE_KATAKANA));
        btnRomaji = makePillButton(context, "Romaji", v -> setMode(MODE_ROMAJI));
        btnRomajiScript = makePillButton(context, "→ あ", v -> {
            romajiKatakana = !romajiKatakana;
            ((TextView) v).setText(romajiKatakana ? "→ ア" : "→ あ");
        });

        topBar.addView(btnHiragana, pillParams());
        topBar.addView(btnKatakana, pillParams());
        topBar.addView(btnRomaji, pillParams());
        topBar.addView(btnRomajiScript, pillParams());

        tvRomajiBuffer = new TextView(context);
        tvRomajiBuffer.setTextColor(0xFF4FC3F7);
        tvRomajiBuffer.setTextSize(14f);
        tvRomajiBuffer.setTypeface(null, Typeface.BOLD);
        tvRomajiBuffer.setGravity(Gravity.CENTER);
        tvRomajiBuffer.setOnClickListener(v -> {
            romajiBuffer.setLength(0);
            updateRomajiPreview();
        });
        LayoutParams bufLp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        topBar.addView(tvRomajiBuffer, bufLp);

        TextView btnSpace = makePillButton(context, "Space", v -> {
            flushPendingN();
            injectXKey(XKeycode.KEY_SPACE);
            lastCommitted = null;
        });
        TextView btnClose = makePillButton(context, "✕", v -> {
            if (this.onClose != null) this.onClose.run();
        });
        topBar.addView(btnSpace, pillParams());
        topBar.addView(btnClose, pillParams());

        keysContainer = new LinearLayout(context);
        keysContainer.setOrientation(VERTICAL);
        addView(keysContainer, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        rebuildKeys();
    }

    private LayoutParams pillParams() {
        LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, dp(32));
        lp.rightMargin = dp(6);
        return lp;
    }

    private TextView makePillButton(Context context, String label, OnClickListener listener) {
        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(12f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(10), 0, dp(10), 0);
        tv.setBackground(makeKeyBg(0xFF28303E, dp(10)));
        tv.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            listener.onClick(v);
        });
        return tv;
    }

    private void setMode(int newMode) {
        if (mode == newMode) return;
        flushPendingN();
        romajiBuffer.setLength(0);
        mode = newMode;
        rebuildKeys();
    }

    private void updateModePills() {
        btnHiragana.setBackground(makeKeyBg(mode == MODE_HIRAGANA ? 0xFF0288D1 : 0xFF28303E, dp(10)));
        btnKatakana.setBackground(makeKeyBg(mode == MODE_KATAKANA ? 0xFF0288D1 : 0xFF28303E, dp(10)));
        btnRomaji.setBackground(makeKeyBg(mode == MODE_ROMAJI ? 0xFF0288D1 : 0xFF28303E, dp(10)));
        btnRomajiScript.setVisibility(mode == MODE_ROMAJI ? View.VISIBLE : View.GONE);
        updateRomajiPreview();
    }

    private void updateRomajiPreview() {
        tvRomajiBuffer.setText(romajiBuffer.length() > 0 ? romajiBuffer.toString() : "");
    }

    private void rebuildKeys() {
        updateModePills();
        keysContainer.removeAllViews();
        String[][] rows = (mode == MODE_HIRAGANA) ? HIRAGANA_GRID
            : (mode == MODE_KATAKANA ? KATAKANA_GRID : ROMAJI_ROWS);

        int keyHeight = mode == MODE_ROMAJI ? dp(44) : dp(38);
        int gap = dp(3);

        for (String[] rowKeys : rows) {
            LinearLayout row = new LinearLayout(getContext());
            row.setOrientation(HORIZONTAL);
            LayoutParams rowLp = new LayoutParams(LayoutParams.MATCH_PARENT, keyHeight);
            rowLp.bottomMargin = gap;
            for (String key : rowKeys) {
                TextView btn = makeKeyView(key);
                LayoutParams kp = new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f);
                kp.leftMargin = gap / 2;
                kp.rightMargin = gap / 2;
                row.addView(btn, kp);
            }
            keysContainer.addView(row, rowLp);
        }
    }

    private TextView makeKeyView(final String key) {
        final boolean isAction = key.equals("⌫") || key.equals("↵") || key.equals("゛゜") || key.equals("小");
        final int normalColor = key.equals("↵") ? 0xFF0277BD : (isAction ? 0xFF333D4F : 0xFF222936);
        final int pressedColor = 0xFF0288D1;

        TextView tv = new TextView(getContext());
        tv.setText(key);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(key.length() > 1 ? 12f : 16f);
        tv.setTypeface(null, isAction ? Typeface.BOLD : Typeface.NORMAL);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(makeKeyBg(normalColor, dp(7)));
        tv.setOnTouchListener((v, event) -> {
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                v.setBackground(makeKeyBg(pressedColor, dp(7)));
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            }
            else if (event.getAction() == MotionEvent.ACTION_UP) {
                v.setBackground(makeKeyBg(normalColor, dp(7)));
                onKeyPressed(key);
            }
            else if (event.getAction() == MotionEvent.ACTION_CANCEL) {
                v.setBackground(makeKeyBg(normalColor, dp(7)));
            }
            return true;
        });
        return tv;
    }

    private void onKeyPressed(String key) {
        if (key.equals("⌫")) {
            if (mode == MODE_ROMAJI && romajiBuffer.length() > 0) {
                romajiBuffer.deleteCharAt(romajiBuffer.length() - 1);
                updateRomajiPreview();
                return;
            }
            injectXKey(XKeycode.KEY_BKSP);
            lastCommitted = null;
            return;
        }
        if (key.equals("↵")) {
            flushPendingN();
            injectXKey(XKeycode.KEY_ENTER);
            lastCommitted = null;
            return;
        }
        if (key.equals("゛゜")) {
            cycleLastChar(DAKUTEN_CYCLE);
            return;
        }
        if (key.equals("小")) {
            cycleLastChar(SMALL_CYCLE);
            return;
        }

        if (mode == MODE_ROMAJI && key.length() == 1 && key.charAt(0) >= 'a' && key.charAt(0) <= 'z') {
            handleRomajiChar(key.charAt(0));
            return;
        }

        flushPendingN();
        commitText(key);
    }

    private void cycleLastChar(Map<String, String> cycleMap) {
        if (lastCommitted == null) return;
        String next = cycleMap.get(lastCommitted);
        if (next == null) return;
        injectXKey(XKeycode.KEY_BKSP);
        commitText(next);
    }

    private void handleRomajiChar(char c) {
        // Standalone 'n' followed by a non-vowel/non-y/non-n consonant becomes 'ん'
        if (romajiBuffer.length() == 1 && romajiBuffer.charAt(0) == 'n'
                && c != 'a' && c != 'i' && c != 'u' && c != 'e' && c != 'o' && c != 'y' && c != 'n') {
            romajiBuffer.setLength(0);
            commitText(applyRomajiScript("ん"));
        }

        // Double consonant (e.g. kk, tt, pp, ss) emits small tsu 'っ'
        if (romajiBuffer.length() == 1 && romajiBuffer.charAt(0) == c
                && c != 'a' && c != 'i' && c != 'u' && c != 'e' && c != 'o' && c != 'n') {
            commitText(applyRomajiScript("っ"));
            updateRomajiPreview();
            return;
        }

        romajiBuffer.append(c);
        String buf = romajiBuffer.toString();

        String match = ROMAJI_TABLE.get(buf);
        if (match != null) {
            romajiBuffer.setLength(0);
            commitText(applyRomajiScript(match));
            updateRomajiPreview();
            return;
        }

        // If no romaji entry starts with buf, drop the oldest char and retry
        while (romajiBuffer.length() > 0 && !hasRomajiPrefix(romajiBuffer.toString())) {
            romajiBuffer.deleteCharAt(0);
            String retry = ROMAJI_TABLE.get(romajiBuffer.toString());
            if (retry != null) {
                romajiBuffer.setLength(0);
                commitText(applyRomajiScript(retry));
                break;
            }
        }
        updateRomajiPreview();
    }

    private void flushPendingN() {
        if (romajiBuffer.length() == 1 && romajiBuffer.charAt(0) == 'n') {
            romajiBuffer.setLength(0);
            commitText(applyRomajiScript("ん"));
            updateRomajiPreview();
        }
    }

    private boolean hasRomajiPrefix(String prefix) {
        for (String k : ROMAJI_TABLE.keySet()) {
            if (k.startsWith(prefix)) return true;
        }
        return false;
    }

    private String applyRomajiScript(String hiragana) {
        if (!romajiKatakana) return hiragana;
        StringBuilder sb = new StringBuilder(hiragana.length());
        for (int i = 0; i < hiragana.length(); i++) {
            char ch = hiragana.charAt(i);
            if (ch >= 0x3041 && ch <= 0x3096) sb.append((char)(ch + 0x60));
            else sb.append(ch);
        }
        return sb.toString();
    }

    private void commitText(String text) {
        if (xServer == null || text == null || text.isEmpty()) return;
        E02_KeyInput.sendText(xServer, text);
        lastCommitted = text.length() == 1 ? text : null;
    }

    private void injectXKey(XKeycode keycode) {
        if (xServer == null) return;
        xServer.injectKeyPress(keycode);
        postDelayed(() -> xServer.injectKeyRelease(keycode), 20);
    }

    private GradientDrawable makeKeyBg(int color, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
