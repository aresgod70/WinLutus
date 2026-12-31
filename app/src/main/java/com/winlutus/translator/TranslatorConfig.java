package com.winlutus.translator;

import android.os.Environment;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared Screen Translator configuration persisted at /storage/emulated/0/Winlutus/translator/config.json
 * so WinLutus and all companion runtime APKs read the exact same settings.
 */
public final class TranslatorConfig {
    public static final String OCR_MEIKI = "meiki";
    public static final String OCR_MLKIT = "mlkit";

    public static final String BACKEND_MLKIT = "mlkit";
    public static final String BACKEND_HYMT2 = "hymt2";
    public static final String BACKEND_QWEN35 = "qwen35";
    public static final String BACKEND_GEMMA4 = "gemma4";
    public static final String BACKEND_LFM2 = "lfm2";
    public static final String BACKEND_GOOGLE = "google";
    public static final String BACKEND_DEEPL = "deepl";
    public static final String BACKEND_OPENAI = "openai";

    public boolean enabled = false;
    public String sourceLang = "ja";
    public String targetLang = "en";
    public String ocrEngine = OCR_MEIKI;
    public String backend = BACKEND_MLKIT;
    public String apiUrl = "https://api.openai.com/v1/chat/completions";
    public String apiKey = "";
    public String apiModel = "gpt-4o-mini";
    public String customPrompt = "";
    /** Send translated lines (source + result) to the user's own LAN server, for training. */
    public boolean sendLines = true;

    public static File getBaseDir() {
        File ext = Environment.getExternalStorageDirectory();
        File dir = new File(ext, "Winlutus/translator");
        if (!dir.isDirectory()) {
            File alt = new File(ext, "WinLutus/translator");
            if (alt.isDirectory()) return alt;
        }
        return dir;
    }

    public static File getMeikiModelDir() {
        return new File(getBaseDir(), "meiki-ja");
    }

    public static File getLlmBaseDir() {
        return new File(getBaseDir(), "llm");
    }

    public static boolean isLocalLlmBackend(String backend) {
        return BACKEND_HYMT2.equals(backend)
            || BACKEND_QWEN35.equals(backend)
            || BACKEND_GEMMA4.equals(backend)
            || BACKEND_LFM2.equals(backend);
    }

    private static final Pattern NAME_ENTRY = Pattern.compile("^\\s*(.+?)\\s*(?:->|=)\\s*(.+?)\\s*$");

    /** True for kana, kanji, hangul and full-width forms: text the target language cannot contain. */
    public static boolean hasCjk(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x3040 && c <= 0x30FF) || (c >= 0x3400 && c <= 0x9FFF) || (c >= 0xAC00 && c <= 0xD7AF)
                    || (c >= 0xF900 && c <= 0xFAFF) || (c >= 0xFF66 && c <= 0xFF9D)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Name list ("ルイナ = Luina" or "ルイナ -> Luina", one per line) from the per-game prompt and the
     * replacements box. Only entries whose source side is CJK count: those are names to keep the same
     * in every line, the rest stay prompt text / output replacements.
     */
    public static java.util.LinkedHashMap<String, String> parseNameList(String... texts) {
        java.util.LinkedHashMap<String, String> map = new java.util.LinkedHashMap<>();
        for (String text : texts) {
            if (text == null || text.isEmpty()) continue;
            for (String line : text.replace("\r\n", "\n").split("\n")) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#") || t.startsWith("//")) continue;
                Matcher m = NAME_ENTRY.matcher(t);
                if (!m.matches()) continue;
                String from = m.group(1), to = m.group(2);
                if (!hasCjk(from) || to.isEmpty() || hasCjk(to)) continue;
                map.put(from, to);
            }
        }
        return map;
    }

    /** The prompt text without its name-list lines (those go to the name list instead). */
    public static String stripNameList(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : text.replace("\r\n", "\n").split("\n")) {
            Matcher m = NAME_ENTRY.matcher(line.trim());
            if (m.matches() && hasCjk(m.group(1)) && !hasCjk(m.group(2))) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString().trim();
    }

    public static File getConfigFile() {
        return new File(getBaseDir(), "config.json");
    }

    public static File getReplacementsFile() {
        return new File(getBaseDir(), "replacements.txt");
    }

    public static File getGamePromptsFile() {
        return new File(getBaseDir(), "game_prompts.json");
    }

    public static File getTranslationRecordsDir() {
        return new File(Environment.getExternalStorageDirectory(), "Winlutus/translation");
    }

    public static File getTranslationRecordFile(String gameDisplayName, String gameKey) {
        String name = (gameDisplayName != null && !gameDisplayName.trim().isEmpty())
            ? gameDisplayName.trim()
            : normalizeGameKey(gameKey);
        if (name == null || name.isEmpty() || "This Game".equals(name)) name = "game";
        String safe = name.replaceAll("[\\\\/:*?\"<>|\\r\\n]+", "_").trim();
        if (safe.isEmpty()) safe = "game";
        return new File(getTranslationRecordsDir(), safe + ".txt");
    }

    /**
     * Loads all previously recorded source lines from a game's translation log into [outSources]
     * so every recorded line stays unique across sessions, and returns the existing record count.
     */
    public static int loadRecordedSources(File file, java.util.Set<String> outSources) {
        if (file == null || !file.isFile()) return 0;
        int count = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String s = line.trim();
                if (s.isEmpty()) continue;
                count++;
                // Strip leading "123. " prefix
                int dot = s.indexOf(". ");
                if (dot > 0 && dot <= 6) {
                    boolean allDigits = true;
                    for (int i = 0; i < dot; i++) {
                        if (!Character.isDigit(s.charAt(i))) { allDigits = false; break; }
                    }
                    if (allDigits) s = s.substring(dot + 2).trim();
                }
                int arrow = s.indexOf(" -> ");
                String src = (arrow > 0 ? s.substring(0, arrow) : s).trim();
                if (!src.isEmpty() && outSources != null) {
                    outSources.add(src);
                }
            }
        }
        catch (Exception ignored) {}
        return count;
    }

    public static void appendTranslationRecord(File file, int number, String source, String translated) {
        if (file == null || translated == null) return;
        String cleanSrc = source != null ? source.replace('\r', ' ').replace('\n', ' ').trim() : "";
        String cleanTr = translated.replace('\r', ' ').replace('\n', ' ').trim();
        if (cleanTr.isEmpty()) return;
        try {
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            String entry = cleanSrc.isEmpty()
                ? (number + ". " + cleanTr + "\n")
                : (number + ". " + cleanSrc + " -> " + cleanTr + "\n");
            try (FileOutputStream fos = new FileOutputStream(file, true)) {
                fos.write(entry.getBytes(StandardCharsets.UTF_8));
            }
        }
        catch (Exception ignored) {}
    }

    private static final Pattern TRAILING_GAME_CODE =
        Pattern.compile("(?:^|[\\s_\\-\\[\\(])([A-Za-z]{1,4}\\d{3,})[\\]\\)]?$");

    private static boolean isGenericEngineSubdir(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.equals("www") || lower.equals("game") || lower.equals("data")
            || lower.equals("bin") || lower.equals("x64") || lower.equals("x86");
    }

    private static boolean looksLikeExecutableOrFile(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".exe") || lower.endsWith(".bat") || lower.endsWith(".lnk")
            || lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".xp3");
    }

    private static String extractTrailingCode(String segment) {
        if (segment == null || segment.isEmpty()) return null;
        Matcher m = TRAILING_GAME_CODE.matcher(segment.trim());
        return m.find() ? m.group(1).toUpperCase(Locale.ROOT) : null;
    }

    /**
     * Normalizes a game path/name into a stable per-game key:
     * - Single game with trailing code (".../maria v333" or ".../adventure ST0001/www") -> "V333" / "ST0001".
     * - Multi-game collection folder with code on parent (".../pack RJ123456/Part2") -> "RJ123456/Part2".
     * - Otherwise falls back to the game folder/display name.
     */
    public static String normalizeGameKey(String rawKey) {
        if (rawKey == null) return "";
        String clean = rawKey.trim().replace('\\', '/');
        while (clean.endsWith("/") && clean.length() > 1) {
            clean = clean.substring(0, clean.length() - 1);
        }
        if (clean.isEmpty()) return "";

        String[] rawParts = clean.split("/");
        java.util.ArrayList<String> segs = new java.util.ArrayList<>(rawParts.length);
        for (String p : rawParts) {
            String t = p.trim();
            if (!t.isEmpty() && !t.endsWith(":")) segs.add(t);
        }
        if (segs.isEmpty()) return clean;

        // Drop trailing executable/entry filename (e.g. Game.exe) and generic engine subdirs (www, game, data)
        int leafIdx = segs.size() - 1;
        if (leafIdx > 0 && looksLikeExecutableOrFile(segs.get(leafIdx))) {
            leafIdx--;
        }
        while (leafIdx > 0 && isGenericEngineSubdir(segs.get(leafIdx))) {
            leafIdx--;
        }

        String leaf = segs.get(leafIdx);
        String leafCode = extractTrailingCode(leaf);
        if (leafCode != null) {
            return leafCode;
        }

        // Check up to 3 parent folders for a collection code (e.g. ".../pack RJ123456/SubGame")
        int minParent = Math.max(0, leafIdx - 3);
        for (int i = leafIdx - 1; i >= minParent; i--) {
            String parentCode = extractTrailingCode(segs.get(i));
            if (parentCode != null) {
                return parentCode + "/" + leaf;
            }
        }
        return leaf;
    }

    public static String loadGamePrompt(String gameKey) {
        String key = normalizeGameKey(gameKey);
        if (key.isEmpty()) return "";
        File file = getGamePromptsFile();
        if (!file.isFile()) return "";
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            JSONObject j = new JSONObject(sb.toString());
            String val = j.optString(key, "");
            if (val.isEmpty() && gameKey != null && !key.equals(gameKey.trim())) {
                val = j.optString(gameKey.trim(), "");
            }
            return val;
        }
        catch (Exception ignored) {
            return "";
        }
    }

    public static void saveGamePrompt(String gameKey, String prompt) {
        String key = normalizeGameKey(gameKey);
        if (key.isEmpty()) return;
        try {
            File dir = getBaseDir();
            if (!dir.isDirectory()) dir.mkdirs();
            File file = getGamePromptsFile();
            JSONObject j = new JSONObject();
            if (file.isFile()) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    if (sb.length() > 0) j = new JSONObject(sb.toString());
                }
                catch (Exception ignored) {}
            }
            String clean = prompt != null ? prompt.replace("\r\n", "\n").trim() : "";
            if (clean.isEmpty()) j.remove(key);
            else j.put(key, clean);
            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write(j.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        }
        catch (Exception ignored) {}
    }

    public static String combinePrompts(String globalPrompt, String gamePrompt) {
        String g = globalPrompt != null ? globalPrompt.trim() : "";
        String p = gamePrompt != null ? gamePrompt.trim() : "";
        if (g.isEmpty()) return p;
        if (p.isEmpty()) return g;
        return g + "\n" + p;
    }

    public static String loadReplacementsText() {
        File file = getReplacementsFile();
        if (!file.isFile()) return "";
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
            return sb.toString();
        }
        catch (Exception ignored) {
            return "";
        }
    }

    public static void saveReplacementsText(String text) {
        try {
            File dir = getBaseDir();
            if (!dir.isDirectory()) dir.mkdirs();
            String clean = text != null ? text.replace("\r\n", "\n").trim() : "";
            try (FileOutputStream fos = new FileOutputStream(getReplacementsFile())) {
                fos.write(clean.getBytes(StandardCharsets.UTF_8));
            }
        }
        catch (Exception ignored) {}
    }

    public static boolean isEnabledFast() {
        return load().enabled;
    }

    public static TranslatorConfig load() {
        TranslatorConfig cfg = new TranslatorConfig();
        File file = getConfigFile();
        if (!file.isFile()) return cfg;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            JSONObject j = new JSONObject(sb.toString());
            cfg.enabled = j.optBoolean("enabled", false);
            cfg.sourceLang = j.optString("sourceLang", "ja");
            cfg.targetLang = j.optString("targetLang", "en");
            cfg.ocrEngine = j.optString("ocrEngine", OCR_MEIKI);
            cfg.backend = j.optString("backend", BACKEND_MLKIT);
            cfg.apiUrl = j.optString("apiUrl", cfg.apiUrl);
            cfg.apiKey = j.optString("apiKey", "");
            cfg.apiModel = j.optString("apiModel", cfg.apiModel);
            cfg.customPrompt = j.optString("customPrompt", "");
            cfg.sendLines = j.optBoolean("sendLines", true);
        }
        catch (Exception ignored) {}
        return cfg;
    }

    public void save() {
        try {
            File dir = getBaseDir();
            if (!dir.isDirectory()) dir.mkdirs();
            JSONObject j = new JSONObject();
            j.put("enabled", enabled);
            j.put("sourceLang", sourceLang);
            j.put("targetLang", targetLang);
            j.put("ocrEngine", ocrEngine);
            j.put("backend", backend);
            j.put("apiUrl", apiUrl != null ? apiUrl.trim() : "");
            j.put("apiKey", apiKey != null ? apiKey.trim() : "");
            j.put("apiModel", apiModel != null ? apiModel.trim() : "");
            j.put("customPrompt", customPrompt != null ? customPrompt.trim() : "");
            j.put("sendLines", sendLines);
            try (FileOutputStream fos = new FileOutputStream(getConfigFile())) {
                fos.write(j.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        }
        catch (Exception ignored) {}
    }
}
