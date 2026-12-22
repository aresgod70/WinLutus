package com.winlator.html5;

import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.WebView;

import com.winlator.krkr2.KrkrCursorView;

import java.util.Locale;

/**
 * The screen as a touchpad for the page, as in the KiriKiri2 runtime: the finger
 * moves a pointer instead of touching where it is, so a game's own cursor can be
 * moved out of the way. One finger moves, a tap clicks, a long press then a drag
 * holds the button, a two-finger tap is a right click and two fingers sliding up
 * or down turn the wheel. The arrow fades out when the pointer rests.
 */
class Html5VirtualMouse {
    private static final long TAP_MAX_MS = 250;
    private static final long LONG_PRESS_MS = 350;
    private static final long CLICK_RELEASE_MS = 45;
    private static final long TWO_FINGER_TAP_MS = 400;
    private static final long HIDE_ARROW_MS = 2500;
    private static final float ACCELERATION = 1.5f;

    private final WebView webView;
    private final KrkrCursorView cursorView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final float tapSlop;
    private final float accelThreshold;
    private final float wheelStep;

    private float cursorX = -1, cursorY = -1;
    private int primaryId = -1;
    private float lastX, lastY, startX, startY;
    private long downTime;
    private long lastMoveTime = -1;
    private boolean moved;
    private boolean dragging;
    private boolean twoFingers;
    private boolean twoFingerMoved;
    private long twoFingerDownTime;
    private float wheelLastY;
    private float wheelAccum;

    private final Runnable longPress;
    private final Runnable hideArrow;

    Html5VirtualMouse(WebView webView, KrkrCursorView cursorView) {
        this.webView = webView;
        this.cursorView = cursorView;
        float density = webView.getResources().getDisplayMetrics().density;
        tapSlop = 10 * density;
        accelThreshold = 6 * density;
        wheelStep = 24 * density;
        longPress = () -> {
            if (primaryId == -1 || moved || twoFingers) return;
            dragging = true;
            button(1);
            showArrow();
        };
        hideArrow = () -> {
            if (!dragging) cursorView.setVisibility(View.INVISIBLE);
        };
    }

    void setEnabled(boolean enabled) {
        if (!enabled) {
            reset();
            cursorView.setVisibility(View.GONE);
            return;
        }
        if (cursorX < 0 && webView.getWidth() > 0) {
            cursorX = webView.getWidth() / 2f;
            cursorY = webView.getHeight() / 2f;
        }
        showArrow();
    }

    private void reset() {
        handler.removeCallbacks(longPress);
        if (dragging) button(-1);
        dragging = false;
        twoFingers = false;
        primaryId = -1;
    }

    void onTouch(MotionEvent event) {
        int action = event.getActionMasked();
        int index = event.getActionIndex();
        if (cursorX < 0) {
            cursorX = webView.getWidth() / 2f;
            cursorY = webView.getHeight() / 2f;
        }

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                primaryId = event.getPointerId(index);
                startX = lastX = event.getX(index);
                startY = lastY = event.getY(index);
                downTime = event.getEventTime();
                moved = false;
                twoFingers = false;
                handler.postDelayed(longPress, LONG_PRESS_MS);
                showArrow();
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (twoFingers || dragging || primaryId == -1) break;
                handler.removeCallbacks(longPress);
                twoFingers = true;
                twoFingerMoved = false;
                twoFingerDownTime = event.getEventTime();
                wheelLastY = averageY(event);
                wheelAccum = 0;
                break;
            case MotionEvent.ACTION_MOVE: {
                // the controls pass a move once per finger; take it once
                if (event.getEventTime() == lastMoveTime) break;
                lastMoveTime = event.getEventTime();
                if (twoFingers) {
                    float y = averageY(event);
                    wheelAccum += y - wheelLastY;
                    wheelLastY = y;
                    while (Math.abs(wheelAccum) >= wheelStep) {
                        twoFingerMoved = true;
                        // fingers going up scroll down, as on a touchpad
                        float step = Math.signum(wheelAccum);
                        wheel(-step * 100);
                        wheelAccum -= step * wheelStep;
                    }
                    break;
                }
                int moveIndex = event.findPointerIndex(primaryId);
                if (moveIndex < 0) break;
                float x = event.getX(moveIndex), y = event.getY(moveIndex);
                if (!moved && Math.hypot(x - startX, y - startY) > tapSlop) {
                    moved = true;
                    if (!dragging) handler.removeCallbacks(longPress);
                }
                if (moved) {
                    float dx = x - lastX, dy = y - lastY;
                    float factor = Math.hypot(dx, dy) > accelThreshold ? ACCELERATION : 1f;
                    moveCursor(dx * factor, dy * factor);
                }
                lastX = x;
                lastY = y;
                break;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (twoFingers) break;
                if (event.getPointerId(index) == primaryId) primaryId = -1;
                break;
            case MotionEvent.ACTION_UP:
                handler.removeCallbacks(longPress);
                if (twoFingers) {
                    if (!twoFingerMoved && event.getEventTime() - twoFingerDownTime < TWO_FINGER_TAP_MS * 2) rightClick();
                }
                else if (dragging) {
                    button(0);
                }
                else if (!moved && event.getEventTime() - downTime < TAP_MAX_MS) {
                    button(1);
                    handler.postDelayed(() -> button(0), CLICK_RELEASE_MS);
                }
                dragging = false;
                twoFingers = false;
                primaryId = -1;
                showArrow();
                break;
            case MotionEvent.ACTION_CANCEL:
                reset();
                break;
        }
    }

    private static float averageY(MotionEvent event) {
        float sum = 0;
        for (int i = 0; i < event.getPointerCount(); i++) sum += event.getY(i);
        return sum / Math.max(1, event.getPointerCount());
    }

    private void moveCursor(float dx, float dy) {
        int width = webView.getWidth(), height = webView.getHeight();
        if (width <= 0 || height <= 0) return;
        cursorX = Math.max(0, Math.min(width - 1, cursorX + dx));
        cursorY = Math.max(0, Math.min(height - 1, cursorY + dy));
        script(String.format(Locale.ENGLISH, "window.__winlatorMouseMove&&__winlatorMouseMove(%.4f,%.4f)", cursorX / width, cursorY / height));
        showArrow();
    }

    /** state 1 presses, 0 releases and clicks, -1 releases only */
    private void button(int state) {
        int width = webView.getWidth(), height = webView.getHeight();
        if (width <= 0 || height <= 0) return;
        script(String.format(Locale.ENGLISH, "window.__winlatorMouseButton&&__winlatorMouseButton(%.4f,%.4f,%d)", cursorX / width, cursorY / height, state));
        cursorView.setCursorState(cursorX, cursorY, state == 1);
    }

    private void rightClick() {
        int width = webView.getWidth(), height = webView.getHeight();
        if (width <= 0 || height <= 0) return;
        script(String.format(Locale.ENGLISH, "window.__winlatorRightClick&&__winlatorRightClick(%.4f,%.4f)", cursorX / width, cursorY / height));
    }

    private void wheel(float dy) {
        int width = webView.getWidth(), height = webView.getHeight();
        if (width <= 0 || height <= 0) return;
        script(String.format(Locale.ENGLISH, "window.__winlatorWheel&&__winlatorWheel(%.4f,%.4f,%.1f)", cursorX / width, cursorY / height, dy));
    }

    private void showArrow() {
        cursorView.setCursorState(cursorX, cursorY, dragging);
        cursorView.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideArrow);
        handler.postDelayed(hideArrow, HIDE_ARROW_MS);
    }

    private void script(String code) {
        webView.evaluateJavascript(code, null);
    }
}
