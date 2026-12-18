package com.winlator.renderer;

import com.winlator.xserver.Drawable;
import com.winlator.xserver.ScreenInfo;
import com.winlator.xserver.Window;

import java.nio.ByteBuffer;

public class FullscreenTransformation {
    public short x;
    public short y;
    public short width;
    public short height;
    private final Window window;

    /* Letterbox crop: a window that covers the whole screen but draws its picture with black
       bars (games that keep the desktop size in fullscreen). Bars in window pixels; -1 = unknown. */
    boolean letterbox;
    private int barX = -1, barY = -1;
    private long lastLetterboxCheck;
    private static final int LETTERBOX_CHECK_INTERVAL = 300;

    public FullscreenTransformation(Window window) {
        this.window = window;
    }

    /** Covers the scene with the window, minus the black bars found so far. */
    void updateLetterbox(int sceneX, int sceneY, int sceneWidth, int sceneHeight) {
        letterbox = true;
        int w = window.getWidth(), h = window.getHeight();
        int bx = Math.max(barX, 0), by = Math.max(barY, 0);
        float scaleX = (float)sceneWidth / (w - 2 * bx);
        float scaleY = (float)sceneHeight / (h - 2 * by);
        x = (short)Math.round(sceneX - bx * scaleX);
        y = (short)Math.round(sceneY - by * scaleY);
        width = (short)Math.round(w * scaleX);
        height = (short)Math.round(h * scaleY);
    }

    /**
     * Looks for black bars on both sides (left/right, top/bottom) of the window's picture. A bar only
     * ever gets narrower (a dark scene can look like a wider bar), and goes away when the picture
     * reaches the edge. Returns whether the crop changed.
     */
    boolean checkLetterbox(Drawable drawable, long now) {
        if (now - lastLetterboxCheck < LETTERBOX_CHECK_INTERVAL) return false;
        lastLetterboxCheck = now;
        ByteBuffer data = drawable.getData();
        int w = drawable.width, h = drawable.height, stride = drawable.getStride();
        if (data == null || w < 64 || h < 64 || data.capacity() < stride * h * 4) return false;

        int newBarX = measureBars(data, stride, w, h, true);
        int newBarY = measureBars(data, stride, w, h, false);
        int oldBarX = barX, oldBarY = barY;
        if (newBarX == 0) barX = 0;
        else if (newBarX > 0) barX = barX < 0 ? newBarX : (barX == 0 ? 0 : Math.min(barX, newBarX));
        if (newBarY == 0) barY = 0;
        else if (newBarY > 0) barY = barY < 0 ? newBarY : (barY == 0 ? 0 : Math.min(barY, newBarY));
        /* a bar that came back after the picture reached the edge (e.g. a new scene) */
        if (oldBarX == 0 && newBarX > 0) barX = newBarX;
        if (oldBarY == 0 && newBarY > 0) barY = newBarY;
        return barX != oldBarX || barY != oldBarY;
    }

    /** Width of equal black bars on both sides, 0 = picture reaches the edge, -1 = can't tell (all black). */
    private static int measureBars(ByteBuffer data, int stride, int w, int h, boolean horizontal) {
        int length = horizontal ? w : h, across = horizontal ? h : w;
        int minLead = length, minTrail = length;
        boolean anyContent = false;
        for (int i = 1; i < 16; i++) {
            int line = across * i / 16;
            int lead = 0;
            while (lead < length && isBlack(data, stride, horizontal, line, lead)) lead++;
            if (lead == length) continue;
            int trail = 0;
            while (trail < length && isBlack(data, stride, horizontal, line, length - 1 - trail)) trail++;
            anyContent = true;
            minLead = Math.min(minLead, lead);
            minTrail = Math.min(minTrail, trail);
        }
        if (!anyContent) return -1;
        int bar = Math.min(minLead, minTrail);
        /* the narrower side: a dark picture can make one bar look wider */
        if (bar < length * 0.03f || length - 2 * bar < length / 2) return 0;
        return bar;
    }

    private static boolean isBlack(ByteBuffer data, int stride, boolean horizontal, int line, int pos) {
        int index = horizontal ? (line * stride + pos) * 4 : (pos * stride + line) * 4;
        return (data.getInt(index) & 0xf0f0f0) == 0;
    }

    public void update(ScreenInfo screenInfo, short originWidth, short originHeight) {
        update(screenInfo, originWidth, originHeight, false);
    }

    /** stretch: fill the whole screen instead of keeping the window's aspect ratio */
    public void update(ScreenInfo screenInfo, short originWidth, short originHeight, boolean stretch) {
        letterbox = false;
        if (stretch) {
            x = 0;
            y = 0;
            width = (short)screenInfo.width;
            height = (short)screenInfo.height;
            return;
        }
        short targetHeight = (short)Math.min(screenInfo.height, ((float)screenInfo.width / originWidth) * originHeight);
        short targetWidth = (short)(((float)targetHeight / originHeight) * originWidth);
        this.x = (short)((screenInfo.width - targetWidth) * 0.5f);
        this.y = (short)((screenInfo.height - targetHeight) * 0.5f);
        this.width = targetWidth;
        this.height = targetHeight;
    }

    public short[] transformPointerCoords(short x, short y) {
        short[] localPoint = window.rootPointToLocal(x, y, true);
        float scaleX = (float)window.getWidth() / this.width;
        float scaleY = (float)window.getHeight() / this.height;
        short transformedX = (short)Math.max(0, localPoint[0] * scaleX + window.getRootX());
        short transformedY = (short)Math.max(0, localPoint[1] * scaleY + window.getRootY());
        return new short[]{transformedX, transformedY};
    }
}
