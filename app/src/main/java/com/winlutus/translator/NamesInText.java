package com.winlutus.translator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes the English of the user's name list into a Japanese line ("都が、微笑む。" -> "Miyakoが、微笑む。"), for
 * the small offline model, which reads names like 都 or 天 as plain words. Only where the name stands on its
 * own: not in 都合 or 天気, but before a particle, さん/くん, 先輩, punctuation or another listed name.
 */
final class NamesInText {
    private static final String[] TITLES = {"先輩", "後輩", "先生", "会長", "部長", "主任", "市長", "隊長", "様", "君", "氏",
        "達", "兄", "姉", "殿", "家", "以外", "自身", "本人", "同様"};
    /** What follows a one-kanji name; other kana make it a word (翔ける). */
    private static final Pattern AFTER_SHORT_NAME =
        Pattern.compile("[はがをにのともへでやかなよねっだじ]|さん|くん|ちゃん|たち|さま|どの|せんぱい");
    /** "この都" (this city), "ノ天" */
    private static final Pattern BEFORE_WORD = Pattern.compile("[こそあど]の$|[ァ-ヺ]$");

    private NamesInText() {}

    static String apply(String text, Map<String, String> names) {
        if (text == null || text.isEmpty() || names == null || names.isEmpty()) return text;
        List<String> keys = new ArrayList<>(names.keySet());
        Collections.sort(keys, (a, b) -> b.length() - a.length());
        List<Integer> starts = new ArrayList<>();
        List<String> found = new ArrayList<>();
        for (int i = 0; i < text.length(); ) {
            String hit = null;
            for (String key : keys) {
                if (!key.isEmpty() && text.startsWith(key, i)) {
                    hit = key;
                    break;
                }
            }
            if (hit != null) {
                starts.add(i);
                found.add(hit);
            }
            i += hit != null ? hit.length() : 1;
        }

        StringBuilder out = new StringBuilder();
        int last = 0;
        boolean replacedBefore = false;
        for (int n = 0; n < found.size(); n++) {
            String key = found.get(n);
            int start = starts.get(n), end = start + key.length();
            boolean nameBefore = n > 0 && starts.get(n - 1) + found.get(n - 1).length() == start;
            boolean nameAfter = n + 1 < found.size() && starts.get(n + 1) == end;
            boolean replace = standsAlone(text, key, start, end, nameBefore, nameAfter);
            if (replace) {
                out.append(text, last, start);
                if (nameBefore && replacedBefore) out.append(' ');
                out.append(names.get(key));
                last = end;
            }
            replacedBefore = replace;
        }
        return out.append(text, last, text.length()).toString();
    }

    private static boolean standsAlone(String text, String key, int start, int end, boolean nameBefore, boolean nameAfter) {
        char first = key.charAt(0), finalChar = key.charAt(key.length() - 1);
        if (start > 0 && !nameBefore) {
            char before = text.charAt(start - 1);
            if (isKanji(first) && isKanji(before) || isKatakana(first) && isKatakana(before)) return false;
            if (key.length() <= 2 && isHiragana(first) && isHiragana(before)) return false;
        }
        if (key.length() == 1 && BEFORE_WORD.matcher(text.substring(0, start)).find()) return false;
        if (end == text.length() || nameAfter) return true;
        char after = text.charAt(end);
        // A drawn-out name (ココロー, イーリスゥッ) still is one.
        if (isKatakana(finalChar) && isKatakana(after) && "ァィゥェォッー".indexOf(after) < 0) return false;
        if (isKanji(finalChar) && isKanji(after)) {
            for (String title : TITLES) if (text.startsWith(title, end)) return true;
            return false;
        }
        if (isHiragana(after) && (key.length() == 1 || isHiragana(finalChar))) {
            Matcher m = AFTER_SHORT_NAME.matcher(text);
            return m.region(end, text.length()).lookingAt();
        }
        return true;
    }

    private static boolean isKanji(char c) {
        return c >= '\u4e00' && c <= '\u9fff' || c == '々';
    }

    private static boolean isKatakana(char c) {
        return c >= '\u30a1' && c <= '\u30fa' || c == 'ー';
    }

    private static boolean isHiragana(char c) {
        return c >= '\u3041' && c <= '\u3096';
    }
}
