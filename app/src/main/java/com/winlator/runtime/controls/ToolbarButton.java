package com.winlator.runtime.controls;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/** Square side button with an icon drawn in code (no image resources needed). */
public class ToolbarButton extends View {
    public enum Icon {GAMEPAD, GAMEPAD_OFF, EDIT, KEYBOARD, MENU, CHECK, UNDO, CLOSE}

    private Icon icon;
    private String badge;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path path = new Path();

    public ToolbarButton(Context context, Icon icon) {
        super(context);
        this.icon = icon;
        setClickable(true);
        setFocusable(false);
    }

    public void setIcon(Icon icon) {
        this.icon = icon;
        invalidate();
    }

    /** small text under the icon, e.g. the undo count */
    public void setBadge(String badge) {
        this.badge = badge;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth(), h = getHeight();
        float r = Math.min(w, h) * 0.12f;
        rect.set(0, 0, w, h);
        paint.setStyle(Paint.Style.FILL);
        if (icon == Icon.MENU) {
            paint.setColor(isPressed() ? 0x88555555 : 0x44222222);
        } else {
            paint.setColor(isPressed() ? 0xdd555555 : 0xcc333333);
        }
        canvas.drawRoundRect(rect, r, r, paint);

        float s = Math.min(w, h);
        float cx = w * 0.5f, cy = h * 0.5f;
        float u = s * 0.06f; // stroke unit
        paint.setColor(icon == Icon.MENU ? 0xddffffff : 0xffffffff);
        paint.setStrokeWidth(u);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        path.reset();

        switch (icon) {
            case GAMEPAD:
            case GAMEPAD_OFF: {
                paint.setStyle(Paint.Style.STROKE);
                rect.set(cx - s * 0.28f, cy - s * 0.14f, cx + s * 0.28f, cy + s * 0.16f);
                canvas.drawRoundRect(rect, s * 0.13f, s * 0.13f, paint);
                canvas.drawLine(cx - s * 0.17f, cy, cx - s * 0.07f, cy, paint);
                canvas.drawLine(cx - s * 0.12f, cy - s * 0.05f, cx - s * 0.12f, cy + s * 0.05f, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx + s * 0.12f, cy - s * 0.03f, u * 0.8f, paint);
                canvas.drawCircle(cx + s * 0.18f, cy + s * 0.04f, u * 0.8f, paint);
                if (icon == Icon.GAMEPAD_OFF) {
                    paint.setColor(0xcc333333);
                    paint.setStrokeWidth(u * 2.2f);
                    canvas.drawLine(cx - s * 0.3f, cy - s * 0.3f, cx + s * 0.3f, cy + s * 0.3f, paint);
                    paint.setColor(0xffffffff);
                    paint.setStrokeWidth(u);
                    canvas.drawLine(cx - s * 0.3f, cy - s * 0.3f, cx + s * 0.3f, cy + s * 0.3f, paint);
                }
                break;
            }
            case EDIT: {
                paint.setStyle(Paint.Style.STROKE);
                path.moveTo(cx - s * 0.22f, cy + s * 0.22f);
                path.lineTo(cx - s * 0.2f, cy + s * 0.1f);
                path.lineTo(cx + s * 0.12f, cy - s * 0.22f);
                path.lineTo(cx + s * 0.22f, cy - s * 0.12f);
                path.lineTo(cx - s * 0.1f, cy + s * 0.2f);
                path.close();
                canvas.drawPath(path, paint);
                break;
            }
            case KEYBOARD: {
                paint.setStyle(Paint.Style.STROKE);
                rect.set(cx - s * 0.28f, cy - s * 0.16f, cx + s * 0.28f, cy + s * 0.16f);
                canvas.drawRoundRect(rect, u, u, paint);
                paint.setStyle(Paint.Style.FILL);
                for (int row = 0; row < 2; row++) {
                    for (int col = 0; col < 5; col++) {
                        canvas.drawCircle(cx - s * 0.18f + col * s * 0.09f, cy - s * 0.07f + row * s * 0.08f, u * 0.55f, paint);
                    }
                }
                canvas.drawLine(cx - s * 0.12f, cy + s * 0.09f, cx + s * 0.12f, cy + s * 0.09f, paint);
                break;
            }
            case MENU: {
                paint.setStyle(Paint.Style.FILL);
                for (int i = -1; i <= 1; i++) canvas.drawCircle(cx, cy + i * s * 0.15f, u * 1.1f, paint);
                break;
            }
            case CHECK: {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(u * 1.4f);
                path.moveTo(cx - s * 0.22f, cy);
                path.lineTo(cx - s * 0.06f, cy + s * 0.16f);
                path.lineTo(cx + s * 0.24f, cy - s * 0.16f);
                canvas.drawPath(path, paint);
                break;
            }
            case UNDO: {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(u * 1.2f);
                rect.set(cx - s * 0.18f, cy - s * 0.12f, cx + s * 0.22f, cy + s * 0.2f);
                canvas.drawArc(rect, 200, 160, false, paint);
                path.moveTo(cx - s * 0.24f, cy - s * 0.12f);
                path.lineTo(cx - s * 0.18f, cy + s * 0.04f);
                path.lineTo(cx - s * 0.02f, cy - s * 0.02f);
                canvas.drawPath(path, paint);
                break;
            }
            case CLOSE: {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(u * 1.2f);
                canvas.drawLine(cx - s * 0.18f, cy - s * 0.18f, cx + s * 0.18f, cy + s * 0.18f, paint);
                canvas.drawLine(cx + s * 0.18f, cy - s * 0.18f, cx - s * 0.18f, cy + s * 0.18f, paint);
                break;
            }
        }

        if (badge != null && !badge.isEmpty()) {
            paint.setStyle(Paint.Style.FILL);
            paint.setTextAlign(Paint.Align.RIGHT);
            paint.setTextSize(s * 0.2f);
            canvas.drawText(badge, w - s * 0.06f, h - s * 0.06f, paint);
        }
    }

    @Override
    protected void drawableStateChanged() {
        super.drawableStateChanged();
        invalidate();
    }
}
