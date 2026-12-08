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
            || BACKEND_GEMMA4.equals(backend);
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

    private static final Pattern TRAILING_GAME_CODE =
        Pattern.compile("(?:^|[\\s_\\-\\[\\(])([A-Za-z]{1,4}\\d{3,})[\\]\\)]?$");

    /**
     * Normalizes a game path/name into a stable per-game key.
     * If the game name ends with a unique code (e.g. "maria v333" -> "V333", "jhonny jon r4598" -> "R4598",
     * "adventure ST0001" -> "ST0001", "Title RJ301024" -> "RJ301024"), uses that uppercase code so
     * the prompt follows the game even if renamed or moved; otherwise falls back to the folder/game name.
     */
    public static String normalizeGameKey(String rawKey) {
        if (rawKey == null) return "";
        String clean = rawKey.trim().replace('\\', '/');
        while (clean.endsWith("/") && clean.length() > 1) {
            clean = clean.substring(0, clean.length() - 1);
        }
        int slash = clean.lastIndexOf('/');
        String base = (slash >= 0 && slash + 1 < clean.length()) ? clean.substring(slash + 1).trim() : clean;
        if (base.isEmpty()) return "";
        Matcher m = TRAILING_GAME_CODE.matcher(base);
        if (m.find()) {
            return m.group(1).toUpperCase(Locale.ROOT);
        }
        return base;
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
            try (FileOutputStream fos = new FileOutputStream(getConfigFile())) {
                fos.write(j.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        }
        catch (Exception ignored) {}
    }
}
