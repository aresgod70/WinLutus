package com.winlator.xserver;

import android.graphics.Bitmap;

import androidx.annotation.Nullable;

import com.winlator.core.Callback;
import com.winlator.math.Mathf;
import com.winlator.renderer.GPUImage;
import com.winlator.renderer.Texture;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class Drawable extends XResource {
    public final short width;
    public final short height;
    public final Visual visual;
    private Texture texture = new Texture(this);
    private ByteBuffer data;
    private boolean useSharedData;
    private Runnable onDrawListener;
    private boolean offscreenStorage = false;
    private boolean awaitingFirstPresent = false;
    private volatile long lastPresentTime = 0;
    private Callback<Drawable> onDestroyListener;
    private Texture ownTexture;
    /* Areas drawn into this window with an IncludeInferiors GC, as {x, y, width, height, time}.
     * An X server paints those over the child windows (e.g. a GDI-drawn video child window
     * over the application's GL/Vulkan client window), the renderer shows them above the children. */
    private final java.util.ArrayList<long[]> inferiorOverlays = new java.util.ArrayList<>();
    private static final int MAX_INFERIOR_OVERLAYS = 64;
    /* a frame presented this shortly (ms) after a drawing may have been made before it */
    private static final int INFERIOR_OVERLAY_PRESENT_DELAY = 100;
    public final Object renderLock = new Object();

    static {
        System.loadLibrary("winlator");
    }

    public Drawable(int id, int width, int height, Visual visual) {
        super(id);
        this.width = (short)width;
        this.height = (short)height;
        this.visual = visual;
        this.data = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN);
    }

    public static Drawable fromBitmap(Bitmap bitmap) {
        Drawable drawable = new Drawable(0, bitmap.getWidth(), bitmap.getHeight(), null);
        fromBitmap(bitmap, drawable.data);
        return drawable;
    }

    public boolean isOffscreenStorage() {
        return offscreenStorage;
    }

    public void setOffscreenStorage(boolean offscreenStorage) {
        this.offscreenStorage = offscreenStorage;
    }

    public boolean isAwaitingFirstPresent() {
        return awaitingFirstPresent;
    }

    public void setAwaitingFirstPresent(boolean awaitingFirstPresent) {
        this.awaitingFirstPresent = awaitingFirstPresent;
    }

    /** Called when a GL/Vulkan frame was shown in this window. */
    public void markPresented() {
        awaitingFirstPresent = false;
        lastPresentTime = android.os.SystemClock.uptimeMillis();
    }

    /** Time of the last GL/Vulkan frame or other change of the content, 0 if there was none. */
    public long getLastPresentTime() {
        return lastPresentTime;
    }

    public Texture getTexture() {
        return texture;
    }

    public void setTexture(Texture texture) {
        if (texture instanceof GPUImage) data = ((GPUImage)texture).getVirtualData();
        this.texture = texture;
    }

    /** True when the pixel data is this drawable's own buffer rather than the mapped memory of its GPU texture. */
    public boolean hasOwnData() {
        return data != null && !(texture instanceof GPUImage && data == ((GPUImage)texture).getVirtualData());
    }

    /** Texture with this drawable's own pixel data, used for the IncludeInferiors overlay. */
    public Texture getOwnTexture() {
        if (ownTexture == null) ownTexture = new Texture(this);
        return ownTexture;
    }

    public void addInferiorOverlay(int x, int y, int width, int height) {
        if (width <= 0 || height <= 0) return;
        long now = android.os.SystemClock.uptimeMillis();
        synchronized (inferiorOverlays) {
            for (long[] overlay : inferiorOverlays) {
                if (overlay[0] == x && overlay[1] == y && overlay[2] == width && overlay[3] == height) {
                    overlay[4] = now;
                    return;
                }
            }
            if (inferiorOverlays.size() >= MAX_INFERIOR_OVERLAYS) {
                /* dropping one would let an older child frame show through there: grow the one
                   that needs the least extra area to cover the new drawing too */
                long[] best = null;
                long bestGrowth = Long.MAX_VALUE;
                for (long[] overlay : inferiorOverlays) {
                    long left = Math.min(overlay[0], x), top = Math.min(overlay[1], y);
                    long right = Math.max(overlay[0] + overlay[2], x + width), bottom = Math.max(overlay[1] + overlay[3], y + height);
                    long growth = (right - left) * (bottom - top) - overlay[2] * overlay[3];
                    if (growth < bestGrowth) {
                        bestGrowth = growth;
                        best = overlay;
                    }
                }
                long right = Math.max(best[0] + best[2], x + width), bottom = Math.max(best[1] + best[3], y + height);
                best[0] = Math.min(best[0], x);
                best[1] = Math.min(best[1], y);
                best[2] = right - best[0];
                best[3] = bottom - best[1];
                best[4] = now;
                return;
            }
            inferiorOverlays.add(new long[]{x, y, width, height, now});
        }
    }

    /**
     * Returns the overlay rectangles (x, y, width, height). Like on an X server the latest drawing
     * wins: they are kept until the child windows show a newer frame (e.g. a game presenting only
     * the changed parts with GDI between full frames). childPresentTime is the time of their last
     * frame, -1 to keep them only for maxAge ms.
     */
    public short[] getInferiorOverlays(long maxAge, long childPresentTime) {
        synchronized (inferiorOverlays) {
            if (inferiorOverlays.isEmpty()) return null;
            long now = android.os.SystemClock.uptimeMillis();
            inferiorOverlays.removeIf(overlay -> {
                if (childPresentTime < 0) return now - overlay[4] > maxAge;
                return childPresentTime > overlay[4] + INFERIOR_OVERLAY_PRESENT_DELAY;
            });
            if (inferiorOverlays.isEmpty()) return null;
            short[] result = new short[inferiorOverlays.size() * 4];
            for (int i = 0; i < inferiorOverlays.size(); i++) {
                long[] overlay = inferiorOverlays.get(i);
                for (int j = 0; j < 4; j++) result[i*4+j] = (short)overlay[j];
            }
            return result;
        }
    }

    public void onOwnTextureContextLost() {
        if (ownTexture != null) ownTexture.onContextLost();
    }

    public Texture releaseOwnTexture() {
        Texture texture = ownTexture;
        ownTexture = null;
        return texture;
    }

    @Nullable
    public ByteBuffer getData() {
        return data;
    }

    public void setData(ByteBuffer data) {
        this.data = data;
    }

    public short getStride() {
        return texture instanceof GPUImage ? ((GPUImage)texture).getStride() : width;
    }

    public Runnable getOnDrawListener() {
        return onDrawListener;
    }

    public void setOnDrawListener(Runnable onDrawListener) {
        this.onDrawListener = onDrawListener;
    }

    public Callback<Drawable> getOnDestroyListener() {
        return onDestroyListener;
    }

    public void setOnDestroyListener(Callback<Drawable> onDestroyListener) {
        this.onDestroyListener = onDestroyListener;
    }

    public void drawImage(short srcX, short srcY, short dstX, short dstY, short width, short height, byte depth, ByteBuffer data, short totalWidth, short totalHeight) {
        if (this.data == null) return;

        if (depth == 1) {
            drawBitmap(width, height, data, this.data);
        }
        else if (depth == 24 || depth == 32) {
            dstX = (short)Mathf.clamp(dstX, 0, this.width-1);
            dstY = (short)Mathf.clamp(dstY, 0, this.height-1);
            if ((dstX + width) > this.width) width = (short)((this.width - dstX));
            if ((dstY + height) > this.height) height = (short)((this.height - dstY));

            copyArea(srcX, srcY, dstX, dstY, width, height, totalWidth, this.getStride(), data, this.data);
        }

        this.data.rewind();
        data.rewind();

        forceUpdate();
    }

    public ByteBuffer getImage(short x, short y, short width, short height) {
        ByteBuffer dstData = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN);
        if (this.data == null) return dstData;

        x = (short)Mathf.clamp(x, 0, this.width-1);
        y = (short)Mathf.clamp(y, 0, this.height-1);
        if ((x + width) > this.width) width = (short)(this.width - x);
        if ((y + height) > this.height) height = (short)(this.height - y);

        copyArea(x, y, (short)0, (short)0, width, height, this.getStride(), width, this.data, dstData);

        this.data.rewind();
        dstData.rewind();
        return dstData;
    }

    public void copyArea(short srcX, short srcY, short dstX, short dstY, short width, short height, Drawable drawable) {
        copyArea(srcX, srcY, dstX, dstY, width, height, drawable, GraphicsContext.Function.COPY);
    }

    public void copyArea(short srcX, short srcY, short dstX, short dstY, short width, short height, Drawable drawable, GraphicsContext.Function gcFunction) {
        if (this.data == null || drawable.data == null) return;

        dstX = (short)Mathf.clamp(dstX, 0, this.width-1);
        dstY = (short)Mathf.clamp(dstY, 0, this.height-1);
        if ((dstX + width) > this.width) width = (short)(this.width - dstX);
        if ((dstY + height) > this.height) height = (short)(this.height - dstY);

        if (gcFunction == GraphicsContext.Function.COPY) {
            copyArea(srcX, srcY, dstX, dstY, width, height, drawable.getStride(), this.getStride(), drawable.data, this.data);
        }
        else copyAreaOp(srcX, srcY, dstX, dstY, width, height, drawable.getStride(), this.getStride(), drawable.data, this.data, gcFunction.ordinal());

        this.data.rewind();
        drawable.data.rewind();

        forceUpdate();
    }

    public void fillColor(int color) {
        fillRect(0, 0, width, height, color);
    }

    public void fillRect(int x, int y, int width, int height, int color) {
        if (this.data == null) return;
        x = (short)Mathf.clamp(x, 0, this.width-1);
        y = (short)Mathf.clamp(y, 0, this.height-1);
        if ((x + width) > this.width) width = (short)((this.width - x));
        if ((y + height) > this.height) height = (short)((this.height - y));

        fillRect((short)x, (short)y, (short)width, (short)height, color, this.getStride(), this.data);
        this.data.rewind();
        forceUpdate();
    }

    /**
     * Fills a polygon given as absolute x,y pairs with the even-odd rule, which is the X11 default
     * fill rule and matches the GDI default ALTERNATE mode. A pixel is filled when its center lies
     * inside the polygon.
     */
    public void fillPolygon(int color, short[] points) {
        if (this.data == null || points.length < 6) return;
        int count = points.length / 2;

        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        for (int i = 0; i < count; i++) {
            minY = Math.min(minY, points[i*2+1]);
            maxY = Math.max(maxY, points[i*2+1]);
        }
        minY = Math.max(minY, 0);
        maxY = Math.min(maxY, this.height-1);

        int[] crossings = new int[count];
        short stride = this.getStride();
        for (int y = minY; y <= maxY; y++) {
            float centerY = y + 0.5f;
            int crossingCount = 0;

            for (int i = 0; i < count; i++) {
                int j = (i + 1) % count;
                float x0 = points[i*2], y0 = points[i*2+1];
                float x1 = points[j*2], y1 = points[j*2+1];
                if (y0 == y1) continue;
                if ((centerY >= y0 && centerY < y1) || (centerY >= y1 && centerY < y0)) {
                    float x = x0 + (centerY - y0) * (x1 - x0) / (y1 - y0);
                    crossings[crossingCount++] = (int)Math.ceil(x - 0.5f);
                }
            }

            java.util.Arrays.sort(crossings, 0, crossingCount);
            for (int k = 0; k + 1 < crossingCount; k += 2) {
                int startX = Math.max(crossings[k], 0);
                int endX = Math.min(crossings[k+1], this.width);
                if (endX > startX) fillRect((short)startX, (short)y, (short)(endX - startX), (short)1, color, stride, this.data);
            }
        }

        this.data.rewind();
        forceUpdate();
    }

    public void drawLines(int color, int lineWidth, short... points) {
        for (int i = 2; i < points.length; i += 2) {
            drawLine(points[i-2], points[i-1], points[i+0], points[i+1], color, (short)lineWidth);
        }
    }

    public void drawLine(int x0, int y0, int x1, int y1, int color, int lineWidth) {
        if (this.data == null) return;
        x0 = Mathf.clamp(x0, 0, width-lineWidth);
        y0 = Mathf.clamp(y0, 0, height-lineWidth);
        x1 = Mathf.clamp(x1, 0, width-lineWidth);
        y1 = Mathf.clamp(y1, 0, height-lineWidth);

        drawLine((short)x0, (short)y0, (short)x1, (short)y1, color, (short)lineWidth, this.getStride(), this.data);

        this.data.rewind();
        forceUpdate();
    }

    public void drawAlphaMaskedBitmap(byte foreRed, byte foreGreen, byte foreBlue, byte backRed, byte backGreen, byte backBlue, Drawable srcDrawable, Drawable maskDrawable) {
        if (this.data == null || srcDrawable.data == null || maskDrawable.data == null) return;
        drawAlphaMaskedBitmap(foreRed, foreGreen, foreBlue, backRed, backGreen, backBlue, srcDrawable.data, maskDrawable.data, this.data);
        this.data.rewind();

        forceUpdate();
    }

    public void forceUpdate() {
        awaitingFirstPresent = false;
        /* frames of a Vulkan driver presenting in software come as plain images */
        lastPresentTime = android.os.SystemClock.uptimeMillis();
        if (ownTexture != null) ownTexture.setNeedsUpdate(true);
        if (!offscreenStorage || useSharedData) {
            texture.setNeedsUpdate(true);
            if (onDrawListener != null) onDrawListener.run();
        }
    }

    public boolean isUseSharedData() {
        return useSharedData;
    }

    public void setUseSharedData(boolean useSharedData) {
        this.useSharedData = useSharedData;
    }

    private static native void drawBitmap(short width, short height, ByteBuffer srcData, ByteBuffer dstData);

    private static native void drawAlphaMaskedBitmap(byte foreRed, byte foreGreen, byte foreBlue, byte backRed, byte backGreen, byte backBlue, ByteBuffer srcData, ByteBuffer maskData, ByteBuffer dstData);

    private static native void copyArea(short srcX, short srcY, short dstX, short dstY, short width, short height, short srcStride, short dstStride, ByteBuffer srcData, ByteBuffer dstData);

    private static native void copyAreaOp(short srcX, short srcY, short dstX, short dstY, short width, short height, short srcStride, short dstStride, ByteBuffer srcData, ByteBuffer dstData, int gcFunction);

    private static native void fillRect(short x, short y, short width, short height, int color, short stride, ByteBuffer data);

    private static native void drawLine(short x0, short y0, short x1, short y1, int color, short lineWidth, short stride, ByteBuffer data);

    private static native void fromBitmap(Bitmap bitmap, ByteBuffer data);
}