package com.winlator.mkxp;

import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import com.winlator.runtime.controls.Binding;
import com.winlator.runtime.controls.GameInputTarget;
import com.winlator.runtime.controls.GamepadState;

import org.libsdl.app.SDLActivity;
import org.libsdl.app.SDLControllerManager;

/**
 * Translates Winlator's InputControlsView events into SDL2 native input for mkxp-z:
 * - Keyboard bindings -> SDLActivity.onNativeKeyDown / onNativeKeyUp
 * - Gamepad bindings -> virtual SDL GameController (SDLControllerManager)
 * - Unhandled touches -> single-finger SDL touch, two-finger tap -> Escape (Cancel/Menu)
 */
class MkxpGameInput extends GameInputTarget {
    private static final int VIRTUAL_JOY_ID = 0x57494E4C; // "WINL"
    private static final int VIRTUAL_TOUCH_DEV_ID = 1;
    private static final long TWO_FINGER_TAP_TIME = 400;
    private static final float TWO_FINGER_TAP_SLOP = 40;

    private static final int[][] GAMEPAD_BUTTON_MAP = {
        {BUTTON_A, KeyEvent.KEYCODE_BUTTON_A},
        {BUTTON_B, KeyEvent.KEYCODE_BUTTON_B},
        {BUTTON_X, KeyEvent.KEYCODE_BUTTON_X},
        {BUTTON_Y, KeyEvent.KEYCODE_BUTTON_Y},
        {BUTTON_L1, KeyEvent.KEYCODE_BUTTON_L1},
        {BUTTON_R1, KeyEvent.KEYCODE_BUTTON_R1},
        {BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_SELECT},
        {BUTTON_START, KeyEvent.KEYCODE_BUTTON_START},
        {BUTTON_L3, KeyEvent.KEYCODE_BUTTON_THUMBL},
        {BUTTON_R3, KeyEvent.KEYCODE_BUTTON_THUMBR}
    };

    private final View surfaceView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean virtualJoystickAdded = false;
    private final boolean[] prevButtons = new boolean[GAMEPAD_BUTTON_MAP.length];
    private final float[] prevAxes = new float[6];
    private int prevHatX = 0;
    private int prevHatY = 0;

    private int forwardedPointerId = -1;
    private long forwardedDownTime;
    private long lastMoveTime = -1;
    private boolean twoFingers;
    private boolean twoFingerTap;
    private int fingerCount;
    private long twoFingerDownTime;
    private final int[] tapPointerIds = new int[2];
    private final float[] tapStartX = new float[2];
    private final float[] tapStartY = new float[2];

    private int mouseButtons;

    MkxpGameInput(View surfaceView) {
        this.surfaceView = surfaceView;
    }

    private boolean isSdlReady() {
        return !SDLActivity.mBrokenLibraries && SDLActivity.mCurrentNativeState != null;
    }

    @Override
    public void onKey(Binding binding, boolean pressed) {
        if (!isSdlReady() || binding == null) return;

        // Mouse buttons also act as Enter / Escape for games that read only keys
        if (binding == Binding.MOUSE_LEFT_BUTTON) {
            sendNativeMouseButton(MotionEvent.BUTTON_PRIMARY, pressed);
            sendNativeKey(KeyEvent.KEYCODE_ENTER, pressed);
            return;
        }
        if (binding == Binding.MOUSE_RIGHT_BUTTON) {
            sendNativeMouseButton(MotionEvent.BUTTON_SECONDARY, pressed);
            sendNativeKey(KeyEvent.KEYCODE_ESCAPE, pressed);
            return;
        }
        if (binding == Binding.MOUSE_MIDDLE_BUTTON) {
            sendNativeMouseButton(MotionEvent.BUTTON_TERTIARY, pressed);
            return;
        }

        int keyCode = toAndroidKeyCode(binding);
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) return;
        sendNativeKey(keyCode, pressed);
    }

    /** keys from the on-screen keyboard */
    @Override
    public void sendKey(int keyCode, boolean pressed) {
        if (isSdlReady()) sendNativeKey(keyCode, pressed);
    }

    void sendTapKey(int keyCode) {
        if (!isSdlReady()) return;
        sendNativeKey(keyCode, true);
        handler.postDelayed(() -> sendNativeKey(keyCode, false), 60);
    }

    /** Presses a mouse button where the mouse is, without moving it (mouse-only games). */
    private void sendNativeMouseButton(int button, boolean pressed) {
        int state = pressed ? (mouseButtons | button) : (mouseButtons & ~button);
        if (state == mouseButtons) return;
        mouseButtons = state;
        try {
            SDLActivity.onNativeMouse(state, pressed ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_UP, 0f, 0f, true);
        }
        catch (UnsatisfiedLinkError ignored) {}
    }

    private void sendNativeKey(int keyCode, boolean pressed) {
        try {
            if (pressed) SDLActivity.onNativeKeyDown(keyCode);
            else SDLActivity.onNativeKeyUp(keyCode);
        }
        catch (UnsatisfiedLinkError ignored) {}
    }

    @Override
    public void onGamepadState(GamepadState state) {
        if (!isSdlReady() || state == null) return;

        if (!virtualJoystickAdded) {
            try {
                SDLControllerManager.nativeAddJoystick(
                    VIRTUAL_JOY_ID,
                    "Winlator Virtual Gamepad",
                    "Winlator Virtual Gamepad",
                    0, 0,
                    false,
                    0x7FFF,
                    6,
                    0x3F,
                    1,
                    0
                );
                virtualJoystickAdded = true;
            }
            catch (UnsatisfiedLinkError e) {
                return;
            }
        }

        for (int i = 0; i < GAMEPAD_BUTTON_MAP.length; i++) {
            boolean pressed = state.isPressed(GAMEPAD_BUTTON_MAP[i][0]);
            if (pressed != prevButtons[i]) {
                prevButtons[i] = pressed;
                int keyCode = GAMEPAD_BUTTON_MAP[i][1];
                if (pressed) SDLControllerManager.onNativePadDown(VIRTUAL_JOY_ID, keyCode);
                else SDLControllerManager.onNativePadUp(VIRTUAL_JOY_ID, keyCode);
            }
        }

        float[] axes = {
            state.thumbLX,
            -state.thumbLY,
            state.thumbRX,
            -state.thumbRY,
            state.triggerL * 2f - 1f,
            state.triggerR * 2f - 1f
        };
        for (int i = 0; i < axes.length; i++) {
            if (Math.abs(axes[i] - prevAxes[i]) > 0.001f) {
                prevAxes[i] = axes[i];
                SDLControllerManager.onNativeJoy(VIRTUAL_JOY_ID, i, axes[i]);
            }
        }

        int hatX = (state.dpad[1] ? 1 : 0) - (state.dpad[3] ? 1 : 0);
        int hatY = (state.dpad[2] ? 1 : 0) - (state.dpad[0] ? 1 : 0);
        if (hatX != prevHatX || hatY != prevHatY) {
            prevHatX = hatX;
            prevHatY = hatY;
            SDLControllerManager.onNativeHat(VIRTUAL_JOY_ID, 0, hatX, hatY);
        }
    }

    @Override
    public void onTouch(MotionEvent event) {
        if (!isSdlReady() || event == null) return;
        int action = event.getActionMasked();
        int index = event.getActionIndex();

        if (handleTwoFingers(event, action, index)) return;

        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                if (forwardedPointerId != -1) return;
                forwardedPointerId = event.getPointerId(index);
                forwardedDownTime = event.getEventTime();
                sendTouch(MotionEvent.ACTION_DOWN, event.getX(index), event.getY(index), event.getPressure(index));
                break;
            case MotionEvent.ACTION_MOVE: {
                int moveIndex = event.findPointerIndex(forwardedPointerId);
                if (moveIndex < 0 || event.getEventTime() == lastMoveTime) return;
                lastMoveTime = event.getEventTime();
                sendTouch(MotionEvent.ACTION_MOVE, event.getX(moveIndex), event.getY(moveIndex), event.getPressure(moveIndex));
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerId(index) != forwardedPointerId) return;
                sendTouch(MotionEvent.ACTION_UP, event.getX(index), event.getY(index), event.getPressure(index));
                forwardedPointerId = -1;
                break;
            case MotionEvent.ACTION_CANCEL:
                if (forwardedPointerId == -1) return;
                sendTouch(MotionEvent.ACTION_UP, event.getX(), event.getY(), 0f);
                forwardedPointerId = -1;
                break;
        }
    }

    private boolean handleTwoFingers(MotionEvent event, int action, int index) {
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                fingerCount = 1;
                return false;
            case MotionEvent.ACTION_POINTER_DOWN:
                fingerCount++;
                if (twoFingers || forwardedPointerId == -1 || fingerCount != 2) return twoFingers;
                int first = event.findPointerIndex(forwardedPointerId);
                float fx = first >= 0 ? event.getX(first) : event.getX(index);
                float fy = first >= 0 ? event.getY(first) : event.getY(index);
                sendTouch(MotionEvent.ACTION_UP, fx, fy, 0f);
                tapPointerIds[0] = forwardedPointerId;
                tapStartX[0] = fx;
                tapStartY[0] = fy;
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
                if (action == MotionEvent.ACTION_UP && twoFingerTap && event.getEventTime() - twoFingerDownTime < TWO_FINGER_TAP_TIME * 2) {
                    sendTapKey(KeyEvent.KEYCODE_ESCAPE);
                }
                return true;
        }
        return false;
    }

    private void sendTouch(int action, float rawX, float rawY, float pressure) {
        int width = surfaceView != null ? surfaceView.getWidth() : 0;
        int height = surfaceView != null ? surfaceView.getHeight() : 0;
        if (width <= 0 || height <= 0) return;

        float nx = Math.max(0f, Math.min(1f, rawX / width));
        float ny = Math.max(0f, Math.min(1f, rawY / height));
        float p = Math.max(0f, Math.min(1f, pressure));
        try {
            SDLActivity.onNativeTouch(VIRTUAL_TOUCH_DEV_ID, 0, action, nx, ny, p);
        }
        catch (UnsatisfiedLinkError ignored) {}
    }

    void destroy() {
        handler.removeCallbacksAndMessages(null);
        if (virtualJoystickAdded) {
            virtualJoystickAdded = false;
            try {
                SDLControllerManager.nativeRemoveJoystick(VIRTUAL_JOY_ID);
            }
            catch (UnsatisfiedLinkError ignored) {}
        }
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
        if (name.startsWith("KP_")) name = "NUMPAD_" + name.substring(3);
        return KeyEvent.keyCodeFromString("KEYCODE_" + name);
    }
}
