package com.winlator.html5;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;

/**
 * File names damaged by bad archive tools.
 *
 * Japanese file names damaged by an unzip tool that read the Shift-JIS bytes as
 * a DOS code page (CP437 or CP850) and saved them as Unicode: 床 turns into "Å¦".
 * Box-drawing characters were replaced with look-alikes such as + - = i ¦ ¯,
 * Greek letters and symbols with a "best fit" letter (Ω → O, ⁿ → n, ₧ → P), and
 * '|' with '_', so a name is compared byte by byte with those choices allowed.
 *
 * Some copies went one step further and turned such a damaged name back
 * into Shift-JIS: a damaged second byte stays as its stand-in (の 82 CC →
 * み 82 DD, since ╠'s stand-in ¦ is DD in the code page), and a character
 * whose stand-in left no valid Shift-JIS pair became ・ (な → ・).
 *
 * Another tool left the Unix file mode on the end of some names:
 * "Plugin.js0000755" or "picture.png_0000755".
 */
final class Html5MojibakeNames {
    private static final String CP437 = "\u00c7\u00fc\u00e9\u00e2\u00e4\u00e0\u00e5\u00e7\u00ea\u00eb\u00e8\u00ef\u00ee\u00ec\u00c4\u00c5\u00c9\u00e6\u00c6\u00f4\u00f6\u00f2\u00fb\u00f9\u00ff\u00d6\u00dc\u00a2\u00a3\u00a5\u20a7\u0192\u00e1\u00ed\u00f3\u00fa\u00f1\u00d1\u00aa\u00ba\u00bf\u2310\u00ac\u00bd\u00bc\u00a1\u00ab\u00bb\u2591\u2592\u2593\u2502\u2524\u2561\u2562\u2556\u2555\u2563\u2551\u2557\u255d\u255c\u255b\u2510\u2514\u2534\u252c\u251c\u2500\u253c\u255e\u255f\u255a\u2554\u2569\u2566\u2560\u2550\u256c\u2567\u2568\u2564\u2565\u2559\u2558\u2552\u2553\u256b\u256a\u2518\u250c\u2588\u2584\u258c\u2590\u2580\u03b1\u00df\u0393\u03c0\u03a3\u03c3\u00b5\u03c4\u03a6\u0398\u03a9\u03b4\u221e\u03c6\u03b5\u2229\u2261\u00b1\u2265\u2264\u2320\u2321\u00f7\u2248\u00b0\u2219\u00b7\u221a\u207f\u00b2\u25a0\u00a0";
    private static final String CP850 = "\u00c7\u00fc\u00e9\u00e2\u00e4\u00e0\u00e5\u00e7\u00ea\u00eb\u00e8\u00ef\u00ee\u00ec\u00c4\u00c5\u00c9\u00e6\u00c6\u00f4\u00f6\u00f2\u00fb\u00f9\u00ff\u00d6\u00dc\u00f8\u00a3\u00d8\u00d7\u0192\u00e1\u00ed\u00f3\u00fa\u00f1\u00d1\u00aa\u00ba\u00bf\u00ae\u00ac\u00bd\u00bc\u00a1\u00ab\u00bb\u2591\u2592\u2593\u2502\u2524\u00c1\u00c2\u00c0\u00a9\u2563\u2551\u2557\u255d\u00a2\u00a5\u2510\u2514\u2534\u252c\u251c\u2500\u253c\u00e3\u00c3\u255a\u2554\u2569\u2566\u2560\u2550\u256c\u00a4\u00f0\u00d0\u00ca\u00cb\u00c8\u0131\u00cd\u00ce\u00cf\u2518\u250c\u2588\u2584\u00a6\u00cc\u2580\u00d3\u00df\u00d4\u00d2\u00f5\u00d5\u00b5\u00fe\u00de\u00da\u00db\u00d9\u00fd\u00dd\u00af\u00b4\u00ad\u00b1\u2017\u00be\u00b6\u00a7\u00f7\u00b8\u00b0\u00a8\u00b7\u00b9\u00b3\u00b2\u25a0\u00a0";
    private static final String LOOK_ALIKES = "+-=i\u00a6\u00af_|";
    /** code page characters outside Latin-1 and the best-fit character Windows saves for them */
    private static final String BEST_FIT_FROM = "\u20a7\u2310\u03b1\u0393\u03c0\u03a3\u03c3\u03c4\u03a6\u0398\u03a9\u03b4\u221e\u03c6\u03b5\u2229\u2261\u2265\u2264\u2320\u2321\u2248\u2219\u221a\u207f\u25a0\u2017\u0131";
    private static final String BEST_FIT_TO   = "P\u00acaGpSstFTOd8fen===()~\u00b7vn\u00a6=i";
    private static final Charset SHIFT_JIS = findShiftJis();

    private Html5MojibakeNames() {}

    private static Charset findShiftJis() {
        for (String name : new String[]{"windows-31j", "Shift_JIS"}) {
            try {
                return Charset.forName(name);
            }
            catch (RuntimeException ignored) {}
        }
        return null;
    }

    /** the name a damaged copy shows for wanted is actual */
    static boolean matches(String wanted, String actual) {
        if (SHIFT_JIS == null || wanted == null || actual == null || isAscii(wanted)) return false;
        byte[] bytes = encode(wanted);
        if (bytes == null || bytes.length != actual.length()) return false;
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xff;
            char c = actual.charAt(i);
            if (b < 0x80) {
                if (c == b || (b == '|' && LOOK_ALIKES.indexOf(c) >= 0)) continue;
                return false;
            }
            char c437 = CP437.charAt(b - 0x80), c850 = CP850.charAt(b - 0x80);
            if (c == c437 || c == c850 || isStandIn(c437, c) || isStandIn(c850, c)) continue;
            return false;
        }
        return true;
    }

    /** actual is wanted with a file mode after it: "0000755" or "_0000755" */
    static boolean hasModeSuffix(String wanted, String actual) {
        if (wanted == null || actual == null || !actual.regionMatches(true, 0, wanted, 0, wanted.length())) return false;
        return isModeSuffix(actual, wanted.length());
    }

    /** name ends with a file mode after its first `start` characters */
    private static boolean isModeSuffix(String name, int start) {
        int length = name.length() - start;
        if (length == 8 && name.charAt(start) == '_') start++;
        else if (length != 7) return false;
        for (int i = start; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < '0' || c > '7') return false;
        }
        return true;
    }

    /** name looks like one with a file mode after it */
    static boolean endsWithMode(String name) {
        return name.length() > 8 && isModeSuffix(name, name.length() - 7);
    }

    /** c is what a name keeps for the code page character original, which Latin-1 lacks */
    private static boolean isStandIn(char original, char c) {
        if (original <= 0xff) return false;
        int i = BEST_FIT_FROM.indexOf(original);
        return (i >= 0 && BEST_FIT_TO.charAt(i) == c) || LOOK_ALIKES.indexOf(c) >= 0;
    }

    /** the entry of names a damaged copy uses for wanted, or null */
    static String find(String wanted, Iterable<String> names) {
        if (names == null || wanted == null || wanted.isEmpty()) return null;
        boolean ascii = isAscii(wanted);
        for (String name : names) {
            if (hasModeSuffix(wanted, name)) return name;
            if (!ascii && matches(wanted, name)) return name;
        }
        if (ascii || SHIFT_JIS == null) return null;
        // names turned back into Shift-JIS: the one needing the fewest ・
        byte[] wantedBytes = encode(wanted);
        if (wantedBytes == null) return null;
        String best = null;
        int bestCost = Integer.MAX_VALUE;
        boolean tie = false;
        for (String name : names) {
            if (isAscii(name)) continue;
            byte[] actual = encode(name);
            if (actual == null || actual.length < wantedBytes.length || actual.length > wantedBytes.length * 3 / 2 + 2) continue;
            int cost = reencodedCost(wantedBytes, actual);
            if (cost < 0) continue;
            if (cost < bestCost) {
                best = name;
                bestCost = cost;
                tie = false;
            }
            else if (cost == bestCost) tie = true;
        }
        return tie ? null : best;
    }

    /** bytes a code page character's stand-ins became when the name was turned back into bytes */
    private static final int[][] STAND_IN_BYTES = new int[128][];
    static {
        for (int b = 0x80; b <= 0xff; b++) {
            char original = CP437.charAt(b - 0x80);
            if (original <= 0xff) continue;
            StringBuilder chars = new StringBuilder(LOOK_ALIKES);
            int i = BEST_FIT_FROM.indexOf(original);
            if (i >= 0) chars.append(BEST_FIT_TO.charAt(i));
            java.util.ArrayList<Integer> bytes = new java.util.ArrayList<>();
            for (int k = 0; k < chars.length(); k++) {
                char c = chars.charAt(k);
                int at = CP437.indexOf(c);
                if (c < 0x80) bytes.add((int) c);
                else if (at >= 0) bytes.add(0x80 + at);
                else if (c == '\u00a6') bytes.add(0xdd);                     // ¦ → ▌
                else if (c == '\u00af') { bytes.add(0x2d); bytes.add(0x5f); bytes.add(0xc4); bytes.add(0xee); }
            }
            int[] list = new int[bytes.size()];
            for (int k = 0; k < list.length; k++) list[k] = bytes.get(k);
            STAND_IN_BYTES[b - 0x80] = list;
        }
    }

    private static boolean damaged(int b) {
        return b >= 0x80 && STAND_IN_BYTES[b - 0x80] != null;
    }

    private static boolean isStandInByte(int wanted, int actual) {
        if (wanted < 0x80) return false;
        int[] list = STAND_IN_BYTES[wanted - 0x80];
        if (list == null) return false;
        for (int b : list) if (b == actual) return true;
        return false;
    }

    /** how many ・ the damaged, re-encoded name actual needs to be wanted; -1 if it can't be */
    private static int reencodedCost(byte[] wanted, byte[] actual) {
        int n = wanted.length, m = actual.length, none = Integer.MAX_VALUE / 2;
        int[][] cost = new int[n + 1][m + 1];
        for (int i = n; i >= 0; i--) {
            for (int j = m; j >= 0; j--) {
                if (i == n && j == m) { cost[i][j] = 0; continue; }
                int best = none;
                if (i < n && j < m) {
                    int w = wanted[i] & 0xff, a = actual[j] & 0xff;
                    if (w == a || isStandInByte(w, a)) best = Math.min(best, cost[i + 1][j + 1]);
                }
                if (j + 1 < m && (actual[j] & 0xff) == 0x81 && (actual[j + 1] & 0xff) == 0x45 && i < n) {
                    int w = wanted[i] & 0xff;
                    if (i + 1 < n && (damaged(w) || damaged(wanted[i + 1] & 0xff))) best = Math.min(best, 1 + cost[i + 2][j + 2]);
                    if (damaged(w)) best = Math.min(best, 1 + cost[i + 1][j + 2]);
                }
                cost[i][j] = Math.min(best, none);
            }
        }
        return cost[0][0] >= none ? -1 : cost[0][0];
    }

    private static boolean isAscii(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) >= 0x80) return false;
        }
        return true;
    }

    private static byte[] encode(String text) {
        try {
            CharsetEncoder encoder = SHIFT_JIS.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
            ByteBuffer buffer = encoder.encode(CharBuffer.wrap(text));
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            return bytes;
        }
        catch (CharacterCodingException e) {
            return null;
        }
    }
}
