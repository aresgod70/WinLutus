package com.winlator.krkr2;

import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import com.winlator.inputcontrols.Binding;
import com.winlator.inputcontrols.ExternalController;
import com.winlator.inputcontrols.GamepadState;
import com.winlator.widget.InputControlsView;

import org.libsdl3.app.SDLActivity;
import org.libsdl3.app.SDLControllerManager;
import org.libsdl3.app.SDLSurface;

/**
 * Translates Winlator's InputControlsView and touchscreen events into SDL3 native input for krkr2:
 * - Keyboard bindings -> SDLActivity.onNativeKeyDown / onNativeKeyUp
 * - Gamepad bindings -> virtual SDL3 GameController (SDLControllerManager)
 * - Direct touch mode -> single-finger SDL3 touch, two-finger tap -> Right Click (VN menu)
 * - Virtual mouse mode -> touchpad-style relative cursor with visible KrkrCursorView,
 *   1-finger tap = Left Click, 1-finger long-press+drag = Left Drag, 2-finger tap = Right Click,
 *   2-finger vertical drag = Mouse Wheel, plus InputControls mouse move/button/scroll bindings
 * - Physical mouse events -> forwarded directly to SDL3's surface mouse handler
 */
class KrkrGameInput implements InputControlsView.InputTarget {
    private static final int VIRTUAL_JOY_ID = 0x57494E4B; // "WINK"
    private static final int VIRTUAL_TOUCH_DEV_ID = 1;
    private static final long TWO_FINGER_TAP_TIME = 400;
    private static final float TWO_FINGER_TAP_SLOP = 40;

    private static final long VM_SINGLE_TAP_MAX_MS = 220;
    private static final long VM_LONG_PRESS_MS = 350;
    private static final long VM_CLICK_RELEASE_MS = 45;
    private static final float VM_CURSOR_ACCELERATION = 1.5f;

    private static final int[][] GAMEPAD_BUTTON_MAP = {
        {ExternalController.IDX_BUTTON_A, KeyEvent.KEYCODE_BUTTON_A},
        {ExternalController.IDX_BUTTON_B, KeyEvent.KEYCODE_BUTTON_B},
        {ExternalController.IDX_BUTTON_X, KeyEvent.KEYCODE_BUTTON_X},
        {ExternalController.IDX_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_Y},
        {ExternalController.IDX_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_L1},
        {ExternalController.IDX_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_R1},
        {ExternalController.IDX_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_SELECT},
        {ExternalController.IDX_BUTTON_START, KeyEvent.KEYCODE_BUTTON_START},
        {ExternalController.IDX_BUTTON_L3, KeyEvent.KEYCODE_BUTTON_THUMBL},
        {ExternalController.IDX_BUTTON_R3, KeyEvent.KEYCODE_BUTTON_THUMBR}
    };

    private final SDLSurface surfaceView;
    private final KrkrCursorView cursorView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final float tapSlopPx;
    private final float moveDeadzonePx;
    private final float twoFingerSlopPx;
    private final float accelThresholdPx;
    private final float scrollStepPx;

    private boolean touchInputEnabled = true;
    private boolean virtualMouseEnabled = false;
    private boolean virtualJoystickAdded = false;
    private final boolean[] prevButtons = new boolean[GAMEPAD_BUTTON_MAP.length];
    private final float[] prevAxes = new float[6];
    private int prevHatX = 0;
    private int prevHatY = 0;

    // Direct touch mode state
    private int forwardedPointerId = -1;
    private long forwardedDownTime;
    private long lastMoveTime = -1;
    private boolean twoFingers;
    private boolean twoFingerTap;
    private int fingerCount;
    private long twoFingerDownTime;
    private float tapX, tapY;
    private final int[] tapPointerIds = new int[2];
    private final float[] tapStartX = new float[2];
    private final float[] tapStartY = new float[2];

    // Virtual mouse state (coordinates in surfaceView pixels)
    private float cursorX = -1f;
    private float cursorY = -1f;
    private int mouseButtonState = 0;
    private Runnable pendingLeftRelease;
    private Runnable pendingRightRelease;
    private Runnable pendingMiddleRelease;

    // Virtual mouse touch gesture state
    private int vmPrimaryId = -1;
    private float vmPrimaryStartX, vmPrimaryStartY;
    private float vmPrimaryLastX, vmPrimaryLastY;
    private long vmPrimaryDownTime;
    private boolean vmCursorMoving;
    private boolean vmMoved;
    private boolean vmLongPressHolding;
    private Runnable vmLongPressRunnable;
    private boolean vmTwoFingerMode;
    private boolean vmTwoFingerTap;
    private boolean vmScrolling;
    private int vmSecondId = -1;
    private float vmSecondStartX, vmSecondStartY;
    private float vmSecondLastX, vmSecondLastY;
    private long vmTwoFingerDownTime;
    private float vmScrollAccumY;
    private long vmLastMoveTime = -1;

    KrkrGameInput(SDLSurface surfaceView, KrkrCursorView cursorView) {
        this.surfaceView = surfaceView;
        this.cursorView = cursorView;
        float density = surfaceView != null ? surfaceView.getResources().getDisplayMetrics().density : 2f;
        this.tapSlopPx = 14f * density;
        this.moveDeadzonePx = 3f * density;
        this.twoFingerSlopPx = 22f * density;
        this.accelThresholdPx = 6f * density;
        this.scrollStepPx = 36f * density;
    }

    static boolean isMouseEvent(MotionEvent event) {
        return event != null && (
            event.isFromSource(InputDevice.SOURCE_MOUSE) ||
            (event.getPointerCount() > 0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE)
        );
    }

    void setTouchInputEnabled(boolean enabled) {
        this.touchInputEnabled = enabled;
    }

    void setVirtualMouseEnabled(boolean enabled) {
        if (this.virtualMouseEnabled == enabled) {
            updateCursorViewVisibility();
            return;
        }
        cancelVirtualMouseGestures();
        if (!enabled) {
            releaseAllMouseButtons();
        }
        this.virtualMouseEnabled = enabled;
        updateCursorViewVisibility();
        if (enabled) {
            if (ensureCursorInitialized()) {
                syncCursorToView();
                sendMouseHover(cursorX, cursorY);
            }
        }
    }

    void onSurfaceResized(int width, int height) {
        if (width <= 0 || height <= 0) return;
        if (cursorView != null && surfaceView != null) {
            cursorView.setSurfaceOffset(surfaceView.getLeft(), surfaceView.getTop());
        }
        if (cursorX < 0f || cursorY < 0f) {
            cursorX = width * 0.5f;
            cursorY = height * 0.5f;
        }
        else {
            cursorX = clamp(cursorX, 0f, Math.max(0f, width - 1f));
            cursorY = clamp(cursorY, 0f, Math.max(0f, height - 1f));
        }
        if (virtualMouseEnabled) {
            updateCursorViewVisibility();
            syncCursorToView();
            sendMouseHover(cursorX, cursorY);
        }
    }

    private void updateCursorViewVisibility() {
        if (cursorView != null) {
            cursorView.setVisibility(virtualMouseEnabled ? View.VISIBLE : View.GONE);
        }
    }

    private boolean ensureCursorInitialized() {
        int width = surfaceView != null ? surfaceView.getWidth() : 0;
        int height = surfaceView != null ? surfaceView.getHeight() : 0;
        if (width <= 0 || height <= 0) return false;
        if (cursorView != null) {
            cursorView.setSurfaceOffset(surfaceView.getLeft(), surfaceView.getTop());
        }
        if (cursorX < 0f || cursorY < 0f) {
            cursorX = width * 0.5f;
            cursorY = height * 0.5f;
        }
        else {
            cursorX = clamp(cursorX, 0f, Math.max(0f, width - 1f));
            cursorY = clamp(cursorY, 0f, Math.max(0f, height - 1f));
        }
        return true;
    }

    private void syncCursorToView() {
        if (cursorView != null && virtualMouseEnabled) {
            boolean primaryDown = (mouseButtonState & MotionEvent.BUTTON_PRIMARY) != 0;
            cursorView.setCursorState(cursorX, cursorY, primaryDown);
        }
    }

    private boolean isSdlReady() {
        return !SDLActivity.mBrokenLibraries && SDLActivity.mCurrentNativeState != null;
    }

    @Override
    public void onKey(Binding binding, boolean pressed) {
        if (!isSdlReady() || binding == null) return;

        if (virtualMouseEnabled) {
            if (binding == Binding.MOUSE_LEFT_BUTTON) {
                if (ensureCursorInitialized()) {
                    if (pressed) pressMouseButton(MotionEvent.BUTTON_PRIMARY, cursorX, cursorY);
                    else releaseMouseButton(MotionEvent.BUTTON_PRIMARY, cursorX, cursorY);
                }
                return;
            }
            if (binding == Binding.MOUSE_RIGHT_BUTTON) {
                if (ensureCursorInitialized()) {
                    if (pressed) pressMouseButton(MotionEvent.BUTTON_SECONDARY, cursorX, cursorY);
                    else releaseMouseButton(MotionEvent.BUTTON_SECONDARY, cursorX, cursorY);
                }
                return;
            }
            if (binding == Binding.MOUSE_MIDDLE_BUTTON) {
                if (ensureCursorInitialized()) {
                    if (pressed) pressMouseButton(MotionEvent.BUTTON_TERTIARY, cursorX, cursorY);
                    else releaseMouseButton(MotionEvent.BUTTON_TERTIARY, cursorX, cursorY);
                }
                return;
            }
            if (binding == Binding.MOUSE_SCROLL_UP) {
                if (pressed && ensureCursorInitialized()) {
                    sendMouseHover(cursorX, cursorY);
                    sendMouseScroll(1f);
                }
                return;
            }
            if (binding == Binding.MOUSE_SCROLL_DOWN) {
                if (pressed && ensureCursorInitialized()) {
                    sendMouseHover(cursorX, cursorY);
                    sendMouseScroll(-1f);
                }
                return;
            }
        }
        else {
            if (binding == Binding.MOUSE_LEFT_BUTTON) {
                sendNativeKey(KeyEvent.KEYCODE_ENTER, pressed);
                return;
            }
            if (binding == Binding.MOUSE_RIGHT_BUTTON) {
                sendNativeKey(KeyEvent.KEYCODE_ESCAPE, pressed);
                return;
            }
        }

        int keyCode = toAndroidKeyCode(binding);
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) return;
        sendNativeKey(keyCode, pressed);
    }

    @Override
    public void onMouseMove(float dx, float dy) {
        if (!virtualMouseEnabled || (dx == 0f && dy == 0f)) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            moveCursorBy(dx, dy);
        }
        else {
            handler.post(() -> moveCursorBy(dx, dy));
        }
    }

    void sendTapKey(int keyCode) {
        if (!isSdlReady()) return;
        sendNativeKey(keyCode, true);
        handler.postDelayed(() -> sendNativeKey(keyCode, false), 60);
    }

    private void moveCursorBy(float dx, float dy) {
        if (!virtualMouseEnabled || !ensureCursorInitialized()) return;
        int width = surfaceView.getWidth();
        int height = surfaceView.getHeight();
        cursorX = clamp(cursorX + dx, 0f, Math.max(0f, width - 1f));
        cursorY = clamp(cursorY + dy, 0f, Math.max(0f, height - 1f));
        syncCursorToView();
        sendMouseHover(cursorX, cursorY);
    }

    private void sendMouseHover(float x, float y) {
        if (!isSdlReady()) return;
        try {
            SDLActivity.onNativeMouse(mouseButtonState, MotionEvent.ACTION_HOVER_MOVE, x, y, false);
        }
        catch (UnsatisfiedLinkError ignored) {}
    }

    private void sendMouseScroll(float verticalDelta) {
        if (!isSdlReady() || verticalDelta == 0f) return;
        try {
            SDLActivity.onNativeMouse(0, MotionEvent.ACTION_SCROLL, 0f, verticalDelta, false);
        }
        catch (UnsatisfiedLinkError ignored) {}
    }

    private void pressMouseButton(int button, float x, float y) {
        if (!isSdlReady()) return;
        cancelPendingRelease(button);
        // Ensure a fresh press transition if the button was still marked down
        if ((mouseButtonState & button) != 0) {
            releaseMouseButton(button, x, y);
        }
        mouseButtonState |= button;
        syncCursorToView();
        try {
            SDLActivity.onNativeMouse(mouseButtonState, MotionEvent.ACTION_DOWN, x, y, false);
        }
        catch (UnsatisfiedLinkError ignored) {}
    }

    private void releaseMouseButton(int button, float x, float y) {
        cancelPendingRelease(button);
        if ((mouseButtonState & button) == 0) return;
        mouseButtonState &= ~button;
        syncCursorToView();
        if (!isSdlReady()) return;
        try {
            SDLActivity.onNativeMouse(mouseButtonState, MotionEvent.ACTION_UP, x, y, false);
        }
        catch (UnsatisfiedLinkError ignored) {}
    }

    private void clickMouseButton(int button, float x, float y) {
        if (!isSdlReady()) return;
        pressMouseButton(button, x, y);
        Runnable releaseTask = () -> {
            clearPendingReleaseRef(button);
            releaseMouseButton(button, x, y);
        };
        setPendingRelease(button, releaseTask);
        handler.postDelayed(releaseTask, VM_CLICK_RELEASE_MS);
    }

    private void releaseAllMouseButtons() {
        float x = cursorX >= 0f ? cursorX : 0f;
        float y = cursorY >= 0f ? cursorY : 0f;
        releaseMouseButton(MotionEvent.BUTTON_PRIMARY, x, y);
        releaseMouseButton(MotionEvent.BUTTON_SECONDARY, x, y);
        releaseMouseButton(MotionEvent.BUTTON_TERTIARY, x, y);
    }

    private void cancelPendingRelease(int button) {
        Runnable r = getPendingRelease(button);
        if (r != null) {
            handler.removeCallbacks(r);
            clearPendingReleaseRef(button);
        }
    }

    private Runnable getPendingRelease(int button) {
        if (button == MotionEvent.BUTTON_PRIMARY) return pendingLeftRelease;
        if (button == MotionEvent.BUTTON_SECONDARY) return pendingRightRelease;
        if (button == MotionEvent.BUTTON_TERTIARY) return pendingMiddleRelease;
        return null;
    }

    private void setPendingRelease(int button, Runnable r) {
        if (button == MotionEvent.BUTTON_PRIMARY) pendingLeftRelease = r;
        else if (button == MotionEvent.BUTTON_SECONDARY) pendingRightRelease = r;
        else if (button == MotionEvent.BUTTON_TERTIARY) pendingMiddleRelease = r;
    }

    private void clearPendingReleaseRef(int button) {
        if (button == MotionEvent.BUTTON_PRIMARY) pendingLeftRelease = null;
        else if (button == MotionEvent.BUTTON_SECONDARY) pendingRightRelease = null;
        else if (button == MotionEvent.BUTTON_TERTIARY) pendingMiddleRelease = null;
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
                    0x7FFF,
                    6,
                    0x3F,
                    1,
                    false,
                    false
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
        if (!touchInputEnabled) return;
        if (isMouseEvent(event) && surfaceView != null) {
            surfaceView.onTouch(surfaceView, event);
            return;
        }

        if (virtualMouseEnabled) {
            handleVirtualMouseTouch(event);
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

    private void handleVirtualMouseTouch(MotionEvent event) {
        if (!ensureCursorInitialized()) return;

        int action = event.getActionMasked();
        int index = event.getActionIndex();

        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (vmPrimaryId == -1 && !vmTwoFingerMode) {
                    cancelLongPress();
                    if (vmLongPressHolding) {
                        vmLongPressHolding = false;
                        releaseMouseButton(MotionEvent.BUTTON_PRIMARY, cursorX, cursorY);
                    }
                    vmPrimaryId = event.getPointerId(index);
                    vmPrimaryStartX = vmPrimaryLastX = event.getX(index);
                    vmPrimaryStartY = vmPrimaryLastY = event.getY(index);
                    vmPrimaryDownTime = event.getEventTime();
                    vmCursorMoving = false;
                    vmMoved = false;
                    vmTwoFingerMode = false;
                    vmTwoFingerTap = false;
                    vmScrolling = false;
                    vmSecondId = -1;
                    vmScrollAccumY = 0f;
                    syncCursorToView();
                    if ((mouseButtonState & MotionEvent.BUTTON_PRIMARY) == 0) {
                        scheduleLongPress();
                    }
                }
                else if (!vmTwoFingerMode && vmPrimaryId != -1 && vmSecondId == -1) {
                    cancelLongPress();
                    if (vmLongPressHolding) {
                        vmLongPressHolding = false;
                        releaseMouseButton(MotionEvent.BUTTON_PRIMARY, cursorX, cursorY);
                    }
                    int pIdx = event.findPointerIndex(vmPrimaryId);
                    if (pIdx >= 0) {
                        vmPrimaryLastX = event.getX(pIdx);
                        vmPrimaryLastY = event.getY(pIdx);
                    }
                    vmTwoFingerMode = true;
                    vmSecondId = event.getPointerId(index);
                    vmSecondStartX = vmSecondLastX = event.getX(index);
                    vmSecondStartY = vmSecondLastY = event.getY(index);
                    vmTwoFingerTap = !vmMoved && (event.getEventTime() - vmPrimaryDownTime) < TWO_FINGER_TAP_TIME;
                    vmTwoFingerDownTime = vmPrimaryDownTime;
                    vmScrolling = false;
                    vmScrollAccumY = 0f;
                }
                else {
                    vmTwoFingerTap = false;
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (event.getEventTime() == vmLastMoveTime) return;
                vmLastMoveTime = event.getEventTime();

                if (vmTwoFingerMode) {
                    int pIdx = event.findPointerIndex(vmPrimaryId);
                    int sIdx = event.findPointerIndex(vmSecondId);
                    if (pIdx >= 0 && sIdx >= 0) {
                        float px = event.getX(pIdx);
                        float py = event.getY(pIdx);
                        float sx = event.getX(sIdx);
                        float sy = event.getY(sIdx);

                        if (vmTwoFingerTap && (
                            Math.hypot(px - vmPrimaryStartX, py - vmPrimaryStartY) > twoFingerSlopPx ||
                            Math.hypot(sx - vmSecondStartX, sy - vmSecondStartY) > twoFingerSlopPx
                        )) {
                            vmTwoFingerTap = false;
                        }

                        float avgDy = ((py - vmPrimaryLastY) + (sy - vmSecondLastY)) * 0.5f;
                        vmPrimaryLastX = px;
                        vmPrimaryLastY = py;
                        vmSecondLastX = sx;
                        vmSecondLastY = sy;

                        vmScrollAccumY += avgDy;
                        while (Math.abs(vmScrollAccumY) >= scrollStepPx) {
                            vmScrolling = true;
                            vmTwoFingerTap = false;
                            float step = vmScrollAccumY > 0f ? 1f : -1f;
                            sendMouseHover(cursorX, cursorY);
                            sendMouseScroll(step);
                            vmScrollAccumY -= step * scrollStepPx;
                        }
                    }
                }
                else if (vmPrimaryId != -1) {
                    int pIdx = event.findPointerIndex(vmPrimaryId);
                    if (pIdx >= 0) {
                        float x = event.getX(pIdx);
                        float y = event.getY(pIdx);
                        float dist = (float) Math.hypot(x - vmPrimaryStartX, y - vmPrimaryStartY);

                        if (!vmMoved && dist > tapSlopPx) {
                            vmMoved = true;
                            cancelLongPress();
                        }

                        if (!vmCursorMoving) {
                            if (dist > moveDeadzonePx || vmLongPressHolding) {
                                vmCursorMoving = true;
                                vmPrimaryLastX = x;
                                vmPrimaryLastY = y;
                            }
                        }
                        else {
                            float dx = x - vmPrimaryLastX;
                            float dy = y - vmPrimaryLastY;
                            vmPrimaryLastX = x;
                            vmPrimaryLastY = y;
                            if (Math.abs(dx) > accelThresholdPx) dx *= VM_CURSOR_ACCELERATION;
                            if (Math.abs(dy) > accelThresholdPx) dy *= VM_CURSOR_ACCELERATION;
                            if (dx != 0f || dy != 0f) {
                                moveCursorBy(dx, dy);
                            }
                        }
                    }
                }
                break;
            }
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP: {
                int liftedId = event.getPointerId(index);
                if (vmTwoFingerMode) {
                    if (liftedId == vmPrimaryId) vmPrimaryId = -1;
                    else if (liftedId == vmSecondId) vmSecondId = -1;
                    if (action == MotionEvent.ACTION_UP || (vmPrimaryId == -1 && vmSecondId == -1)) {
                        if (vmTwoFingerTap && !vmScrolling && (event.getEventTime() - vmTwoFingerDownTime) < TWO_FINGER_TAP_TIME * 2) {
                            clickMouseButton(MotionEvent.BUTTON_SECONDARY, cursorX, cursorY);
                        }
                        vmTwoFingerMode = false;
                        vmTwoFingerTap = false;
                        vmScrolling = false;
                        vmPrimaryId = -1;
                        vmSecondId = -1;
                    }
                }
                else if (liftedId == vmPrimaryId || action == MotionEvent.ACTION_UP) {
                    cancelLongPress();
                    if (vmLongPressHolding) {
                        vmLongPressHolding = false;
                        releaseMouseButton(MotionEvent.BUTTON_PRIMARY, cursorX, cursorY);
                    }
                    else if (vmPrimaryId != -1 && !vmMoved &&
                             (mouseButtonState & MotionEvent.BUTTON_PRIMARY) == 0 &&
                             (event.getEventTime() - vmPrimaryDownTime) < VM_SINGLE_TAP_MAX_MS) {
                        clickMouseButton(MotionEvent.BUTTON_PRIMARY, cursorX, cursorY);
                    }
                    vmPrimaryId = -1;
                }
                break;
            }
            case MotionEvent.ACTION_CANCEL: {
                cancelVirtualMouseGestures();
                break;
            }
        }
    }

    private void scheduleLongPress() {
        cancelLongPress();
        vmLongPressRunnable = () -> {
            vmLongPressRunnable = null;
            if (!virtualMouseEnabled || vmPrimaryId == -1 || vmTwoFingerMode || vmMoved) return;
            if (!ensureCursorInitialized()) return;
            vmLongPressHolding = true;
            vmCursorMoving = true;
            pressMouseButton(MotionEvent.BUTTON_PRIMARY, cursorX, cursorY);
        };
        handler.postDelayed(vmLongPressRunnable, VM_LONG_PRESS_MS);
    }

    private void cancelLongPress() {
        if (vmLongPressRunnable != null) {
            handler.removeCallbacks(vmLongPressRunnable);
            vmLongPressRunnable = null;
        }
    }

    private void cancelVirtualMouseGestures() {
        cancelLongPress();
        if (vmLongPressHolding) {
            vmLongPressHolding = false;
            releaseMouseButton(MotionEvent.BUTTON_PRIMARY, cursorX >= 0f ? cursorX : 0f, cursorY >= 0f ? cursorY : 0f);
        }
        vmPrimaryId = -1;
        vmSecondId = -1;
        vmTwoFingerMode = false;
        vmTwoFingerTap = false;
        vmScrolling = false;
        vmCursorMoving = false;
        vmMoved = false;
        vmScrollAccumY = 0f;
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
                tapX = fx;
                tapY = fy;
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
                    clickMouseButton(MotionEvent.BUTTON_SECONDARY, tapX, tapY);
                }
                return true;
        }
        return false;
    }

    private void sendTouch(int action, float rawX, float rawY, float pressure) {
        int width = surfaceView != null ? surfaceView.getWidth() : 0;
        int height = surfaceView != null ? surfaceView.getHeight() : 0;
        if (width <= 0 || height <= 0) return;

        float nx = clamp(rawX / width, 0f, 1f);
        float ny = clamp(rawY / height, 0f, 1f);
        float p = clamp(pressure, 0f, 1f);
        try {
            SDLActivity.onNativeTouch(VIRTUAL_TOUCH_DEV_ID, 0, action, nx, ny, p);
        }
        catch (UnsatisfiedLinkError ignored) {}
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    void destroy() {
        cancelVirtualMouseGestures();
        releaseAllMouseButtons();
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
