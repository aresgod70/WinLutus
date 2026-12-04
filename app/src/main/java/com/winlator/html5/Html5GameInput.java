package com.winlator.html5;

import android.os.SystemClock;
import android.view.InputDevice;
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
    private boolean sending;
    // a quick tap with two fingers is a right click, as on a touchpad
    private static final long TWO_FINGER_TAP_TIME = 400;
    private static final float TWO_FINGER_TAP_SLOP = 40;
    private boolean twoFingers;
    private boolean twoFingerTap;
    private int fingerCount;
    private long twoFingerDownTime;
    private float tapX, tapY;
    private final int[] tapPointerIds = new int[2];
    private final float[] tapStartX = new float[2], tapStartY = new float[2];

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

    static boolean isMouseEvent(MotionEvent event) {
        return event != null && (
            event.isFromSource(InputDevice.SOURCE_MOUSE) ||
            (event.getPointerCount() > 0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE)
        );
    }

    /** passes one finger at a time to the game; fingers on the controls stay out of it */
    @Override
    public void onTouch(MotionEvent event) {
        if (isMouseEvent(event)) {
            sending = true;
            try {
                webView.dispatchTouchEvent(event);
            }
            finally {
                sending = false;
            }
            return;
        }

        int action = event.getActionMasked();
        int index = event.getActionIndex();

        if (handleTwoFingers(event, action, index)) return;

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

    /** true when the event belongs to a two-finger gesture and must not reach the game as a touch */
    private boolean handleTwoFingers(MotionEvent event, int action, int index) {
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                fingerCount = 1;
                return false;
            case MotionEvent.ACTION_POINTER_DOWN:
                fingerCount++;
                if (twoFingers || forwardedPointerId == -1 || fingerCount != 2) return twoFingers;
                // the first finger is not a tap any more
                int first = event.findPointerIndex(forwardedPointerId);
                send(MotionEvent.ACTION_CANCEL, first >= 0 ? event.getX(first) : 0, first >= 0 ? event.getY(first) : 0, event.getEventTime());
                tapX = first >= 0 ? event.getX(first) : event.getX(index);
                tapY = first >= 0 ? event.getY(first) : event.getY(index);
                tapPointerIds[0] = forwardedPointerId;
                tapStartX[0] = tapX;
                tapStartY[0] = tapY;
                tapPointerIds[1] = event.getPointerId(index);
                tapStartX[1] = event.getX(index);
                tapStartY[1] = event.getY(index);
                forwardedPointerId = -1;
                twoFingers = true;
                twoFingerTap = event.getEventTime() - forwardedDownTime < TWO_FINGER_TAP_TIME;
                twoFingerDownTime = forwardedDownTime;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!twoFingers) return false;
                // fingers that slide make a gesture, not a tap
                for (int i = 0; i < 2 && twoFingerTap; i++) {
                    int pointerIndex = event.findPointerIndex(tapPointerIds[i]);
                    if (pointerIndex >= 0 && Math.hypot(event.getX(pointerIndex) - tapStartX[i], event.getY(pointerIndex) - tapStartY[i]) > TWO_FINGER_TAP_SLOP) {
                        twoFingerTap = false;
                    }
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                fingerCount = Math.max(0, fingerCount - 1);
                return twoFingers;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                fingerCount = 0;
                if (!twoFingers) return false;
                twoFingers = false;
                if (action == MotionEvent.ACTION_UP && twoFingerTap && event.getEventTime() - twoFingerDownTime < TWO_FINGER_TAP_TIME * 2) rightClick(tapX, tapY);
                return true;
        }
        return false;
    }

    private void rightClick(float x, float y) {
        if (webView.getWidth() <= 0 || webView.getHeight() <= 0) return;
        webView.evaluateJavascript(String.format(Locale.ENGLISH, "window.__winlatorRightClick&&__winlatorRightClick(%.4f,%.4f)",
            x / webView.getWidth(), y / webView.getHeight()), null);
    }

    private void send(int action, float x, float y, long eventTime) {
        // a finger on the touchscreen: the page must see a touch pointer
        MotionEvent.PointerProperties properties = new MotionEvent.PointerProperties();
        properties.id = 0;
        properties.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.pressure = 1;
        coords.size = 1;
        MotionEvent event = MotionEvent.obtain(forwardedDownTime, eventTime, action, 1, new MotionEvent.PointerProperties[]{properties},
            new MotionEvent.PointerCoords[]{coords}, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        sending = true;
        try {
            webView.dispatchTouchEvent(event);
        }
        finally {
            sending = false;
            event.recycle();
        }
    }

    /** true while a touch made here is on its way to the WebView */
    boolean isSending() {
        return sending;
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
