package com.winlator.krkr2;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.MotionEvent;
import android.view.View;

/**
 * Lightweight overlay view that draws a crisp arrow cursor for the virtual mouse mode
 * (KiriKiri2 and HTML5 games).
 * Purely visual (non-interactive) so all touches pass straight through to the surface / controls.
 */
public class KrkrCursorView extends View {
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrowPath = new Path();
    private final float density;

    private float cursorX = -1f;
    private float cursorY = -1f;
    private float offsetX = 0f;
    private float offsetY = 0f;
    private boolean pressed = false;

    public KrkrCursorView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        setClickable(false);
        setFocusable(false);
        setFocusableInTouchMode(false);
        setVisibility(GONE);

        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(0xFFFFFFFF);

        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setColor(0xFF101010);
        strokePaint.setStrokeWidth(Math.max(1.5f, 1.5f * density));
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);

        shadowPaint.setStyle(Paint.Style.FILL);
        shadowPaint.setColor(0x55000000);

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setColor(0xCC4FC3F7);
        ringPaint.setStrokeWidth(Math.max(2f, 2f * density));

        buildArrowPath(22f * density);
    }

    private void buildArrowPath(float size) {
        arrowPath.reset();
        // Classic pointer arrow anchored with exact hotspot tip at (0, 0)
        arrowPath.moveTo(0f, 0f);
        arrowPath.lineTo(0f, size);
        arrowPath.lineTo(size * 0.28f, size * 0.74f);
        arrowPath.lineTo(size * 0.48f, size * 1.12f);
        arrowPath.lineTo(size * 0.62f, size * 1.04f);
        arrowPath.lineTo(size * 0.42f, size * 0.68f);
        arrowPath.lineTo(size * 0.74f, size * 0.68f);
        arrowPath.close();
    }

    void setSurfaceOffset(float x, float y) {
        if (offsetX != x || offsetY != y) {
            offsetX = x;
            offsetY = y;
            invalidate();
        }
    }

    public void setCursorState(float x, float y, boolean pressed) {
        this.cursorX = x;
        this.cursorY = y;
        this.pressed = pressed;
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return false;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (cursorX < 0f || cursorY < 0f) return;

        float drawX = cursorX + offsetX;
        float drawY = cursorY + offsetY;

        if (pressed) {
            canvas.drawCircle(drawX, drawY, 8f * density, ringPaint);
        }

        canvas.save();
        canvas.translate(drawX + 1.5f * density, drawY + 2f * density);
        canvas.drawPath(arrowPath, shadowPaint);
        canvas.restore();

        canvas.save();
        canvas.translate(drawX, drawY);
        canvas.drawPath(arrowPath, fillPaint);
        canvas.drawPath(arrowPath, strokePaint);
        canvas.restore();
    }
}
