package com.winlator.runtime.controls;

import android.view.KeyEvent;
import android.view.MotionEvent;

import java.util.ArrayList;
import java.util.HashSet;

/**
 * Base for an engine's input bridge. The engine only has to send a key and the
 * virtual gamepad; this class turns the controls' bindings into those.
 */
public abstract class GameInputTarget implements InputControlsView.InputTarget {
    /** standard gamepad buttons, same order as GamepadState / ExternalController.IDX_BUTTON_* */
    public static final int BUTTON_A = 0, BUTTON_B = 1, BUTTON_X = 2, BUTTON_Y = 3, BUTTON_L1 = 4, BUTTON_R1 = 5,
        BUTTON_SELECT = 6, BUTTON_START = 7, BUTTON_L3 = 8, BUTTON_R3 = 9, BUTTON_L2 = 10, BUTTON_R2 = 11;
    public static final int BUTTON_COUNT = 12;

    private final boolean[] prevButtons = new boolean[BUTTON_COUNT];
    private final float[] prevAxes = new float[6];
    private final HashSet<Integer> pressedKeys = new HashSet<>();
    private int prevHatX, prevHatY;
    private boolean gamepadConnected;

    /** an Android KeyEvent keycode */
    public abstract void sendKey(int keyCode, boolean pressed);

    /** called once before the first gamepad event */
    protected void connectGamepad() {}

    protected void disconnectGamepad() {}

    /** button: BUTTON_* */
    protected void sendGamepadButton(int button, boolean pressed) {}

    /** axis 0..3 = left x, left y, right x, right y in -1..1 (y down is +1); 4, 5 = triggers 0..1 */
    protected void sendGamepadAxis(int axis, float value) {}

    /** D-pad as a hat: x -1 left .. 1 right, y -1 up .. 1 down */
    protected void sendGamepadHat(int x, int y) {}

    /** the key a mouse button binding sends; engines without a pointer for the controls use these */
    protected int keyForMouseButton(Binding.MouseButton button) {
        switch (button) {
            case LEFT:
                return KeyEvent.KEYCODE_ENTER;
            case RIGHT:
                return KeyEvent.KEYCODE_ESCAPE;
            case SCROLL_UP:
                return KeyEvent.KEYCODE_PAGE_UP;
            case SCROLL_DOWN:
                return KeyEvent.KEYCODE_PAGE_DOWN;
            default:
                return KeyEvent.KEYCODE_UNKNOWN;
        }
    }

    @Override
    public void onKey(Binding binding, boolean pressed) {
        if (binding == null || binding == Binding.NONE) return;
        int keyCode;
        Binding.MouseButton mouseButton = binding.getMouseButton();
        if (mouseButton != null) keyCode = keyForMouseButton(mouseButton);
        else keyCode = binding.keyCode;
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) return;
        if (pressed) {
            if (!pressedKeys.add(keyCode)) return;
        }
        else {
            if (!pressedKeys.remove(keyCode)) return;
        }
        sendKey(keyCode, pressed);
    }

    /** a short press, for menu actions */
    public void tapKey(int keyCode) {
        sendKey(keyCode, true);
        sendKey(keyCode, false);
    }

    @Override
    public void onGamepadState(GamepadState state) {
        if (state == null) return;
        if (!gamepadConnected) {
            gamepadConnected = true;
            connectGamepad();
        }

        for (int i = 0; i < BUTTON_COUNT; i++) {
            boolean pressed = state.isPressed(i);
            if (pressed != prevButtons[i]) {
                prevButtons[i] = pressed;
                sendGamepadButton(i, pressed);
            }
        }

        // GamepadState has y up = +1; engines expect y down = +1
        float[] axes = {state.thumbLX, -state.thumbLY, state.thumbRX, -state.thumbRY,
                        Math.max(state.triggerL, state.isPressed(BUTTON_L2) ? 1f : 0f),
                        Math.max(state.triggerR, state.isPressed(BUTTON_R2) ? 1f : 0f)};
        for (int i = 0; i < axes.length; i++) {
            if (Math.abs(axes[i] - prevAxes[i]) > 0.001f) {
                prevAxes[i] = axes[i];
                sendGamepadAxis(i, axes[i]);
            }
        }

        int hatX = (state.dpad[1] ? 1 : 0) - (state.dpad[3] ? 1 : 0);
        int hatY = (state.dpad[2] ? 1 : 0) - (state.dpad[0] ? 1 : 0);
        if (hatX != prevHatX || hatY != prevHatY) {
            prevHatX = hatX;
            prevHatY = hatY;
            sendGamepadHat(hatX, hatY);
        }
    }

    /** touches that start on a control and add a finger off the controls: dropped */
    @Override
    public void onTouch(MotionEvent event) {}

    public void release() {
        for (int keyCode : new ArrayList<>(pressedKeys)) {
            sendKey(keyCode, false);
        }
        pressedKeys.clear();
        if (gamepadConnected) {
            gamepadConnected = false;
            disconnectGamepad();
        }
    }
}
