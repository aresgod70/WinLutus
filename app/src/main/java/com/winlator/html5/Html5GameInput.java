package com.winlator.html5;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.webkit.WebView;

import com.winlator.runtime.controls.GameInputTarget;
import com.winlator.runtime.controls.GamepadState;

import java.util.Locale;

/**
 * Turns the on-screen controls into input for the game: keyboard bindings
 * become key events, gamepad bindings a virtual standard gamepad (see
 * __winlatorPad in shim.js), and touches that miss the controls go to the
 * game as taps.
 */
class Html5GameInput extends GameInputTarget {
    private final WebView webView;
    private final boolean useMousePointer;
    private int forwardedPointerId = -1;
    private long forwardedDownTime;
    private long lastMoveTime = -1;
    private boolean sending;
    private int metaState;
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
    /** set while the virtual mouse is on: fingers drive its pointer instead of touching */
    private Html5VirtualMouse virtualMouse;

    Html5GameInput(WebView webView, boolean useMousePointer) {
        this.webView = webView;
        this.useMousePointer = useMousePointer;
    }

    @Override
    public void sendKey(int keyCode, boolean pressed) {
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) return;
        int meta = metaFlag(keyCode);
        if (meta != 0) metaState = pressed ? metaState | meta : metaState & ~meta;
        long now = SystemClock.uptimeMillis();
        // the held modifiers go with every key, so Shift+A types "A" in the page
        webView.dispatchKeyEvent(new KeyEvent(now, now, pressed ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, keyCode, 0, metaState));
    }

    private static int metaFlag(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_SHIFT_LEFT: return KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_RIGHT_ON;
            case KeyEvent.KEYCODE_CTRL_LEFT: return KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_RIGHT_ON;
            case KeyEvent.KEYCODE_ALT_LEFT: return KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
            case KeyEvent.KEYCODE_ALT_RIGHT: return KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON;
        }
        return 0;
    }

    @Override
    public void onGamepadState(GamepadState state) {
        // standard gamepad layout: A B X Y L1 R1 L2 R2 Select Start L3 R3 Up Down Left Right Home
        float[] buttons = {
            pressed(state, BUTTON_A), pressed(state, BUTTON_B),
            pressed(state, BUTTON_X), pressed(state, BUTTON_Y),
            pressed(state, BUTTON_L1), pressed(state, BUTTON_R1),
            state.triggerL, state.triggerR,
            pressed(state, BUTTON_SELECT), pressed(state, BUTTON_START),
            pressed(state, BUTTON_L3), pressed(state, BUTTON_R3),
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

    void setVirtualMouse(Html5VirtualMouse virtualMouse) {
        this.virtualMouse = virtualMouse;
    }

    /** passes one finger at a time to the game; fingers on the controls stay out of it */
    @Override
    public void onTouch(MotionEvent event) {
        if (virtualMouse != null && !isMouseEvent(event)) {
            virtualMouse.onTouch(event);
            return;
        }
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
        MotionEvent.PointerProperties properties = new MotionEvent.PointerProperties();
        properties.id = 0;
        properties.toolType = useMousePointer ? MotionEvent.TOOL_TYPE_MOUSE : MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.pressure = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) ? 0 : 1;
        coords.size = 1;
        int buttonState = useMousePointer && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE)
            ? MotionEvent.BUTTON_PRIMARY : 0;
        int source = useMousePointer ? InputDevice.SOURCE_MOUSE : InputDevice.SOURCE_TOUCHSCREEN;
        MotionEvent event = MotionEvent.obtain(forwardedDownTime, eventTime, action, 1, new MotionEvent.PointerProperties[]{properties},
            new MotionEvent.PointerCoords[]{coords}, 0, buttonState, 1, 1, 0, 0, source, 0);
        sending = true;
        try {
            webView.dispatchTouchEvent(event);
        }
        finally {
            sending = false;
            event.recycle();
        }
        // the WebView turns mouse down and up into nothing (it waits for
        // button press events): the page presses the button itself
        if (useMousePointer && action != MotionEvent.ACTION_MOVE)
            mouseButton(x, y, action == MotionEvent.ACTION_DOWN ? 1 : action == MotionEvent.ACTION_UP ? 0 : -1);
    }

    /** state 1 presses, 0 releases and clicks, -1 releases without a click */
    private void mouseButton(float x, float y, int state) {
        if (webView.getWidth() <= 0 || webView.getHeight() <= 0) return;
        webView.evaluateJavascript(String.format(Locale.ENGLISH, "window.__winlatorMouseButton&&__winlatorMouseButton(%.4f,%.4f,%d)",
            x / webView.getWidth(), y / webView.getHeight(), state), null);
    }

    /** true while a touch made here is on its way to the WebView */
    boolean isSending() {
        return sending;
    }
}
