package com.winlator.runtime.controls;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.SparseArray;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;

/**
 * Full on-screen PC keyboard. Shift, Ctrl and Alt latch: tap one, then a key, and the
 * modifier is held for that key only (tap it twice to keep it held down, e.g. Ctrl to
 * skip messages; a third tap releases it). Fn turns the
 * number row into F1-F12.
 */
public class VirtualKeyboardView extends View {
    public interface KeySink {
        void onKey(int keyCode, boolean pressed);
    }

    private static final int MOD_NONE = 0, MOD_LATCHED = 1, MOD_LOCKED = 2;
    private static final int KEY_FN = -1;

    private static final class Key {
        final String label;
        final String fnLabel;
        final int keyCode;
        final int fnKeyCode;
        final float weight;
        final RectF rect = new RectF();

        Key(String label, int keyCode, float weight) {
            this(label, keyCode, weight, null, 0);
        }

        Key(String label, int keyCode, float weight, String fnLabel, int fnKeyCode) {
            this.label = label;
            this.keyCode = keyCode;
            this.weight = weight;
            this.fnLabel = fnLabel;
            this.fnKeyCode = fnKeyCode;
        }

        boolean isModifier() {
            return keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT ||
                   keyCode == KeyEvent.KEYCODE_CTRL_LEFT || keyCode == KeyEvent.KEYCODE_CTRL_RIGHT ||
                   keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT;
        }
    }

    private final ArrayList<Key[]> rows = new ArrayList<>();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF panel = new RectF();
    private final SparseArray<Key> pressedKeys = new SparseArray<>();
    private int shiftState = MOD_NONE, ctrlState = MOD_NONE, altState = MOD_NONE;
    private boolean fn = false;
    private KeySink keySink;

    public VirtualKeyboardView(Context context) {
        super(context);
        String[] digits = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "0"};
        Key[] row0 = new Key[14];
        row0[0] = new Key("`", KeyEvent.KEYCODE_GRAVE, 1, "Esc", KeyEvent.KEYCODE_ESCAPE);
        for (int i = 0; i < 10; i++) {
            row0[i + 1] = new Key(digits[i], KeyEvent.KEYCODE_1 + (i == 9 ? -1 : i), 1, "F" + (i + 1), KeyEvent.KEYCODE_F1 + i);
        }
        row0[11] = new Key("-", KeyEvent.KEYCODE_MINUS, 1, "F11", KeyEvent.KEYCODE_F11);
        row0[12] = new Key("=", KeyEvent.KEYCODE_EQUALS, 1, "F12", KeyEvent.KEYCODE_F12);
        row0[13] = new Key("⌫", KeyEvent.KEYCODE_DEL, 2.2f, "Del", KeyEvent.KEYCODE_FORWARD_DEL);
        rows.add(row0);
        rows.add(letters(new Key("Tab", KeyEvent.KEYCODE_TAB, 2.2f), "QWERTYUIOP",
            new Key("[", KeyEvent.KEYCODE_LEFT_BRACKET, 1, "PgUp", KeyEvent.KEYCODE_PAGE_UP),
            new Key("]", KeyEvent.KEYCODE_RIGHT_BRACKET, 1, "PgDn", KeyEvent.KEYCODE_PAGE_DOWN),
            new Key("\\", KeyEvent.KEYCODE_BACKSLASH, 1)));
        rows.add(letters(new Key("Caps", KeyEvent.KEYCODE_CAPS_LOCK, 1.8f), "ASDFGHJKL",
            new Key(";", KeyEvent.KEYCODE_SEMICOLON, 1, "Home", KeyEvent.KEYCODE_MOVE_HOME),
            new Key("'", KeyEvent.KEYCODE_APOSTROPHE, 1, "End", KeyEvent.KEYCODE_MOVE_END),
            new Key("Enter", KeyEvent.KEYCODE_ENTER, 2.2f)));
        rows.add(letters(new Key("Shift", KeyEvent.KEYCODE_SHIFT_LEFT, 2.5f), "ZXCVBNM",
            new Key(",", KeyEvent.KEYCODE_COMMA, 1),
            new Key(".", KeyEvent.KEYCODE_PERIOD, 1, "↑", KeyEvent.KEYCODE_DPAD_UP),
            new Key("/", KeyEvent.KEYCODE_SLASH, 1),
            new Key("Shift", KeyEvent.KEYCODE_SHIFT_RIGHT, 2.5f)));
        rows.add(new Key[]{
            new Key("Ctrl", KeyEvent.KEYCODE_CTRL_LEFT, 1.8f),
            new Key("Fn", KEY_FN, 1.2f),
            new Key("Alt", KeyEvent.KEYCODE_ALT_LEFT, 1.5f),
            new Key("Space", KeyEvent.KEYCODE_SPACE, 5.2f),
            new Key("←", KeyEvent.KEYCODE_DPAD_LEFT, 1.1f),
            new Key("↓", KeyEvent.KEYCODE_DPAD_DOWN, 1.1f),
            new Key("→", KeyEvent.KEYCODE_DPAD_RIGHT, 1.1f),
            new Key("Ctrl", KeyEvent.KEYCODE_CTRL_RIGHT, 1.8f)
        });
    }

    private static Key[] letters(Key first, String letters, Key... last) {
        Key[] row = new Key[1 + letters.length() + last.length];
        row[0] = first;
        for (int i = 0; i < letters.length(); i++) {
            char c = letters.charAt(i);
            row[i + 1] = new Key(String.valueOf(c), KeyEvent.KEYCODE_A + (c - 'A'), 1);
        }
        System.arraycopy(last, 0, row, 1 + letters.length(), last.length);
        return row;
    }

    public void setKeySink(KeySink keySink) {
        this.keySink = keySink;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        layoutKeys(w, h);
    }

    private void layoutKeys(int w, int h) {
        float panelWidth = Math.min(w * 0.82f, h * 1.9f);
        float panelHeight = Math.min(h * 0.52f, panelWidth * 0.4f);
        float left = (w - panelWidth) * 0.5f;
        float top = h - panelHeight - h * 0.02f;
        panel.set(left, top, left + panelWidth, top + panelHeight);

        float pad = panelHeight * 0.03f;
        float gap = panelHeight * 0.02f;
        float rowHeight = (panelHeight - pad * 2 - gap * (rows.size() - 1)) / rows.size();
        float y = top + pad;
        for (Key[] row : rows) {
            float totalWeight = 0;
            for (Key key : row) totalWeight += key.weight;
            float unit = (panelWidth - pad * 2 - gap * (row.length - 1)) / totalWeight;
            float x = left + pad;
            for (Key key : row) {
                float kw = unit * key.weight;
                key.rect.set(x, y, x + kw, y + rowHeight);
                x += kw + gap;
            }
            y += rowHeight + gap;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float radius = panel.height() * 0.05f;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xcc6e6e74);
        canvas.drawRoundRect(panel, radius, radius, paint);

        paint.setTextAlign(Paint.Align.CENTER);
        for (Key[] row : rows) {
            for (Key key : row) {
                boolean active = isActive(key);
                paint.setColor(active ? 0xff8a8a90 : 0xff474747);
                float r = key.rect.height() * 0.12f;
                canvas.drawRoundRect(key.rect, r, r, paint);

                String label = fn && key.fnLabel != null ? key.fnLabel : key.label;
                paint.setColor(0xffffffff);
                paint.setTextSize(key.rect.height() * (label.length() > 2 ? 0.34f : 0.45f));
                float ty = key.rect.centerY() - (paint.descent() + paint.ascent()) * 0.5f;
                canvas.drawText(label, key.rect.centerX(), ty, paint);
            }
        }
    }

    private boolean isActive(Key key) {
        if (pressedKeys.indexOfValue(key) >= 0) return true;
        if (key.keyCode == KEY_FN) return fn;
        switch (key.keyCode) {
            case KeyEvent.KEYCODE_SHIFT_LEFT:
            case KeyEvent.KEYCODE_SHIFT_RIGHT:
                return shiftState != MOD_NONE;
            case KeyEvent.KEYCODE_CTRL_LEFT:
            case KeyEvent.KEYCODE_CTRL_RIGHT:
                return ctrlState != MOD_NONE;
            case KeyEvent.KEYCODE_ALT_LEFT:
            case KeyEvent.KEYCODE_ALT_RIGHT:
                return altState != MOD_NONE;
        }
        return false;
    }

    private Key keyAt(float x, float y) {
        for (Key[] row : rows) for (Key key : row) if (key.rect.contains(x, y)) return key;
        return null;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int index = event.getActionIndex();
        int pointerId = event.getPointerId(index);
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                float x = event.getX(index), y = event.getY(index);
                // touches outside the keyboard go to the game
                if (!panel.contains(x, y)) return action != MotionEvent.ACTION_DOWN;
                Key key = keyAt(x, y);
                if (key != null) {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    pressKey(key);
                    pressedKeys.put(pointerId, key);
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL: {
                Key key = pressedKeys.get(pointerId);
                if (key != null) {
                    pressedKeys.remove(pointerId);
                    releaseKey(key);
                    invalidate();
                }
                if (action == MotionEvent.ACTION_CANCEL) {
                    for (int i = 0; i < pressedKeys.size(); i++) releaseKey(pressedKeys.valueAt(i));
                    pressedKeys.clear();
                }
                return true;
            }
        }
        return true;
    }

    private void pressKey(Key key) {
        if (key.keyCode == KEY_FN) {
            fn = !fn;
            return;
        }
        if (key.isModifier()) return; // modifiers act on release (latch / lock)
        int keyCode = fn && key.fnKeyCode != 0 ? key.fnKeyCode : key.keyCode;
        // locked modifiers are already held down
        if (shiftState == MOD_LATCHED) send(KeyEvent.KEYCODE_SHIFT_LEFT, true);
        if (ctrlState == MOD_LATCHED) send(KeyEvent.KEYCODE_CTRL_LEFT, true);
        if (altState == MOD_LATCHED) send(KeyEvent.KEYCODE_ALT_LEFT, true);
        send(keyCode, true);
    }

    private void releaseKey(Key key) {
        if (key.keyCode == KEY_FN) return;
        if (key.isModifier()) {
            switch (key.keyCode) {
                case KeyEvent.KEYCODE_SHIFT_LEFT:
                case KeyEvent.KEYCODE_SHIFT_RIGHT:
                    shiftState = nextModState(shiftState, KeyEvent.KEYCODE_SHIFT_LEFT);
                    break;
                case KeyEvent.KEYCODE_CTRL_LEFT:
                case KeyEvent.KEYCODE_CTRL_RIGHT:
                    ctrlState = nextModState(ctrlState, KeyEvent.KEYCODE_CTRL_LEFT);
                    break;
                default:
                    altState = nextModState(altState, KeyEvent.KEYCODE_ALT_LEFT);
                    break;
            }
            return;
        }
        int keyCode = fn && key.fnKeyCode != 0 ? key.fnKeyCode : key.keyCode;
        send(keyCode, false);
        if (altState == MOD_LATCHED) send(KeyEvent.KEYCODE_ALT_LEFT, false);
        if (ctrlState == MOD_LATCHED) send(KeyEvent.KEYCODE_CTRL_LEFT, false);
        if (shiftState == MOD_LATCHED) send(KeyEvent.KEYCODE_SHIFT_LEFT, false);
        if (shiftState == MOD_LATCHED) shiftState = MOD_NONE;
        if (ctrlState == MOD_LATCHED) ctrlState = MOD_NONE;
        if (altState == MOD_LATCHED) altState = MOD_NONE;
    }

    /** none -> latched -> locked (held down until the next tap) -> none */
    private int nextModState(int state, int keyCode) {
        if (state == MOD_NONE) return MOD_LATCHED;
        if (state == MOD_LATCHED) {
            send(keyCode, true);
            return MOD_LOCKED;
        }
        send(keyCode, false);
        return MOD_NONE;
    }

    /** lets go of locked modifiers, e.g. when the keyboard is hidden */
    public void releaseLockedModifiers() {
        if (shiftState == MOD_LOCKED) send(KeyEvent.KEYCODE_SHIFT_LEFT, false);
        if (ctrlState == MOD_LOCKED) send(KeyEvent.KEYCODE_CTRL_LEFT, false);
        if (altState == MOD_LOCKED) send(KeyEvent.KEYCODE_ALT_LEFT, false);
        shiftState = ctrlState = altState = MOD_NONE;
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        releaseLockedModifiers();
        super.onDetachedFromWindow();
    }

    private void send(int keyCode, boolean pressed) {
        if (keySink != null) keySink.onKey(keyCode, pressed);
    }
}
