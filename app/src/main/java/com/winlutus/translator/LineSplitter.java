package com.winlutus.translator;

/** Splits a translation into as many lines as the original text had, all about equally wide. */
final class LineSplitter {
    interface Measure {
        float width(String text);
    }

    /** Fewer characters per line than this leave torn-off words; the text then takes fewer lines. */
    private static final int MIN_LINE_CHARS = 12;

    private LineSplitter() {}

    /** At most count lines, fewer for a short text; null when the text has no spaces to split at. */
    static String[] split(String text, int count, Measure measure) {
        String clean = text.trim().replaceAll("\\s+", " ");
        if (clean.isEmpty()) return null;
        String[] words = clean.split(" ");
        int n = words.length;
        if (n == 1 && clean.length() > MIN_LINE_CHARS * 2) return null;
        int lines = Math.max(1, Math.min(count, Math.min(clean.length() / MIN_LINE_CHARS, (n + 1) / 2)));
        if (lines == 1) return new String[]{clean};

        float space = measure.width("a a") - measure.width("aa");
        float[] end = new float[n + 1];
        for (int i = 0; i < n; i++) end[i + 1] = end[i] + measure.width(words[i]) + space;
        float even = end[n] / lines;

        // best[l][i]: lowest cost of the first i words on l lines.
        double[][] best = new double[lines + 1][n + 1];
        int[][] from = new int[lines + 1][n + 1];
        for (double[] row : best) java.util.Arrays.fill(row, Double.MAX_VALUE);
        best[0][0] = 0;
        for (int l = 1; l <= lines; l++) {
            for (int i = l; i <= n - (lines - l); i++) {
                for (int j = l - 1; j < i; j++) {
                    if (best[l - 1][j] == Double.MAX_VALUE) continue;
                    double off = (end[i] - end[j] - space) / even - 1;
                    // A line that is too long makes the whole text smaller; one that is too short does not.
                    double cost = best[l - 1][j] + off * off * (off > 0 ? 3 : 1);
                    if (i < n) cost -= breakBonus(words[i - 1]);
                    if (cost < best[l][i]) {
                        best[l][i] = cost;
                        from[l][i] = j;
                    }
                }
            }
        }
        String[] out = new String[lines];
        for (int l = lines, i = n; l > 0; l--) {
            int j = from[l][i];
            out[l - 1] = String.join(" ", java.util.Arrays.copyOfRange(words, j, i));
            i = j;
        }
        return out;
    }

    /** Lines read better when they end where a sentence or a part of one does. */
    private static double breakBonus(String word) {
        char c = word.charAt(word.length() - 1);
        if ((c == '"' || c == '\'' || c == ')' || c == '\u201d') && word.length() > 1) c = word.charAt(word.length() - 2);
        if (c == '.' || c == '!' || c == '?' || c == '\u2026') return 0.06;
        return c == ',' || c == ';' || c == ':' ? 0.03 : 0;
    }
}
