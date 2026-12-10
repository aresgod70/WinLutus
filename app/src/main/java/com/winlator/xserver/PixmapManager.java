package com.winlator.xserver;

import android.graphics.Bitmap;
import android.util.SparseArray;

public class PixmapManager extends XResourceManager {
    public final Visual visual;
    public final Visual[] supportedVisuals;
    public final PixmapFormat[] supportedPixmapFormats;
    private final SparseArray<Pixmap> pixmaps = new SparseArray<>();

    public PixmapManager() {
        visual = new Visual(IDGenerator.generate(), true, 32, 24, 0xff0000, 0x00ff00, 0x0000ff);
        supportedVisuals = new Visual[]{visual, new Visual(IDGenerator.generate(), false, 1, 1, 0, 0, 0)};

        supportedPixmapFormats = new PixmapFormat[] {
            new PixmapFormat(1, 1, 32),
            new PixmapFormat(24, 32, 32),
            new PixmapFormat(32, 32, 32)
        };
    }

    public Pixmap getPixmap(int id) {
        return pixmaps.get(id);
    }

    public Pixmap createPixmap(Drawable drawable) {
        if (pixmaps.indexOfKey(drawable.id) >= 0) return null;
        Pixmap pixmap = new Pixmap(drawable);
        pixmaps.put(drawable.id, pixmap);
        triggerOnCreateResourceListener(pixmap);
        return pixmap;
    }

    public void freePixmap(int id) {
        triggerOnFreeResourceListener(pixmaps.get(id));
        pixmaps.remove(id);
    }

    public Visual getVisualForDepth(byte depth) {
        if (depth == visual.depth) return visual;
        for (Visual visual : supportedVisuals) {
            if (depth == visual.depth) return visual;
        }
        return null;
    }

    public Visual getVisual(int id) {
        if (id == visual.id) return visual;
        for (Visual visual : supportedVisuals) {
            if (id == visual.id && visual.displayable) return visual;
        }
        return null;
    }

    public Bitmap getWindowIcon(Window window) {
        if (window == null) return null;
        Bitmap netIcon = getNetWmIcon(window);
        if (netIcon != null) return netIcon;

        int colorPixmapId = window.getWMHintsValue(Window.WMHints.ICON_PIXMAP);
        int maskPixmapId = window.getWMHintsValue(Window.WMHints.ICON_MASK);
        Pixmap colorPixmap = colorPixmapId != 0 ? getPixmap(colorPixmapId) : null;
        Pixmap maskPixmap = maskPixmapId != 0 ? getPixmap(maskPixmapId) : null;
        return colorPixmap != null ? colorPixmap.toBitmap(maskPixmap) : null;
    }

    private Bitmap getNetWmIcon(Window window) {
        Property prop = window.getProperty(Atom._NET_WM_ICON);
        if (prop == null || prop.data == null) return null;
        int totalInts = prop.data.capacity() / 4;
        if (totalInts < 3) return null;

        int bestOffset = -1;
        int bestW = 0;
        int bestH = 0;
        int bestScore = Integer.MAX_VALUE;
        int idx = 0;
        while (idx + 2 <= totalInts) {
            int w = prop.getInt(idx);
            int h = prop.getInt(idx + 1);
            if (w <= 0 || h <= 0 || w > 512 || h > 512) break;
            long count = (long) w * (long) h;
            if (idx + 2 + count > totalInts) break;
            // Prefer icons near 48x48 (sharp in Task Manager / Active Windows without huge allocations)
            int score = Math.abs(Math.max(w, h) - 48);
            if (score < bestScore) {
                bestScore = score;
                bestOffset = idx + 2;
                bestW = w;
                bestH = h;
            }
            idx += 2 + (int) count;
        }
        if (bestOffset < 0) return null;
        int[] pixels = new int[bestW * bestH];
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] = prop.getInt(bestOffset + i);
        }
        return Bitmap.createBitmap(pixels, bestW, bestH, Bitmap.Config.ARGB_8888);
    }
}
