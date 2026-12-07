package com.winlutus.translator;

import android.util.LruCache;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Unified text translator supporting Offline ML Kit Translate + optional online APIs
 * (Google Translate, DeepL, and OpenAI-compatible LLM endpoints), with an LRU cache.
 */
public final class TextTranslator implements Closeable {
    private final TranslatorConfig config;
    private final File cacheDir;
    private final LruCache<String, String> cache = new LruCache<>(256);
    private Translator mlKitTranslator;
    private boolean mlKitReady = false;
    private String loadedLlmBackend = null;
    private String loadedLlmPromptKey = null;

    public TextTranslator(TranslatorConfig config) {
        this(config, null);
    }

    public TextTranslator(TranslatorConfig config, File cacheDir) {
        this.config = config;
        this.cacheDir = cacheDir;
    }

    public String translate(String text) throws Exception {
        if (text == null) return "";
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return "";

        String cacheKey = config.backend + "|" + config.sourceLang + "|" + config.targetLang + "|" + trimmed;
        String cached = cache.get(cacheKey);
        if (cached != null) return cached;

        String translated;
        if (TranslatorConfig.isLocalLlmBackend(config.backend)) {
            translated = translateLocalLlm(trimmed);
        }
        else if (TranslatorConfig.BACKEND_GOOGLE.equals(config.backend)) {
            translated = translateGoogle(trimmed);
        }
        else if (TranslatorConfig.BACKEND_DEEPL.equals(config.backend)) {
            translated = translateDeepL(trimmed);
        }
        else if (TranslatorConfig.BACKEND_OPENAI.equals(config.backend)) {
            translated = translateOpenAi(trimmed);
        }
        else {
            translated = translateMlKit(trimmed);
        }

        if (translated != null && !translated.isEmpty()) {
            cache.put(cacheKey, translated);
            return translated;
        }
        return trimmed;
    }

    private synchronized String translateMlKit(String text) throws Exception {
        if (mlKitTranslator == null) {
            String src = mapMlKitLang(config.sourceLang);
            String dst = mapMlKitLang(config.targetLang);
            TranslatorOptions options = new TranslatorOptions.Builder()
                .setSourceLanguage(src)
                .setTargetLanguage(dst)
                .build();
            mlKitTranslator = Translation.getClient(options);
        }
        if (!mlKitReady) {
            DownloadConditions conditions = new DownloadConditions.Builder().build();
            Tasks.await(mlKitTranslator.downloadModelIfNeeded(conditions), 90, TimeUnit.SECONDS);
            mlKitReady = true;
        }
        return Tasks.await(mlKitTranslator.translate(text), 15, TimeUnit.SECONDS);
    }

    private synchronized String translateLocalLlm(String text) throws Exception {
        MnnLlmModels.ModelSpec spec = MnnLlmModels.forBackend(config.backend);
        if (spec == null) throw new IllegalStateException("Unknown offline LLM backend");
        if (!MnnLlmModels.isInstalled(spec)) {
            MnnLlmModels.downloadModel(spec, null, null);
        }
        if (!config.backend.equals(loadedLlmBackend)) {
            String mmapDir = "";
            if (cacheDir != null) {
                File dir = new File(cacheDir, "mnn-llm-mmap/" + spec.dirName);
                if (dir.isDirectory() || dir.mkdirs()) mmapDir = dir.getAbsolutePath();
            }
            int rc = MnnLlm.load(MnnLlmModels.getConfigFile(spec).getAbsolutePath(), mmapDir);
            if (rc != 0) {
                throw new IllegalStateException("Failed to load " + spec.displayName + " (rc=" + rc + ")");
            }
            loadedLlmBackend = config.backend;
            loadedLlmPromptKey = null;
        }
        String promptKey = config.backend + "|" + config.sourceLang + "|" + config.targetLang;
        if (!promptKey.equals(loadedLlmPromptKey)) {
            String sys = MnnLlmModels.buildSystemPrompt(spec, config.sourceLang, config.targetLang);
            int rc = MnnLlm.setSystemPrompt(sys);
            if (rc != 0) {
                throw new IllegalStateException("Failed to prefill system prompt (rc=" + rc + ")");
            }
            loadedLlmPromptKey = promptKey;
        }
        String userPrompt = MnnLlmModels.buildUserPrompt(spec, text);
        String raw = MnnLlm.generate(userPrompt, 256);
        return MnnLlmModels.cleanOutput(raw);
    }

    private String translateGoogle(String text) throws Exception {
        String urlStr = "https://translate.googleapis.com/translate_a/single?client=gtx"
            + "&sl=" + URLEncoder.encode(config.sourceLang, "UTF-8")
            + "&tl=" + URLEncoder.encode(config.targetLang, "UTF-8")
            + "&dt=t&q=" + URLEncoder.encode(text, "UTF-8");
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(12000);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0");
        try {
            String body = readStream(conn.getInputStream());
            JSONArray root = new JSONArray(body);
            JSONArray segments = root.getJSONArray(0);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < segments.length(); i++) {
                JSONArray seg = segments.optJSONArray(i);
                if (seg != null && !seg.isNull(0)) sb.append(seg.optString(0, ""));
            }
            return sb.toString().trim();
        }
        finally {
            conn.disconnect();
        }
    }

    private String translateDeepL(String text) throws Exception {
        if (config.apiKey == null || config.apiKey.isEmpty()) {
            throw new IllegalStateException("DeepL API key is not configured");
        }
        String endpoint = config.apiKey.endsWith(":fx")
            ? "https://api-free.deepl.com/v2/translate"
            : "https://api.deepl.com/v2/translate";
        JSONObject payload = new JSONObject();
        payload.put("text", new JSONArray().put(text));
        payload.put("source_lang", config.sourceLang.toUpperCase(Locale.ENGLISH));
        payload.put("target_lang", mapDeepLTarget(config.targetLang));

        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("Authorization", "DeepL-Auth-Key " + config.apiKey);
        conn.setRequestProperty("Content-Type", "application/json");
        try {
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
            }
            String body = readStream(conn.getInputStream());
            JSONObject resp = new JSONObject(body);
            JSONArray translations = resp.getJSONArray("translations");
            return translations.length() > 0 ? translations.getJSONObject(0).optString("text", "").trim() : text;
        }
        finally {
            conn.disconnect();
        }
    }

    private String translateOpenAi(String text) throws Exception {
        String endpoint = (config.apiUrl != null && !config.apiUrl.isEmpty())
            ? config.apiUrl
            : "https://api.openai.com/v1/chat/completions";
        String model = (config.apiModel != null && !config.apiModel.isEmpty()) ? config.apiModel : "gpt-4o-mini";

        JSONArray messages = new JSONArray();
        messages.put(new JSONObject()
            .put("role", "system")
            .put("content", "Translate the following game/visual novel text from " + langName(config.sourceLang)
                + " to " + langName(config.targetLang) + ". Output ONLY the natural translation, nothing else."));
        messages.put(new JSONObject().put("role", "user").put("content", text));

        JSONObject payload = new JSONObject();
        payload.put("model", model);
        payload.put("temperature", 0.2);
        payload.put("messages", messages);

        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(12000);
        conn.setReadTimeout(25000);
        conn.setRequestProperty("Content-Type", "application/json");
        if (config.apiKey != null && !config.apiKey.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + config.apiKey);
        }
        try {
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
            }
            String body = readStream(conn.getInputStream());
            JSONObject resp = new JSONObject(body);
            JSONArray choices = resp.getJSONArray("choices");
            if (choices.length() > 0) {
                return choices.getJSONObject(0).getJSONObject("message").optString("content", "").trim();
            }
            return text;
        }
        finally {
            conn.disconnect();
        }
    }

    private static String mapMlKitLang(String code) {
        if (code == null) return TranslateLanguage.ENGLISH;
        switch (code.toLowerCase(Locale.ENGLISH)) {
            case "ja": return TranslateLanguage.JAPANESE;
            case "zh": return TranslateLanguage.CHINESE;
            case "ko": return TranslateLanguage.KOREAN;
            case "es": return TranslateLanguage.SPANISH;
            case "pt": return TranslateLanguage.PORTUGUESE;
            case "ru": return TranslateLanguage.RUSSIAN;
            case "fr": return TranslateLanguage.FRENCH;
            case "de": return TranslateLanguage.GERMAN;
            case "en":
            default: return TranslateLanguage.ENGLISH;
        }
    }

    private static String mapDeepLTarget(String code) {
        if ("en".equalsIgnoreCase(code)) return "EN-US";
        if ("pt".equalsIgnoreCase(code)) return "PT-BR";
        return code.toUpperCase(Locale.ENGLISH);
    }

    private static String langName(String code) {
        if (code == null) return "English";
        switch (code.toLowerCase(Locale.ENGLISH)) {
            case "ja": return "Japanese";
            case "zh": return "Chinese";
            case "ko": return "Korean";
            case "es": return "Spanish";
            case "pt": return "Portuguese";
            case "ru": return "Russian";
            case "fr": return "French";
            case "de": return "German";
            default: return "English";
        }
    }

    private static String readStream(InputStream is) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }

    @Override
    public synchronized void close() {
        if (mlKitTranslator != null) {
            try {
                mlKitTranslator.close();
            }
            catch (Exception ignored) {}
            mlKitTranslator = null;
            mlKitReady = false;
        }
        if (loadedLlmBackend != null) {
            MnnLlm.unload();
            loadedLlmBackend = null;
            loadedLlmPromptKey = null;
        }
    }
}
