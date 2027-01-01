package com.winlutus.translator;

/**
 * Finds the color a line of game text is drawn in, and a box color it stays readable on.
 *
 * Game text often has an outline, so neither "the darkest pixels" nor "the opposite of the background"
 * is right: white text with a dark outline over a bright sky has dark pixels, but reads as white. Pixels
 * connected to the edge of the box through background colors are outside the letters. When what lies just
 * inside a letter's edge is closed off from the outside nearly everywhere, that edge is an outline and the
 * closed-off part is the text. Letters in two colors are an outline or shadow and the text: the text is the
 * color lying deeper inside.
 */
final class TextColorPicker {
    static final int DARK_TEXT = 0xFF14161A;
    static final int WHITE_TEXT = 0xFFFFFFFF;
    /** A pixel this far from the background color (in any channel) belongs to the letters. */
    private static final int DIFFERENT = 60;
    /** Share of letter edges with a closed-off inside from which the text counts as outlined. */
    private static final float OUTLINED = 0.62f;
    /** Minimum brightness difference between the text and its box. */
    private static final int CONTRAST = 120;
    private static final int MIN_PIXELS = 12;
    /** Letters have a second color when this share of their pixels is this far from any blend. */
    private static final float SECOND_COLOR = 0.12f;
    private static final int OFF_BLEND = 40;
    /** Below this share of background-colored pixels along the edge, the text lies on a picture. */
    private static final float PLAIN_EDGE = 0.95f;
    /** Colors this close belong to one stroke. */
    private static final int SAME_STROKE = 36;
    /** An outline's inside holds at least this many pixels for each of its own. */
    private static final float FILLED = 0.15f;
    /** Blends up to this far from an outline's color still close it. */
    private static final int BARRIER = 90;
    /** Widest letter stroke, in pixels. */
    private static final int MAX_STROKE = 16;

    private TextColorPicker() {}

    /**
     * pixels: the text box with a few pixels of margin, row by row. boxColor: the average color around it.
     * Returns {box color (alpha of boxColor kept), text color}.
     */
    static int[] pick(int[] pixels, int w, int h, int boxColor) {
        int text = w >= 8 && h >= 8 ? textColor(pixels, w, h) : 0;
        if (text == 0) return new int[]{boxColor, luma(boxColor) > 165 ? DARK_TEXT : WHITE_TEXT};
        return new int[]{readableBox(boxColor, text), text};
    }

    /** The text color, or 0 when it cannot be told apart from the background. */
    static int textColor(int[] pixels, int w, int h) {
        int n = w * h;
        int bg = edgeColor(pixels, w, h);
        if (edgeShare(pixels, w, h, bg) < PLAIN_EDGE) {
            // No single background color: parts of the picture would count as letters.
            int stroke = strokeColor(pixels, w, h);
            if (stroke != 0) return cleanUp(stroke);
        }
        boolean[] letter = new boolean[n];
        for (int i = 0; i < n; i++) letter[i] = distance(pixels[i], bg) > DIFFERENT;

        // Background reachable from the edge of the box; depth 0. Letters get their distance to it.
        int[] queue = new int[n];
        int[] depth = new int[n];
        java.util.Arrays.fill(depth, -1);
        int tail = 0;
        for (int i = 0; i < n; i++) {
            int x = i % w, y = i / w;
            if ((x == 0 || y == 0 || x == w - 1 || y == h - 1) && !letter[i]) {
                depth[i] = 0;
                queue[tail++] = i;
            }
        }
        for (int head = 0; head < tail; head++) {
            int i = queue[head], x = i % w;
            if (x > 0) tail = flood(i - 1, letter, depth, queue, tail);
            if (x < w - 1) tail = flood(i + 1, letter, depth, queue, tail);
            if (i >= w) tail = flood(i - w, letter, depth, queue, tail);
            if (i < n - w) tail = flood(i + w, letter, depth, queue, tail);
        }
        boolean outlined = isOutlined(letter, depth, w, h);

        // Distance from the outside, through letters and closed-off parts alike.
        for (int head = 0; head < tail; head++) {
            int i = queue[head], x = i % w;
            if (x > 0) tail = step(i - 1, i, depth, queue, tail);
            if (x < w - 1) tail = step(i + 1, i, depth, queue, tail);
            if (i >= w) tail = step(i - w, i, depth, queue, tail);
            if (i < n - w) tail = step(i + w, i, depth, queue, tail);
        }

        // The letters' color as seen from outside: the outline when there is one, else the text itself.
        boolean[] use = new boolean[n];
        int letters = 0;
        for (int i = 0; i < n; i++) {
            use[i] = letter[i] && depth[i] > 0 && depth[i] <= 2;
            if (letter[i] && depth[i] > 0) letters++;
        }
        if (letters < MIN_PIXELS) return 0;
        int outer = farthest(pixels, use, bg);
        if (outlined) {
            for (int i = 0; i < n; i++) use[i] = depth[i] > 0;
            return cleanUp(farthest(pixels, use, outer));
        }

        // Pixels that are no blend of that color and the background: a second color in the letters.
        int second = 0;
        for (int i = 0; i < n; i++) {
            use[i] = letter[i] && depth[i] > 0 && distanceToBlend(pixels[i], bg, outer) > OFF_BLEND;
            if (use[i]) second++;
        }
        if (second < Math.max(MIN_PIXELS, letters * SECOND_COLOR)) return cleanUp(outer);
        int inner = farthest(pixels, use, outer);
        // The text is the one lying deeper; a drop shadow is as deep as its text, and darker.
        float difference = averageDepth(pixels, depth, inner) - averageDepth(pixels, depth, outer);
        if (Math.abs(difference) < 0.25f) difference = luma(inner) - luma(outer);
        return cleanUp(difference >= 0 ? inner : outer);
    }

    /**
     * The color of the letters on a picture: letters are thin strokes that all have one color, while thin
     * details of a picture come in many. An outline is thin and has one color as well, but it borders on
     * the picture, and the text inside it only on the outline. 0 when no color stands out.
     */
    private static int strokeColor(int[] pixels, int w, int h) {
        int n = w * h;
        int longest = Math.max(4, Math.min(MAX_STROKE, h / 4));
        boolean[] thin = new boolean[n];
        int[] bins = new int[4096];
        int total = 0;
        for (int i = 0; i < n; i++) {
            int x = i % w, y = i / w;
            thin[i] = isThin(pixels, i, x, w, 1, longest) || isThin(pixels, i, y, h, w, longest);
            if (!thin[i]) continue;
            bins[bin(pixels[i])]++;
            total++;
        }
        if (total < MIN_PIXELS * 4) return 0;
        int first = mainColor(pixels, thin, bins);
        int firstCount = countNear(pixels, thin, first);
        if (firstCount < total * 0.15f) return 0;

        // The main color of what the first one shuts in: the text when the first is an outline, or else
        // what shows in the gaps of the letters. Text is shut in more than its outline or its gaps are.
        boolean[] inside = shutIn(pixels, w, h, first);
        bins = new int[4096];
        int insideTotal = 0;
        for (int i = 0; i < n; i++) {
            if (!inside[i]) continue;
            bins[bin(pixels[i])]++;
            insideTotal++;
        }
        if (insideTotal < MIN_PIXELS * 2) return first;
        int second = mainColor(pixels, inside, bins);
        int secondCount = countNear(pixels, inside, second);
        if (secondCount < firstCount * FILLED || secondCount < insideTotal * 0.25f) return first;
        float secondShare = share(pixels, inside, thin, second);
        float firstShare = share(pixels, shutIn(pixels, w, h, second), thin, first);
        return secondShare > 0.5f && secondShare > firstShare ? second : first;
    }

    /** Share of the strokes in one color that are shut in. */
    private static float share(int[] pixels, boolean[] inside, boolean[] thin, int color) {
        int in = 0, all = 0;
        for (int i = 0; i < pixels.length; i++) {
            if (!inside[i] && !thin[i] || distance(pixels[i], color) > 26) continue;
            all++;
            if (inside[i]) in++;
        }
        return all > 0 ? in / (float)all : 0;
    }

    /** True when the pixel's color goes on for 2 to longest pixels along a line and ends on both sides. */
    private static boolean isThin(int[] pixels, int i, int at, int length, int next, int longest) {
        int before = 1, after = 1;
        while (before <= longest && at - before >= 0 && distance(pixels[i - before * next], pixels[i]) <= SAME_STROKE) before++;
        if (before > longest || at - before < 0) return false;
        while (before + after <= longest + 1 && at + after < length
            && distance(pixels[i + after * next], pixels[i]) <= SAME_STROKE) after++;
        int run = before + after - 1;
        return at + after < length && run >= 2 && run <= longest;
    }

    private static int bin(int color) {
        return ((color >>> 12) & 0xf00) | ((color >>> 8) & 0xf0) | ((color >>> 4) & 0xf);
    }

    /** The most common color of the used pixels. */
    private static int mainColor(int[] pixels, boolean[] use, int[] bins) {
        int best = -1, bestCount = 0;
        for (int b = 0; b < bins.length; b++) {
            if (bins[b] == 0) continue;
            int r = b >> 8, g = (b >> 4) & 15, c = b & 15;
            int count = bins[b]; // counted twice: the middle of the cluster, not one beside it
            for (int nr = Math.max(0, r - 1); nr <= Math.min(15, r + 1); nr++)
                for (int ng = Math.max(0, g - 1); ng <= Math.min(15, g + 1); ng++)
                    for (int nc = Math.max(0, c - 1); nc <= Math.min(15, c + 1); nc++)
                        count += bins[(nr << 8) | (ng << 4) | nc];
            if (count > bestCount) { bestCount = count; best = b; }
        }
        if (best < 0) return 0;
        int center = ((best >> 8) * 17 << 16) | (((best >> 4) & 15) * 17 << 8) | (best & 15) * 17;
        int[][] histogram = new int[3][256];
        int count = 0;
        for (int i = 0; i < pixels.length; i++) {
            if (!use[i] || distance(pixels[i], center) > 26) continue;
            add(histogram, pixels[i]);
            count++;
        }
        return count > 0 ? median(histogram, count) : 0;
    }

    private static int countNear(int[] pixels, boolean[] use, int color) {
        int count = 0;
        for (int i = 0; i < pixels.length; i++) if (use[i] && distance(pixels[i], color) <= 26) count++;
        return count;
    }

    /** Pixels of other colors that cannot be reached from the edge without crossing the given color. */
    private static boolean[] shutIn(int[] pixels, int w, int h, int color) {
        int n = w * h, tail = 0;
        boolean[] inside = new boolean[n];
        int[] queue = new int[n];
        for (int i = 0; i < n; i++) inside[i] = distance(pixels[i], color) > BARRIER;
        for (int i = 0; i < n; i++) {
            int x = i % w, y = i / w;
            if (inside[i] && (x == 0 || y == 0 || x == w - 1 || y == h - 1)) {
                inside[i] = false;
                queue[tail++] = i;
            }
        }
        for (int head = 0; head < tail; head++) {
            int i = queue[head], x = i % w;
            if (x > 0 && inside[i - 1]) { inside[i - 1] = false; queue[tail++] = i - 1; }
            if (x < w - 1 && inside[i + 1]) { inside[i + 1] = false; queue[tail++] = i + 1; }
            if (i >= w && inside[i - w]) { inside[i - w] = false; queue[tail++] = i - w; }
            if (i < n - w && inside[i + w]) { inside[i + w] = false; queue[tail++] = i + w; }
        }
        return inside;
    }

    /** Share of the pixels of the two outermost rows and columns that have the background color. */
    private static float edgeShare(int[] pixels, int w, int h, int bg) {
        int same = 0, count = 0;
        for (int i = 0; i < pixels.length; i++) {
            int x = i % w, y = i / w;
            if (y >= 2 && y < h - 2 && x >= 2 && x < w - 2) continue;
            count++;
            if (distance(pixels[i], bg) <= DIFFERENT) same++;
        }
        return same / (float)count;
    }

    /** Median of the quarter of the used pixels farthest from a color, so blended edges don't count. */
    private static int farthest(int[] pixels, boolean[] use, int from) {
        int[] counts = new int[256];
        int total = 0;
        for (int i = 0; i < pixels.length; i++) {
            if (!use[i]) continue;
            counts[distance(pixels[i], from)]++;
            total++;
        }
        int limit = 255, sum = 0, wanted = Math.max(1, total / 4);
        while (limit > 0 && (sum += counts[limit]) < wanted) limit--;
        int[][] histogram = new int[3][256];
        int picked = 0;
        for (int i = 0; i < pixels.length; i++) {
            if (!use[i] || distance(pixels[i], from) < limit) continue;
            add(histogram, pixels[i]);
            picked++;
        }
        return median(histogram, picked);
    }

    private static float averageDepth(int[] pixels, int[] depth, int color) {
        long sum = 0;
        int count = 0;
        for (int i = 0; i < pixels.length; i++) {
            if (depth[i] <= 0 || distance(pixels[i], color) > DIFFERENT) continue;
            sum += depth[i];
            count++;
        }
        return count > 0 ? sum / (float)count : 0;
    }

    /** How far a color is from every mix of two others. */
    private static float distanceToBlend(int color, int a, int b) {
        float ar = (a >>> 16) & 0xff, ag = (a >>> 8) & 0xff, ab = a & 0xff;
        float dr = ((b >>> 16) & 0xff) - ar, dg = ((b >>> 8) & 0xff) - ag, db = (b & 0xff) - ab;
        float pr = ((color >>> 16) & 0xff) - ar, pg = ((color >>> 8) & 0xff) - ag, pb = (color & 0xff) - ab;
        float length = dr * dr + dg * dg + db * db;
        float t = length > 0 ? Math.max(0, Math.min(1, (pr * dr + pg * dg + pb * db) / length)) : 0;
        return Math.max(Math.abs(pr - t * dr), Math.max(Math.abs(pg - t * dg), Math.abs(pb - t * db)));
    }

    private static int flood(int i, boolean[] letter, int[] depth, int[] queue, int tail) {
        if (letter[i] || depth[i] >= 0) return tail;
        depth[i] = 0;
        queue[tail] = i;
        return tail + 1;
    }

    private static int step(int i, int from, int[] depth, int[] queue, int tail) {
        if (depth[i] >= 0) return tail;
        depth[i] = depth[from] + 1;
        queue[tail] = i;
        return tail + 1;
    }

    /** True when crossing a letter edge from the outside mostly leads into a closed-off part. */
    private static boolean isOutlined(boolean[] letter, int[] depth, int w, int h) {
        int edges = 0, closed = 0;
        for (int pass = 0; pass < 2; pass++) {
            int lines = pass == 0 ? h : w, length = pass == 0 ? w : h;
            int next = pass == 0 ? 1 : w, line = pass == 0 ? w : 1;
            for (int l = 0; l < lines; l++) {
                int start = -1;
                for (int p = 0; p < length; p++) {
                    int i = l * line + p * next;
                    if (letter[i]) {
                        if (start < 0) start = p;
                        continue;
                    }
                    if (start > 0) {
                        boolean before = depth[l * line + (start - 1) * next] == 0;
                        boolean after = depth[i] == 0;
                        if (before || after) edges++;
                        if (before != after) closed++;
                    }
                    start = -1;
                }
            }
        }
        return edges >= 20 && closed > edges * OUTLINED;
    }

    /** Median color of the two outermost rows and columns. */
    private static int edgeColor(int[] pixels, int w, int h) {
        int[][] histogram = new int[3][256];
        int count = 0;
        for (int y = 0; y < h; y++) {
            boolean row = y < 2 || y >= h - 2;
            for (int x = 0; x < w; x++) {
                if (!row && x >= 2 && x < w - 2) continue;
                add(histogram, pixels[y * w + x]);
                count++;
            }
        }
        return median(histogram, count);
    }

    private static void add(int[][] histogram, int color) {
        histogram[0][(color >>> 16) & 0xff]++;
        histogram[1][(color >>> 8) & 0xff]++;
        histogram[2][color & 0xff]++;
    }

    private static int median(int[][] histogram, int count) {
        int color = 0xff;
        for (int[] channel : histogram) {
            int sum = 0, value = 0;
            while (value < 255 && (sum += channel[value]) * 2 < count) value++;
            color = (color << 8) | value;
        }
        return color;
    }

    /** Thin letters are blended with what is around them: grayish white and black become clean ones. */
    private static int cleanUp(int color) {
        int r = (color >>> 16) & 0xff, g = (color >>> 8) & 0xff, b = color & 0xff;
        int spread = Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b));
        int luma = luma(color);
        if (spread <= 28 && luma >= 185) return WHITE_TEXT;
        if (spread <= 40 && luma <= 80) return DARK_TEXT;
        return color | 0xff000000;
    }

    /** The box color, made darker or lighter when the text would not stand out on it. */
    private static int readableBox(int box, int text) {
        int boxLuma = luma(box), textLuma = luma(text);
        if (Math.abs(boxLuma - textLuma) >= CONTRAST) return box;
        int alpha = box & 0xff000000;
        int r = (box >>> 16) & 0xff, g = (box >>> 8) & 0xff, b = box & 0xff;
        if (textLuma >= 128) {
            float scale = Math.max(0, textLuma - CONTRAST) / (float)Math.max(1, boxLuma);
            if (scale > 1) scale = 1;
            return alpha | ((int)(r * scale) << 16) | ((int)(g * scale) << 8) | (int)(b * scale);
        }
        float mix = Math.min(1, (textLuma + CONTRAST - boxLuma) / (float)Math.max(1, 255 - boxLuma));
        if (mix < 0) mix = 0;
        return alpha | ((int)(r + (255 - r) * mix) << 16) | ((int)(g + (255 - g) * mix) << 8) | (int)(b + (255 - b) * mix);
    }

    static int distance(int a, int b) {
        int r = Math.abs(((a >>> 16) & 0xff) - ((b >>> 16) & 0xff));
        int g = Math.abs(((a >>> 8) & 0xff) - ((b >>> 8) & 0xff));
        int c = Math.abs((a & 0xff) - (b & 0xff));
        return Math.max(r, Math.max(g, c));
    }

    static int luma(int color) {
        return (((color >>> 16) & 0xff) * 299 + ((color >>> 8) & 0xff) * 587 + (color & 0xff) * 114) / 1000;
    }
}
