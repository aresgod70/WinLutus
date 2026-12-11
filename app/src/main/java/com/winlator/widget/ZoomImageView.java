package com.winlator.widget;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;

import androidx.appcompat.widget.AppCompatImageView;

/** An ImageView with pinch zoom, double-tap zoom and panning; reports taps and horizontal flings when not zoomed. */
public class ZoomImageView extends AppCompatImageView {
    public interface Listener {
        void onTap();
        /** direction: 1 = next, -1 = previous */
        void onSwipe(int direction);
    }

    private static final float MAX_ZOOM = 8.0f;
    private final Matrix matrix = new Matrix();
    private final float[] values = new float[9];
    private float baseScale = 1;
    private Listener listener;
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;

    public ZoomImageView(Context context) {
        this(context, null);
    }

    public ZoomImageView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setScaleType(ScaleType.MATRIX);
        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                zoomBy(detector.getScaleFactor(), detector.getFocusX(), detector.getFocusY());
                return true;
            }
        });
        gestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (listener != null) listener.onTap();
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (getZoom() > 1.05f) fit();
                else zoomBy(2.5f, e.getX(), e.getY());
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                if (getZoom() <= 1.01f) return false;
                matrix.postTranslate(-dx, -dy);
                clamp();
                return true;
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (getZoom() > 1.01f || listener == null || e1 == null) return false;
                float dx = e2.getX() - e1.getX();
                if (Math.abs(dx) > Math.abs(e2.getY() - e1.getY()) && Math.abs(dx) > getWidth() / 6f) {
                    listener.onSwipe(dx < 0 ? 1 : -1);
                    return true;
                }
                return false;
            }
        });
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    @Override
    public void setImageDrawable(Drawable drawable) {
        super.setImageDrawable(drawable);
        fit();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        fit();
    }

    /** Whole image visible, centered. */
    public void fit() {
        Drawable drawable = getDrawable();
        if (drawable == null || getWidth() == 0 || getHeight() == 0) return;
        float dw = Math.max(1, drawable.getIntrinsicWidth()), dh = Math.max(1, drawable.getIntrinsicHeight());
        baseScale = Math.min(getWidth() / dw, getHeight() / dh);
        matrix.reset();
        matrix.postScale(baseScale, baseScale);
        matrix.postTranslate((getWidth() - dw * baseScale) / 2, (getHeight() - dh * baseScale) / 2);
        setImageMatrix(matrix);
    }

    private float getZoom() {
        matrix.getValues(values);
        return values[Matrix.MSCALE_X] / baseScale;
    }

    private void zoomBy(float factor, float x, float y) {
        float zoom = getZoom();
        float target = Math.max(1, Math.min(MAX_ZOOM, zoom * factor));
        factor = target / zoom;
        matrix.postScale(factor, factor, x, y);
        clamp();
    }

    /** Keeps the image on screen: centered when smaller than the view, edges inside when larger. */
    private void clamp() {
        Drawable drawable = getDrawable();
        if (drawable == null) return;
        RectF rect = new RectF(0, 0, drawable.getIntrinsicWidth(), drawable.getIntrinsicHeight());
        matrix.mapRect(rect);
        float dx = 0, dy = 0;
        if (rect.width() <= getWidth()) dx = (getWidth() - rect.width()) / 2 - rect.left;
        else if (rect.left > 0) dx = -rect.left;
        else if (rect.right < getWidth()) dx = getWidth() - rect.right;
        if (rect.height() <= getHeight()) dy = (getHeight() - rect.height()) / 2 - rect.top;
        else if (rect.top > 0) dy = -rect.top;
        else if (rect.bottom < getHeight()) dy = getHeight() - rect.bottom;
        matrix.postTranslate(dx, dy);
        setImageMatrix(matrix);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        scaleDetector.onTouchEvent(event);
        if (!scaleDetector.isInProgress()) gestureDetector.onTouchEvent(event);
        return true;
    }
}
