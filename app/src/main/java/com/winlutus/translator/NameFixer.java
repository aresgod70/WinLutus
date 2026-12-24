package com.winlutus.translator;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Puts the name list's spelling back into a translation. Small offline models spell a name
 * differently on every line ("Louina", "Ruina", "Luna" for ルイナ); when the source line holds a
 * listed name and the answer lacks its English form, the capitalized span (up to three words)
 * closest to it by edit distance is replaced.
 */
final class NameFixer {
    private static final Pattern WORD = Pattern.compile("[A-Za-z][A-Za-z'\\-]*");
    private static final Pattern NEXT_WORD = Pattern.compile("^[ \\-][A-Za-z][A-Za-z']*");

    private NameFixer() {}

    static String fix(String out, Map<String, String> hits) {
        if (out == null || out.isEmpty() || hits == null || hits.isEmpty()) return out;
        for (Map.Entry<String, String> e : hits.entrySet()) {
            String en = e.getValue();
            if (en == null || en.isEmpty()) continue;
            if (out.toLowerCase(Locale.ROOT).contains(en.toLowerCase(Locale.ROOT))) continue;
            String target = lettersOnly(en);
            if (target.length() < 2) continue;
            int maxDist = Math.max(1, Math.round(target.length() * 0.4f));
            int bestDist = Integer.MAX_VALUE, bestStart = -1, bestEnd = -1;
            Matcher m = WORD.matcher(out);
            while (m.find()) {
                if (!Character.isUpperCase(m.group().charAt(0))) continue;
                int end = m.end();
                for (int words = 0; words < 3; words++) {
                    String cand = lettersOnly(out.substring(m.start(), end));
                    if (cand.isEmpty() || !sameSound(cand.charAt(0), target.charAt(0))) break;
                    int d = distance(cand, target);
                    if (d <= maxDist && d < bestDist) {
                        bestDist = d;
                        bestStart = m.start();
                        bestEnd = end;
                    }
                    Matcher nx = NEXT_WORD.matcher(out.substring(end));
                    if (!nx.find()) break;
                    end += nx.end();
                }
            }
            if (bestStart >= 0) {
                out = out.replace(out.substring(bestStart, bestEnd), en);
            }
        }
        return out;
    }

    /** First letters must agree, allowing the usual romanization swaps (ル = ru/lu, ク = ku/cu...). */
    private static boolean sameSound(char a, char b) {
        if (a == b) return true;
        String[] groups = {"rl", "bv", "ckq", "hf", "iy"};
        for (String g : groups) {
            if (g.indexOf(a) >= 0 && g.indexOf(b) >= 0) return true;
        }
        return false;
    }

    private static String lettersOnly(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = Character.toLowerCase(s.charAt(i));
            if (c >= 'a' && c <= 'z') sb.append(c);
        }
        return sb.toString();
    }

    private static int distance(String a, String b) {
        int[] d = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) d[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int prev = d[0];
            d[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int tmp = d[j];
                d[j] = Math.min(Math.min(d[j] + 1, d[j - 1] + 1), prev + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
                prev = tmp;
            }
        }
        return d[b.length()];
    }
}
