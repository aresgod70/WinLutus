package com.winlator.html5;

import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.webkit.WebView;

import com.winlator.inputcontrols.Binding;
import com.winlator.inputcontrols.ExternalController;
import com.winlator.inputcontrols.GamepadState;
import com.winlator.widget.InputControlsView;

import java.util.Locale;

/**
 * Turns the on-screen controls into input for the game: keyboard bindings
 * become key events, gamepad bindings a virtual standard gamepad (see
 * __winlatorPad in shim.js), and touches that miss the controls go to the
 * game as taps.
 */
class Html5GameInput implements InputControlsView.InputTarget {
    private final WebView webView;
    private int forwardedPointerId = -1;
    private long forwardedDownTime;
    private long lastMoveTime = -1;

    Html5GameInput(WebView webView) {
        this.webView = webView;
    }

    @Override
    public void onKey(Binding binding, boolean pressed) {
        int keyCode = toAndroidKeyCode(binding);
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) return;
        long now = SystemClock.uptimeMillis();
        webView.dispatchKeyEvent(new KeyEvent(now, now, pressed ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, keyCode, 0));
    }

    @Override
    public void onGamepadState(GamepadState state) {
        // standard gamepad layout: A B X Y L1 R1 L2 R2 Select Start L3 R3 Up Down Left Right Home
        float[] buttons = {
            pressed(state, ExternalController.IDX_BUTTON_A), pressed(state, ExternalController.IDX_BUTTON_B),
            pressed(state, ExternalController.IDX_BUTTON_X), pressed(state, ExternalController.IDX_BUTTON_Y),
            pressed(state, ExternalController.IDX_BUTTON_L1), pressed(state, ExternalController.IDX_BUTTON_R1),
            state.triggerL, state.triggerR,
            pressed(state, ExternalController.IDX_BUTTON_SELECT), pressed(state, ExternalController.IDX_BUTTON_START),
            pressed(state, ExternalController.IDX_BUTTON_L3), pressed(state, ExternalController.IDX_BUTTON_R3),
            state.dpad[0] ? 1 : 0, state.dpad[2] ? 1 : 0, state.dpad[3] ? 1 : 0, state.dpad[1] ? 1 : 0, 0
        };
        // the controls report up as positive (XInput); the browser wants up negative
        float[] axes = {state.thumbLX, -state.thumbLY, state.thumbRX, -state.thumbRY};

        StringBuilder script = new StringBuilder("window.__winlatorPad&&__winlatorPad([");
        for (int i = 0; i < buttons.length; i++) script.append(i > 0 ? "," : "").append(format(buttons[i]));
        script.append("],[");
        for (int i = 0; i < axes.length; i++) script.append(i > 0 ? "," : "").append(format(axes[i]));
        script.append("])");
        webView.evaluateJavascript(script.toString(), null);
    }

    private static float pressed(GamepadState state, int buttonIdx) {
        return state.isPressed(buttonIdx) ? 1 : 0;
    }

    private static String format(float value) {
        return String.format(Locale.ENGLISH, "%.3f", value);
    }

    /** passes one finger at a time to the game; fingers on the controls stay out of it */
    @Override
    public void onTouch(MotionEvent event) {
        int action = event.getActionMasked();
        int index = event.getActionIndex();

        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                if (forwardedPointerId != -1) return;
                forwardedPointerId = event.getPointerId(index);
                forwardedDownTime = event.getEventTime();
                send(MotionEvent.ACTION_DOWN, event.getX(index), event.getY(index), event.getEventTime());
                break;
            case MotionEvent.ACTION_MOVE: {
                int moveIndex = event.findPointerIndex(forwardedPointerId);
                // the controls report a move once per finger; send it once
                if (moveIndex < 0 || event.getEventTime() == lastMoveTime) return;
                lastMoveTime = event.getEventTime();
                send(MotionEvent.ACTION_MOVE, event.getX(moveIndex), event.getY(moveIndex), event.getEventTime());
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerId(index) != forwardedPointerId) return;
                send(MotionEvent.ACTION_UP, event.getX(index), event.getY(index), event.getEventTime());
                forwardedPointerId = -1;
                break;
            case MotionEvent.ACTION_CANCEL:
                if (forwardedPointerId == -1) return;
                send(MotionEvent.ACTION_CANCEL, event.getX(), event.getY(), event.getEventTime());
                forwardedPointerId = -1;
                break;
        }
    }

    private void send(int action, float x, float y, long eventTime) {
        MotionEvent event = MotionEvent.obtain(forwardedDownTime, eventTime, action, x, y, 0);
        webView.dispatchTouchEvent(event);
        event.recycle();
    }

    static int toAndroidKeyCode(Binding binding) {
        switch (binding) {
            case KEY_UP: return KeyEvent.KEYCODE_DPAD_UP;
            case KEY_RIGHT: return KeyEvent.KEYCODE_DPAD_RIGHT;
            case KEY_DOWN: return KeyEvent.KEYCODE_DPAD_DOWN;
            case KEY_LEFT: return KeyEvent.KEYCODE_DPAD_LEFT;
            case KEY_ESC: return KeyEvent.KEYCODE_ESCAPE;
            case KEY_BKSP: return KeyEvent.KEYCODE_DEL;
            case KEY_DEL: return KeyEvent.KEYCODE_FORWARD_DEL;
            case KEY_CTRL_L: return KeyEvent.KEYCODE_CTRL_LEFT;
            case KEY_CTRL_R: return KeyEvent.KEYCODE_CTRL_RIGHT;
            case KEY_SHIFT_L: return KeyEvent.KEYCODE_SHIFT_LEFT;
            case KEY_SHIFT_R: return KeyEvent.KEYCODE_SHIFT_RIGHT;
            case KEY_ALT_L: return KeyEvent.KEYCODE_ALT_LEFT;
            case KEY_ALT_R: return KeyEvent.KEYCODE_ALT_RIGHT;
            case KEY_HOME: return KeyEvent.KEYCODE_MOVE_HOME;
            case KEY_END: return KeyEvent.KEYCODE_MOVE_END;
            case KEY_PRTSCN: return KeyEvent.KEYCODE_SYSRQ;
            case KEY_PG_UP: return KeyEvent.KEYCODE_PAGE_UP;
            case KEY_PG_DOWN: return KeyEvent.KEYCODE_PAGE_DOWN;
            case KEY_BRACKET_LEFT: return KeyEvent.KEYCODE_LEFT_BRACKET;
            case KEY_BRACKET_RIGHT: return KeyEvent.KEYCODE_RIGHT_BRACKET;
            case KEY_KP_ADD: return KeyEvent.KEYCODE_NUMPAD_ADD;
            case KEY_KP_SUBTRACT: return KeyEvent.KEYCODE_NUMPAD_SUBTRACT;
        }

        String name = binding.name();
        if (!name.startsWith("KEY_")) return KeyEvent.KEYCODE_UNKNOWN;
        name = name.substring(4);
        // KEY_KP_0..9 -> NUMPAD_0..9; the rest share Android's names (A, 0, F1, TAB, SPACE, ENTER...)
        if (name.startsWith("KP_")) name = "NUMPAD_" + name.substring(3);
        return KeyEvent.keyCodeFromString("KEYCODE_" + name);
    }
}
