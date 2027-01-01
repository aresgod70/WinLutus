package com.winlutus.translator;

/**
 * Sample points on the letters of a shown line, to tell whether that text is still on screen. A picture
 * moving behind the text changes everything around the letters but not the letters; another text in the
 * same place covers only some of the points.
 */
final class LetterPoints {
    /** What became of the texts under the shown boxes. */
    static final int UNKNOWN = 0, HELD = 1, PARTLY = 2, GONE = 3;

    interface Frame {
        int pixel(int x, int y);
    }

    private static final int MAX_POINTS = 220;
    private static final int MIN_POINTS = 24;
    /** Distance from the text color up to which a pixel counts as letter (its color may be cleaned up). */
    private static final int LETTER = 70;
    /** Distance from the letters' real color, once known. */
    private static final int EXACT = 24;
    private static final int SAME = 40;
    private static final float HELD_SHARE = 0.65f;
    /** Through the box some points lie under the edges of the translation's letters. */
    private static final float HELD_SHARE_THROUGH_BOX = 0.6f;
    private static final int MAX_STROKE = 20;

    private final int[] xs, ys, colors;

    private LetterPoints(int[] xs, int[] ys, int[] colors) {
        this.xs = xs;
        this.ys = ys;
        this.colors = colors;
    }

    /** pixels: w x h starting at left, top of the frame. Null when too few letter pixels are found. */
    static LetterPoints find(int[] pixels, int w, int h, int left, int top, int textColor) {
        if (w < 8 || h < 8) return null;
        int longest = Math.max(4, Math.min(MAX_STROKE, h / 3));
        boolean[] near = new boolean[w * h];
        for (int i = 0; i < near.length; i++) near[i] = TextColorPicker.distance(pixels[i], textColor) <= LETTER;
        int exact = commonColor(pixels, near, w, h, longest);
        for (int i = 0; i < near.length; i++) near[i] = TextColorPicker.distance(pixels[i], exact) <= EXACT;
        int[] found = new int[w * h];
        int count = 0;
        for (int pass = 0; pass < 2 && count < MIN_POINTS; pass++) {
            // First only pixels inside a stroke; its edges are blended with what is behind.
            count = 0;
            for (int y = 1; y < h - 1; y++) {
                for (int x = 1; x < w - 1; x++) {
                    int i = y * w + x;
                    if (!near[i]) continue;
                    if (pass == 0 && !(near[i - 1] && near[i + 1] && near[i - w] && near[i + w])) continue;
                    if (isThin(near, i, x, w, 1, longest) || isThin(near, i, y, h, w, longest)) found[count++] = i;
                }
            }
        }
        if (count < MIN_POINTS) return null;
        int n = Math.min(MAX_POINTS, count);
        int[] xs = new int[n], ys = new int[n], colors = new int[n];
        for (int k = 0; k < n; k++) {
            // Spread over the whole text; the odd step keeps them from lining up in one row of a letter.
            int i = found[(int)((long)k * count / n)];
            xs[k] = left + i % w;
            ys[k] = top + i / w;
            colors[k] = pixels[i];
        }
        return new LetterPoints(xs, ys, colors);
    }

    /** The color most of the thin strokes near the text color have: the text before it was cleaned up. */
    private static int commonColor(int[] pixels, boolean[] near, int w, int h, int longest) {
        int[] counts = new int[4096];
        int best = 0;
        for (int pass = 0; pass < 2; pass++) {
            long red = 0, green = 0, blue = 0, count = 0;
            for (int i = 0; i < near.length; i++) {
                if (!near[i] || !(isThin(near, i, i % w, w, 1, longest) || isThin(near, i, i / w, h, w, longest))) continue;
                int c = pixels[i], bin = ((c >>> 12) & 0xf00) | ((c >>> 8) & 0xf0) | ((c >>> 4) & 0xf);
                if (pass == 0) {
                    if (++counts[bin] > counts[best]) best = bin;
                }
                else if (bin == best) {
                    red += (c >>> 16) & 0xff;
                    green += (c >>> 8) & 0xff;
                    blue += c & 0xff;
                    count++;
                }
            }
            if (pass == 1 && count > 0) return (int)(red / count) << 16 | (int)(green / count) << 8 | (int)(blue / count);
        }
        return 0;
    }

    private static boolean isThin(boolean[] near, int i, int at, int length, int next, int longest) {
        int before = 1, after = 1;
        while (before <= longest && at - before >= 0 && near[i - before * next]) before++;
        while (before + after <= longest + 1 && at + after < length && near[i + after * next]) after++;
        return before + after - 1 <= longest;
    }

    /** True when the letters are still there in a frame without our boxes. */
    boolean heldIn(Frame frame) {
        int same = 0;
        for (int k = 0; k < xs.length; k++) {
            if (TextColorPicker.distance(frame.pixel(xs[k], ys[k]), colors[k]) <= SAME) same++;
        }
        return same >= xs.length * HELD_SHARE;
    }

    /**
     * For a frame where the text was read again as the same: only the points that kept their color, which
     * leaves out those on the picture. Null when too few are left.
     */
    LetterPoints refined(Frame frame) {
        int n = 0;
        int[] x = new int[xs.length], y = new int[xs.length], c = new int[xs.length];
        for (int k = 0; k < xs.length; k++) {
            if (TextColorPicker.distance(frame.pixel(xs[k], ys[k]), colors[k]) > SAME) continue;
            x[n] = xs[k];
            y[n] = ys[k];
            c[n++] = colors[k];
        }
        if (n == xs.length) return this;
        if (n < MIN_POINTS) return null;
        return new LetterPoints(java.util.Arrays.copyOf(x, n), java.util.Arrays.copyOf(y, n), java.util.Arrays.copyOf(c, n));
    }

    /**
     * The same, seen through our box of this color: HELD, GONE, or UNKNOWN when the translation covers
     * too many points.
     */
    int seenThrough(Frame frame, int boxColor) {
        float alpha = (boxColor >>> 24) / 255f;
        float rest = 1 - alpha;
        if (rest < 0.08f) return UNKNOWN;
        float tolerance = Math.max(4, SAME * rest);
        int visible = 0, same = 0;
        for (int k = 0; k < xs.length; k++) {
            int now = frame.pixel(xs[k], ys[k]);
            boolean covered = false, equal = true;
            for (int shift = 0; shift <= 16; shift += 8) {
                float box = alpha * ((boxColor >>> shift) & 0xff);
                int value = (now >>> shift) & 0xff;
                // No picture behind the box can give this: a letter of the translation.
                if (value < box - 6 || value > box + rest * 255 + 6) covered = true;
                if (Math.abs(value - box - rest * ((colors[k] >>> shift) & 0xff)) > tolerance) equal = false;
            }
            if (covered) continue;
            visible++;
            if (equal) same++;
        }
        if (visible < MIN_POINTS) return UNKNOWN;
        return same >= visible * HELD_SHARE_THROUGH_BOX ? HELD : GONE;
    }
}
