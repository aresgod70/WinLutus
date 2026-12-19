package com.winlator.runtime.controls;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.PointF;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.util.Log;
import android.util.SparseBooleanArray;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;


import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;

public class InputControlsView extends View {
    public static final float DEFAULT_OVERLAY_OPACITY = 0.4f;
    public static final byte MAX_TAP_TRAVEL_DISTANCE = 10;
    public static final short MAX_TAP_MILLISECONDS = 200;
    public static final float CURSOR_ACCELERATION = 1.5f;
    public static final byte CURSOR_ACCELERATION_THRESHOLD = 6;
    private static final int LONG_PRESS_MILLISECONDS = 500;
    private boolean editMode = false;
    /** element positions are absolute: lay them out again after a size change */
    private boolean relayoutElements = false;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private ColorFilter lightColorFilter;
    private ColorFilter darkColorFilter;
    private boolean readyToDraw = false;
    private boolean moveElement = false;
    private int snappingSize;
    private float startX;
    private float startY;
    private float offsetX;
    private float offsetY;
    private ControlElement selectedElement;
    private ControlsProfile profile;
    private final SparseBooleanArray controlPointers = new SparseBooleanArray(); // pointers that started on a control
    private float overlayOpacity = DEFAULT_OVERLAY_OPACITY;
    private InputTarget inputTarget;
    private EditListener editListener;
    private Runnable translateActionCallback;
    private Runnable pauseActionCallback;
    private boolean hapticFeedback = false;
    private boolean elementMoved = false;
    private final Runnable longPressAction = () -> {
        if (editMode && editListener != null && !elementMoved && selectedElement == null) {
            editListener.onAddRequested((int)Mathf.roundTo(startX, snappingSize), (int)Mathf.roundTo(startY, snappingSize));
        }
    };

    /** the editor UI: what a tap, a long press or a drag in edit mode should do */
    public interface EditListener {
        /** a long press on an empty spot */
        void onAddRequested(int x, int y);

        /** a tap on a control (without moving it) */
        void onElementTapped(ControlElement element);

        /** a control is about to be moved: take an undo snapshot */
        void onBeforeChange();
    }

    public void setEditListener(EditListener editListener) {
        this.editListener = editListener;
    }

    public void setTranslateActionCallback(Runnable translateActionCallback) {
        this.translateActionCallback = translateActionCallback;
    }

    /** "Action: Pause" buttons; does nothing in runtimes that can't pause */
    public void setPauseActionCallback(Runnable pauseActionCallback) {
        this.pauseActionCallback = pauseActionCallback;
    }

    public void setHapticFeedback(boolean hapticFeedback) {
        this.hapticFeedback = hapticFeedback;
    }

    private boolean forceFourWayDpad = false;

    /** D-pads send one direction at a time, whatever the profile says (runtime setting) */
    public void setForceFourWayDpad(boolean forceFourWayDpad) {
        this.forceFourWayDpad = forceFourWayDpad;
    }

    public boolean isForceFourWayDpad() {
        return forceFourWayDpad;
    }
    public interface InputTarget {
        /** a keyboard or mouse button binding was pressed or released */
        void onKey(Binding binding, boolean pressed);

        /** the virtual gamepad changed */
        void onGamepadState(GamepadState state);

        /** a touch that did not land on a control */
        void onTouch(MotionEvent event);

        /** relative mouse movement from MOUSE_MOVE_* bindings */
        default void onMouseMove(float dx, float dy) {}
    }

    public void setInputTarget(InputTarget inputTarget) {
        this.inputTarget = inputTarget;
    }

    public InputTarget getInputTarget() {
        return inputTarget;
    }
    private final Bitmap[] icons = new Bitmap[18];
    private Timer mouseMoveTimer;
    private final PointF mouseMoveOffset = new PointF();
    private boolean showTouchscreenControls = true;

    public InputControlsView(Context context) {
        super(context);
        setClickable(true);
        // the game view must keep the key focus
        setFocusable(false);
        setFocusableInTouchMode(false);
        setBackgroundColor(0x00000000);
        setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    public void setEditMode(boolean editMode) {
        this.editMode = editMode;
    }

    public boolean isEditMode() {
        return editMode;
    }

    public void setOverlayOpacity(float overlayOpacity) {
        this.overlayOpacity = overlayOpacity;
    }

    public float getOverlayOpacity() {
        return overlayOpacity;
    }

    public int getSnappingSize() {
        return snappingSize;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (oldw != 0 && oldh != 0 && (w != oldw || h != oldh)) relayoutElements = true;
    }

    @Override
    protected synchronized void onDraw(Canvas canvas) {
        int width = getWidth();
        int height = getHeight();

        if (width == 0 || height == 0) {
            readyToDraw = false;
            return;
        }

        snappingSize = width / 100;
        readyToDraw = true;

        if (editMode) {
            drawGrid(canvas);
        }

        if (profile != null) {
            // e.g. the first draw happened in portrait, before the game's landscape
            // orientation applied: the bottom controls were then placed off screen
            if (!profile.isElementsLoaded() || (relayoutElements && !editMode)) {
                profile.loadElements(this);
                // WLDIAG (temporary)
                Log.i("WLDIAG", "controls layout: " + width + "x" + height + " elements=" + profile.getElements().size()
                    + " show=" + showTouchscreenControls + " relayout=" + relayoutElements);
            }
            relayoutElements = false;
            List<ControlElement> elements = profile.getElements();
            if (showTouchscreenControls) for (ControlElement element : elements) element.draw(canvas);
        }

        super.onDraw(canvas);
    }

    private void drawGrid(Canvas canvas) {
        paint.setStyle(Paint.Style.FILL);
        paint.setStrokeWidth(snappingSize * 0.0625f);
        // dim the game and draw the grid over it, the game stays visible while editing
        canvas.drawColor(0x66000000);

        paint.setAntiAlias(false);
        paint.setColor(0x66ffffff);

        int width = getMaxWidth();
        int height = getMaxHeight();

        for (int i = 0; i < width; i += snappingSize) {
            canvas.drawLine(i, 0, i, height, paint);
            canvas.drawLine(0, i, width, i, paint);
        }

        float cx = Mathf.roundTo(width * 0.5f, snappingSize);
        float cy = Mathf.roundTo(height * 0.5f, snappingSize);
        paint.setColor(0xaaffffff);

        for (int i = 0; i < width; i += snappingSize * 2) {
            canvas.drawLine(cx, i, cx, i + snappingSize, paint);
            canvas.drawLine(i, cy, i + snappingSize, cy, paint);
        }

        paint.setAntiAlias(true);
    }

    /** a new button at (x, y), returned so the editor can open its settings */
    public synchronized ControlElement addElement(int x, int y) {
        if (profile == null) return null;
        ControlElement element = new ControlElement(this);
        element.setType(ControlElement.Type.BUTTON);
        element.setShape(ControlElement.Shape.CIRCLE);
        element.setBindingAt(0, Binding.KEY_ENTER);
        element.setX(x);
        element.setY(y);
        profile.addElement(element);
        invalidate();
        return element;
    }

    public synchronized ControlElement duplicateElement(ControlElement source) {
        if (profile == null || source == null) return null;
        org.json.JSONArray array = new org.json.JSONArray();
        array.put(source.toJSONObject());
        ControlsProfile copy = new ControlsProfile(getContext(), -1);
        copy.loadElements(this, array);
        if (copy.getElements().isEmpty()) return null;
        ControlElement element = copy.getElements().get(0);
        element.setX(source.getX() + snappingSize * 4);
        element.setY(source.getY() + snappingSize * 4);
        profile.addElement(element);
        invalidate();
        return element;
    }

    public synchronized void removeElement(ControlElement element) {
        if (profile == null || element == null) return;
        profile.removeElement(element);
        if (selectedElement == element) selectedElement = null;
        invalidate();
    }

    public void selectNone() {
        deselectAllElements();
        invalidate();
    }

    public ControlElement getSelectedElement() {
        return selectedElement;
    }

    private synchronized void deselectAllElements() {
        selectedElement = null;
        if (profile != null) {
            for (ControlElement element : profile.getElements()) element.setSelected(false);
        }
    }

    private void selectElement(ControlElement element) {
        deselectAllElements();
        if (element != null) {
            selectedElement = element;
            selectedElement.setSelected(true);
        }
        invalidate();
    }

    public synchronized ControlsProfile getProfile() {
        return profile;
    }

    public synchronized void setProfile(ControlsProfile profile) {
        if (profile != null) {
            this.profile = profile;
            deselectAllElements();
        }
        else this.profile = null;
    }

    public boolean isShowTouchscreenControls() {
        return showTouchscreenControls;
    }

    public void setShowTouchscreenControls(boolean showTouchscreenControls) {
        this.showTouchscreenControls = showTouchscreenControls;
    }

    private synchronized ControlElement intersectElement(float x, float y) {
        if (profile != null) {
            for (ControlElement element : profile.getElements()) {
                if (element.containsPoint(x, y)) return element;
            }
        }
        return null;
    }

    public Paint getPaint() {
        return paint;
    }

    public ColorFilter getLightColorFilter() {
        if (lightColorFilter == null) lightColorFilter = new PorterDuffColorFilter(0xffffffff, PorterDuff.Mode.SRC_IN);
        return lightColorFilter;
    }

    public ColorFilter getDarkColorFilter() {
        if (darkColorFilter == null) darkColorFilter = new PorterDuffColorFilter(0xff000000, PorterDuff.Mode.SRC_IN);
        return darkColorFilter;
    }

    public int getMaxWidth() {
        return (int)Mathf.roundTo(getWidth(), snappingSize);
    }

    public int getMaxHeight() {
        return (int)Mathf.roundTo(getHeight(), snappingSize);
    }

    private void createMouseMoveTimer() {
        if (profile != null && mouseMoveTimer == null) {
            final float cursorSpeed = profile.getCursorSpeed();
            mouseMoveTimer = new Timer();
            mouseMoveTimer.schedule(new TimerTask() {
                @Override
                public void run() {
                    if (inputTarget != null && (mouseMoveOffset.x != 0 || mouseMoveOffset.y != 0)) {
                        inputTarget.onMouseMove(mouseMoveOffset.x * 10f * cursorSpeed, mouseMoveOffset.y * 10f * cursorSpeed);
                    }
                }
            }, 0, 1000 / 60);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (mouseMoveTimer != null) {
            mouseMoveTimer.cancel();
            mouseMoveTimer = null;
        }
    }

    /* hasHatAxes: the D-pad comes as hat axes; otherwise it comes as key events (handled in
     * onKeyEvent) and must not be released here on every stick movement */
    private void processJoystickInput(ExternalController controller, boolean hasHatAxes) {
        ExternalControllerBinding controllerBinding;
        final int[] axes = {MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ, MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y};
        GamepadState state = controller.getGamepadState();
        final float[] values = {state.thumbLX, state.thumbLY, state.thumbRX, state.thumbRY, state.getDPadX(), state.getDPadY()};

        for (byte i = 0; i < axes.length; i++) {
            if (!hasHatAxes && (axes[i] == MotionEvent.AXIS_HAT_X || axes[i] == MotionEvent.AXIS_HAT_Y)) continue;
            if (Math.abs(values[i]) > ControlElement.STICK_DEAD_ZONE) {
                controllerBinding = controller.getControllerBinding(ExternalControllerBinding.getKeyCodeForAxis(axes[i], Mathf.sign(values[i])));
                if (controllerBinding != null) handleInputEvent(controllerBinding.getBinding(), true, values[i]);
            }
            else {
                controllerBinding = controller.getControllerBinding(ExternalControllerBinding.getKeyCodeForAxis(axes[i], (byte) 1));
                if (controllerBinding != null) handleInputEvent(controllerBinding.getBinding(), false, values[i]);
                controllerBinding = controller.getControllerBinding(ExternalControllerBinding.getKeyCodeForAxis(axes[i], (byte)-1));
                if (controllerBinding != null) handleInputEvent(controllerBinding.getBinding(), false, values[i]);
            }
        }
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        return onControllerMotionEvent(event) || super.onGenericMotionEvent(event);
    }

    /* Sticks and triggers of a controller the profile has bindings for. The activity calls this
     * before the gamepad handler, like it does for key events, so all of the controller's input
     * goes through the profile instead of being split between two gamepads. */
    public boolean onControllerMotionEvent(MotionEvent event) {
        if (!editMode && profile != null) {
            ExternalController controller = profile.getController(event.getDeviceId());
            if (controller != null && controller.updateStateFromMotionEvent(event)) {
                GamepadState state = controller.getGamepadState();
                ExternalControllerBinding controllerBinding;
                controllerBinding = controller.getControllerBinding(KeyEvent.KEYCODE_BUTTON_L2);
                if (controllerBinding != null) handleInputEvent(controllerBinding.getBinding(), state.isPressed(ExternalController.IDX_BUTTON_L2));

                controllerBinding = controller.getControllerBinding(KeyEvent.KEYCODE_BUTTON_R2);
                if (controllerBinding != null) handleInputEvent(controllerBinding.getBinding(), state.isPressed(ExternalController.IDX_BUTTON_R2));

                processJoystickInput(controller, ExternalController.hasHatAxes(event));
                return controller.hasMotionBindings() || controller.hasGamepadBindings();
            }
        }
        return false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (editMode && readyToDraw) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    startX = event.getX();
                    startY = event.getY();
                    elementMoved = false;
                    moveElement = false;

                    ControlElement element = intersectElement(startX, startY);
                    if (element != null) {
                        offsetX = startX - element.getX();
                        offsetY = startY - element.getY();
                    }
                    selectElement(element);
                    if (element == null) postDelayed(longPressAction, LONG_PRESS_MILLISECONDS);
                    break;
                }
                case MotionEvent.ACTION_MOVE: {
                    float dx = Math.abs(event.getX() - startX);
                    float dy = Math.abs(event.getY() - startY);
                    if (dx >= MAX_TAP_TRAVEL_DISTANCE || dy >= MAX_TAP_TRAVEL_DISTANCE) {
                        elementMoved = true;
                        removeCallbacks(longPressAction);
                    }

                    if (selectedElement != null && elementMoved) {
                        if (!moveElement) {
                            moveElement = true;
                            if (editListener != null) editListener.onBeforeChange();
                        }
                        selectedElement.setX((int)Mathf.roundTo(event.getX() - offsetX, snappingSize));
                        selectedElement.setY((int)Mathf.roundTo(event.getY() - offsetY, snappingSize));
                        invalidate();
                    }
                    break;
                }
                case MotionEvent.ACTION_UP: {
                    removeCallbacks(longPressAction);
                    if (selectedElement != null && !elementMoved && editListener != null) {
                        editListener.onElementTapped(selectedElement);
                    }
                    invalidate();
                    break;
                }
                case MotionEvent.ACTION_CANCEL:
                    removeCallbacks(longPressAction);
                    break;
            }
            return true;
        }

        if (profile == null) return false;
        {
            int actionIndex = event.getActionIndex();
            int pointerId = event.getPointerId(actionIndex);
            int actionMasked = event.getActionMasked();
            boolean handled = false;

            switch (actionMasked) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_POINTER_DOWN: {
                    float x = event.getX(actionIndex);
                    float y = event.getY(actionIndex);

                    if (showTouchscreenControls) {
                        for (ControlElement element : profile.getElements()) {
                            if (element.handleTouchDown(pointerId, x, y)) handled = true;
                        }
                    }
                    if (handled) {
                        controlPointers.put(pointerId, true);
                        if (hapticFeedback) performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                    }
                    /* a first finger that misses the controls: give the whole gesture to
                     * the game view below, it gets real multi-touch that way */
                    else if (actionMasked == MotionEvent.ACTION_DOWN) return false;
                    else forwardTouch(event);
                    break;
                }
                case MotionEvent.ACTION_MOVE: {
                    for (byte i = 0, count = (byte)event.getPointerCount(); i < count; i++) {
                        float x = event.getX(i);
                        float y = event.getY(i);
                        int movePointerId = event.getPointerId(i);

                        handled = false;
                        for (ControlElement element : profile.getElements()) {
                            if (element.handleTouchMove(movePointerId, x, y)) handled = true;
                        }

                        // a finger that started on the controls and no longer holds anything
                        // (it slid off a button) presses the next button it slides onto
                        if (controlPointers.get(movePointerId)) {
                            if (!isPointerCaptured(movePointerId)) pressSwipeTargetAt(movePointerId, x, y);
                            handled = true;
                        }
                        if (!handled) forwardTouch(event);
                    }
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_POINTER_UP:
                case MotionEvent.ACTION_CANCEL: {
                    float x = event.getX(actionIndex);
                    float y = event.getY(actionIndex);
                    for (ControlElement element : profile.getElements()) if (element.handleTouchUp(pointerId, x, y)) handled = true;
                    // the finger may have slid off its last button, the game never saw it
                    if (controlPointers.get(pointerId)) handled = true;
                    controlPointers.delete(pointerId);
                    if (actionMasked == MotionEvent.ACTION_CANCEL) controlPointers.clear();
                    if (!handled) forwardTouch(event);
                    break;
                }
            }
        }
        return true;
    }

    private void forwardTouch(MotionEvent event) {
        if (inputTarget != null) inputTarget.onTouch(event);
    }

    private boolean isPointerCaptured(int pointerId) {
        for (ControlElement element : profile.getElements()) {
            if (element.isCapturing(pointerId)) return true;
        }
        return false;
    }

    private void pressSwipeTargetAt(int pointerId, float x, float y) {
        List<ControlElement> elements = profile.getElements();
        for (int i = elements.size() - 1; i >= 0; i--) {
            ControlElement element = elements.get(i);
            if (element.isSwipeTarget() && element.handleTouchDown(pointerId, x, y)) return;
        }
    }

    public boolean onKeyEvent(KeyEvent event) {
        if (profile != null && event.getRepeatCount() == 0) {
            ExternalController controller = profile.getController(event.getDeviceId());
            if (controller != null) {
                ExternalControllerBinding controllerBinding = controller.getControllerBinding(event.getKeyCode());
                if (controllerBinding != null) {
                    int action = event.getAction();

                    if (action == KeyEvent.ACTION_DOWN) {
                        handleInputEvent(controllerBinding.getBinding(), true);
                    }
                    else if (action == KeyEvent.ACTION_UP) {
                        handleInputEvent(controllerBinding.getBinding(), false);
                    }
                    return true;
                }

                /* the controller has no gamepad slot of its own when the profile maps it to its
                 * gamepad: send its unbound standard buttons there under their usual names */
                int buttonIdx = ExternalController.getButtonIdxByKeyCode(event.getKeyCode());
                if (buttonIdx != -1 && profile.isVirtualGamepad() && controller.hasGamepadBindings()) {
                    int action = event.getAction();
                    if (action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP) {
                        handleInputEvent(Binding.values()[Binding.GAMEPAD_BUTTON_A.ordinal() + buttonIdx], action == KeyEvent.ACTION_DOWN);
                    }
                    return true;
                }
            }
        }
        return false;
    }

    public void handleInputEvent(Binding[] bindings, boolean isActionDown) {
        for (Binding binding : bindings) {
            if (binding != Binding.NONE) handleInputEvent(binding, isActionDown, 0);
        }
    }

    public void handleInputEvent(Binding binding, boolean isActionDown) {
        handleInputEvent(binding, isActionDown, 0);
    }

    public void handleInputEvent(Binding binding, boolean isActionDown, float offset) {
        if (binding == Binding.ACTION_TRANSLATE) {
            if (isActionDown && translateActionCallback != null) translateActionCallback.run();
            return;
        }
        if (binding == Binding.ACTION_PAUSE) {
            if (isActionDown && pauseActionCallback != null) pauseActionCallback.run();
            return;
        }
        if (inputTarget == null || profile == null) return;
        if (binding.isGamepad()) {
            GamepadState state = profile.getGamepadState();

            int buttonIdx = binding.ordinal() - Binding.GAMEPAD_BUTTON_A.ordinal();
            if (buttonIdx <= 11) {
                state.setPressed(buttonIdx, isActionDown);
            }
            else if (binding == Binding.GAMEPAD_LEFT_THUMB_UP || binding == Binding.GAMEPAD_LEFT_THUMB_DOWN) {
                state.thumbLY = isActionDown ? offset : 0;
            }
            else if (binding == Binding.GAMEPAD_LEFT_THUMB_LEFT || binding == Binding.GAMEPAD_LEFT_THUMB_RIGHT) {
                state.thumbLX = isActionDown ? offset : 0;
            }
            else if (binding == Binding.GAMEPAD_RIGHT_THUMB_UP || binding == Binding.GAMEPAD_RIGHT_THUMB_DOWN) {
                state.thumbRY = isActionDown ? offset : 0;
            }
            else if (binding == Binding.GAMEPAD_RIGHT_THUMB_LEFT || binding == Binding.GAMEPAD_RIGHT_THUMB_RIGHT) {
                state.thumbRX = isActionDown ? offset : 0;
            }
            else if (binding == Binding.GAMEPAD_DPAD_UP || binding == Binding.GAMEPAD_DPAD_RIGHT ||
                     binding == Binding.GAMEPAD_DPAD_DOWN || binding == Binding.GAMEPAD_DPAD_LEFT) {
                state.dpad[binding.ordinal() - Binding.GAMEPAD_DPAD_UP.ordinal()] = isActionDown;
            }

            inputTarget.onGamepadState(state);
        }
        else if (binding == Binding.MOUSE_MOVE_LEFT || binding == Binding.MOUSE_MOVE_RIGHT) {
            mouseMoveOffset.x = isActionDown ? (offset != 0 ? offset : (binding == Binding.MOUSE_MOVE_LEFT ? -1 : 1)) : 0;
            if (isActionDown) createMouseMoveTimer();
        }
        else if (binding == Binding.MOUSE_MOVE_DOWN || binding == Binding.MOUSE_MOVE_UP) {
            mouseMoveOffset.y = isActionDown ? (offset != 0 ? offset : (binding == Binding.MOUSE_MOVE_UP ? -1 : 1)) : 0;
            if (isActionDown) createMouseMoveTimer();
        }
        else inputTarget.onKey(binding, isActionDown);
    }

    public Bitmap getIcon(byte id) {
        if (icons[id] == null) {
            Context context = getContext();
            try (InputStream is = context.getAssets().open("inputcontrols/icons/"+id+".png")) {
                icons[id] = BitmapFactory.decodeStream(is);
            }
            catch (IOException e) {}
        }
        return icons[id];
    }
}
