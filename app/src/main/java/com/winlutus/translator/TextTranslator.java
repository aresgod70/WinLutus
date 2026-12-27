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
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    private static final int MAX_CONTEXT_LINES = 3;
    private long replacementsStamp = -1L;
    private final List<ReplacementRule> replacementRules = new ArrayList<>();
    private final ArrayDeque<String[]> recentDialogue = new ArrayDeque<>(MAX_CONTEXT_LINES + 1);
    private volatile String gamePrompt = "";
    /** Name list from the replacements box ("ルイナ = Luina" lines). */
    private java.util.LinkedHashMap<String, String> globalNames = new java.util.LinkedHashMap<>();
    /** Name list from the game prompt; the rest of the game prompt stays free-text rules. */
    private volatile java.util.LinkedHashMap<String, String> gameNames = new java.util.LinkedHashMap<>();
    private volatile String gameRules = "";

    public void setGamePrompt(String prompt) {
        this.gamePrompt = prompt != null ? prompt.trim() : "";
        this.gameNames = TranslatorConfig.parseNameList(this.gamePrompt);
        this.gameRules = TranslatorConfig.stripNameList(this.gamePrompt);
    }

    /** Speaker names learned from name headers this session (lowest priority; the user's lists override). */
    private final java.util.LinkedHashMap<String, String> learnedNames =
        new java.util.LinkedHashMap<String, String>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(java.util.Map.Entry<String, String> eldest) {
                return size() > 200;
            }
        };
    private static final Pattern LEARNABLE_NAME =
        Pattern.compile("[A-Z][A-Za-z'\\-]*(?: [A-Z][A-Za-z'\\-]*){0,2}");

    /**
     * Remembers how a speaker header ("ナコ" above a 「...」 line) was translated, so the same name inside
     * dialogue gets repaired by NameFixer when the model spells it differently there ("Noko").
     */
    public synchronized void learnSpeakerName(String source, String translated) {
        if (source == null || translated == null) return;
        String src = cleanNameTag(source.trim()).replaceAll("^[\\u3010\\[\\uff3b(\\uff08<\\uff1c]+|[\\u3011\\]\\uff3d)\\uff09>\\uff1e]+$", "").trim();
        if (src.isEmpty() || src.length() > 10 || !TranslatorConfig.hasCjk(src)) return;
        for (int i = 0; i < src.length(); i++) {
            if ("\u3001\u3002\uff01\uff1f!?\u300c\u300d\u300e\u300f\u2026".indexOf(src.charAt(i)) >= 0) return;
        }
        String en = translated.trim().replaceAll("^[\"'\\[(\\u3010]+|[\"'\\])\\u3011.:]+$", "").trim();
        if (!LEARNABLE_NAME.matcher(en).matches()) return;
        if (globalNames.containsKey(src) || gameNames.containsKey(src)) return;
        learnedNames.put(src, en);
    }

    // A name tag in angle brackets as OCR sometimes reads it: "<国王>" -> "く国王》" (the opening bracket as the
    // kana く, the closing one as 》 or 〉). The model then reads く as part of the name ("Kuni no Miko").
    private static final Pattern NAME_TAG =
        Pattern.compile("^[\u304f<\uff1c\u3008\u300a]\\s*([^\\s<>\uff1c\uff1e\u3008\u3009\u300a\u300b\u3001\u3002]{1,10}?)\\s*[>\uff1e\u3009\u300b]$");

    /** "く国王》", "《国王》", "〈国王〉" -> "＜国王＞". */
    static String cleanNameTag(String s) {
        java.util.regex.Matcher m = NAME_TAG.matcher(s);
        return m.matches() ? "\uff1c" + m.group(1) + "\uff1e" : s;
    }

    /** The user's own English for a block that is exactly one of their name-list entries. */
    private synchronized String userListEntry(String text) {
        String key = MenuGlossary.normalize(text);
        String v = gameNames.get(key);
        if (v == null) v = globalNames.get(key);
        if (v == null) v = gameNames.get(text);
        if (v == null) v = globalNames.get(text);
        return v;
    }

    /** The replacements box and game prompt name lists; the game's entries win. */
    private synchronized java.util.LinkedHashMap<String, String> userNames() {
        java.util.LinkedHashMap<String, String> all = new java.util.LinkedHashMap<>(globalNames);
        all.putAll(gameNames);
        return all;
    }

    private synchronized java.util.LinkedHashMap<String, String> allNames() {
        java.util.LinkedHashMap<String, String> all = new java.util.LinkedHashMap<>(learnedNames);
        all.putAll(globalNames);
        all.putAll(gameNames);
        return all;
    }

    /** Name-list entries found in [text], longest source names first. */
    private static java.util.LinkedHashMap<String, String> namesIn(String text, java.util.Map<String, String> names) {
        java.util.LinkedHashMap<String, String> hits = new java.util.LinkedHashMap<>();
        if (names.isEmpty() || text == null) return hits;
        java.util.ArrayList<String> keys = new java.util.ArrayList<>(names.keySet());
        java.util.Collections.sort(keys, (a, b) -> b.length() - a.length());
        for (String k : keys) {
            if (text.contains(k)) hits.put(k, names.get(k));
        }
        return hits;
    }

    public synchronized void clearContext() {
        recentDialogue.clear();
    }

    public void clearCache() {
        cache.evictAll();
    }

    private static boolean isDialogueForContext(String s) {
        if (s == null) return false;
        if (s.length() >= 6) return true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '。' || c == '、' || c == '！' || c == '？' || c == '「' || c == '」' || c == '…' || c == '!' || c == '?') {
                return true;
            }
        }
        return false;
    }

    private synchronized List<String[]> snapshotContextFor(String source) {
        if (recentDialogue.isEmpty() || !isDialogueForContext(source)) return null;
        return new ArrayList<>(recentDialogue);
    }

    private synchronized void recordDialogueContext(String source, String translated) {
        if (!isDialogueForContext(source) || translated == null || translated.isEmpty()) return;
        String src = source.length() > 140 ? source.substring(0, 140) : source;
        String tr = translated.length() > 180 ? translated.substring(0, 180) : translated;
        String[] last = recentDialogue.peekLast();
        if (last != null && last[0].equals(src)) return;
        while (recentDialogue.size() >= MAX_CONTEXT_LINES) {
            recentDialogue.pollFirst();
        }
        recentDialogue.addLast(new String[]{src, tr});
    }

    private static final class ReplacementRule {
        final Pattern pattern;
        final String replacement;
        ReplacementRule(Pattern pattern, String replacement) {
            this.pattern = pattern;
            this.replacement = replacement;
        }
    }

    public TextTranslator(TranslatorConfig config) {
        this(config, null);
    }

    public TextTranslator(TranslatorConfig config, File cacheDir) {
        this.config = config;
        this.cacheDir = cacheDir;
    }

    public String translate(String text) throws Exception {
        if (text == null) return "";
        String trimmed = cleanNameTag(text.trim());
        if (trimmed.isEmpty()) return "";

        reloadReplacementsIfNeeded();

        // A whole block that is a name-list entry or a common menu word gets fixed text: models turn lone
        // menu words into sentences ("アダルト設定" -> "I'm an adult.").
        String fixed = userListEntry(trimmed);
        if (fixed == null) fixed = MenuGlossary.lookup(trimmed, config.sourceLang, config.targetLang);
        if (fixed != null) return applyReplacements(fixed);

        String promptTag = TranslatorConfig.combinePrompts(config.customPrompt, gamePrompt);
        String cacheKey = config.backend + "|" + config.sourceLang + "|" + config.targetLang + "|" + promptTag.hashCode() + "|" + replacementsStamp + "|" + trimmed;
        String cached = cache.get(cacheKey);
        if (cached != null) return cached;

        java.util.LinkedHashMap<String, String> names = allNames();
        java.util.LinkedHashMap<String, String> hits = namesIn(trimmed, names);
        String translated;
        if (TranslatorConfig.isLocalLlmBackend(config.backend)) {
            translated = translateLocalLlm(trimmed, hits);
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
            translated = NameFixer.fix(translated, hits);
            if (TranslatorConfig.isLocalLlmBackend(config.backend)) {
                translated = fillLeftoverSource(translated);
            }
            translated = normalizeTranslatedText(translated);
            translated = applyReplacements(translated);
            recordDialogueContext(trimmed, translated);
            cache.put(cacheKey, translated);
            if (TranslatorConfig.isLocalLlmBackend(config.backend)) {
                LineLogger.offer(config, config.backend, trimmed, translated, hits);
            }
            return translated;
        }
        return trimmed;
    }

    private static final Pattern APOSTROPHE_SPACE_AFTER =
        Pattern.compile("([A-Za-z])'[ \\t]+(s|t|m|re|ve|ll|d)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern APOSTROPHE_SPACE_BEFORE =
        Pattern.compile("([A-Za-z])[ \\t]+'(s|t|m|re|ve|ll|d)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern MULTI_SPACE = Pattern.compile("[ \\t]{2,}");

    /**
     * Normalizes curly/fullwidth apostrophes and quotes (which render with wide CJK gaps on Android
     * and make "uncle's" look like "uncle' s") and removes stray spaces inside English contractions.
     */
    private static String normalizeTranslatedText(String s) {
        if (s == null || s.isEmpty()) return s;
        String out = s
            .replace('\u2019', '\'') // ’
            .replace('\u2018', '\'') // ‘
            .replace('\uFF07', '\'') // ＇
            .replace('\u2032', '\'') // ′
            .replace('\u201C', '"')  // “
            .replace('\u201D', '"')  // ”
            .replace('\uFF02', '"')  // ＂
            .replace('\u3000', ' ')  // ideographic space
            .replace('\u00A0', ' '); // nbsp
        out = APOSTROPHE_SPACE_AFTER.matcher(out).replaceAll("$1'$2");
        out = APOSTROPHE_SPACE_BEFORE.matcher(out).replaceAll("$1'$2");
        out = MULTI_SPACE.matcher(out).replaceAll(" ");
        return out.trim();
    }

    private synchronized void reloadReplacementsIfNeeded() {
        File file = TranslatorConfig.getReplacementsFile();
        long stamp = file.isFile() ? file.lastModified() : 0L;
        if (stamp == replacementsStamp) return;
        replacementsStamp = stamp;
        replacementRules.clear();
        globalNames = TranslatorConfig.parseNameList(TranslatorConfig.loadReplacementsText());
        if (!file.isFile()) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith("#") || s.startsWith("//")) continue;
                int sep = s.indexOf("->");
                int sepLen = 2;
                if (sep < 0) {
                    sep = s.indexOf('=');
                    sepLen = 1;
                }
                if (sep <= 0) continue;
                String from = s.substring(0, sep).trim();
                String to = s.substring(sep + sepLen).trim();
                if (from.isEmpty()) continue;
                boolean asciiWord = isAsciiWord(from);
                String regex = asciiWord ? ("\\b" + Pattern.quote(from) + "\\b") : Pattern.quote(from);
                int flags = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
                replacementRules.add(new ReplacementRule(Pattern.compile(regex, flags), to));
            }
        }
        catch (Exception ignored) {}
    }

    private static boolean isAsciiWord(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '\'')) {
                return false;
            }
        }
        return true;
    }

    private String applyReplacements(String text) {
        if (replacementRules.isEmpty() || text == null || text.isEmpty()) return text;
        String out = text;
        for (ReplacementRule rule : replacementRules) {
            out = rule.pattern.matcher(out).replaceAll(Matcher.quoteReplacement(rule.replacement));
        }
        return out;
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

    /**
     * The mmap cache holds a converted copy of the weights and is reused by file name only, so
     * model files replaced in place (a retrained model) would run with the old weights and print
     * only padding. Empty the cache when the model files' sizes or dates change.
     */
    private static void dropStaleMmapCache(File cache, File modelDir) {
        StringBuilder sb = new StringBuilder();
        for (String name : new String[] {"llm.mnn", "llm.mnn.weight", "llm_config.json"}) {
            File f = new File(modelDir, name);
            sb.append(name).append(':').append(f.length()).append(':').append(f.lastModified()).append('\n');
        }
        String stamp = sb.toString();
        File stampFile = new File(cache, ".model-stamp");
        String old = null;
        try (FileInputStream in = new FileInputStream(stampFile)) {
            byte[] b = new byte[(int) Math.min(stampFile.length(), 4096)];
            int n = in.read(b);
            if (n > 0) old = new String(b, 0, n, java.nio.charset.StandardCharsets.UTF_8);
        }
        catch (Exception ignored) {}
        if (stamp.equals(old)) return;
        File[] files = cache.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile()) f.delete();
            }
        }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(stampFile)) {
            out.write(stamp.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        catch (Exception ignored) {}
    }

    private synchronized String translateLocalLlm(String text, java.util.Map<String, String> hits) throws Exception {
        MnnLlmModels.ModelSpec spec = MnnLlmModels.forBackend(config.backend);
        if (spec == null) throw new IllegalStateException("Unknown offline LLM backend");
        if (!MnnLlm.isNativeAvailable()) {
            throw new IllegalStateException("MNN LLM native library unavailable: " + MnnLlm.getLoadError());
        }
        if (!MnnLlmModels.isInstalled(spec)) {
            throw new IllegalStateException(spec.displayName + " is not installed (download in Settings)");
        }
        if (!config.backend.equals(loadedLlmBackend)) {
            String mmapDir = "";
            if (cacheDir != null) {
                File dir = new File(cacheDir, "mnn-llm-mmap/" + spec.dirName);
                if (dir.isDirectory() || dir.mkdirs()) {
                    dropStaleMmapCache(dir, MnnLlmModels.getModelDir(spec));
                    mmapDir = dir.getAbsolutePath();
                }
            }
            int rc = MnnLlm.load(MnnLlmModels.getConfigFile(spec).getAbsolutePath(), mmapDir);
            if (rc != 0) {
                throw new IllegalStateException("Failed to load " + spec.displayName + " (rc=" + rc + ")");
            }
            loadedLlmBackend = config.backend;
            loadedLlmPromptKey = null;
        }
        boolean plain = MnnLlmModels.isPlainTranslator(spec);
        String extra = TranslatorConfig.combinePrompts(config.customPrompt, gameRules);
        String promptKey = config.backend + "|" + config.sourceLang + "|" + config.targetLang + "|" + extra;
        if (!promptKey.equals(loadedLlmPromptKey)) {
            String sys = MnnLlmModels.buildSystemPrompt(spec, config.sourceLang, config.targetLang, extra);
            int rc = MnnLlm.setSystemPrompt(sys);
            if (rc != 0) {
                throw new IllegalStateException("Failed to prefill system prompt (rc=" + rc + ")");
            }
            loadedLlmPromptKey = promptKey;
        }
        // Recent lines as context made the small translation models drop names and answer in Japanese.
        List<String[]> history = plain ? null : snapshotContextFor(text);
        // LFM2 gets the user's own names in English inside the line, where they stand as names. Names
        // learned from speaker headers may be wrong guesses (天 = "Heaven"): only NameFixer uses those.
        String source = spec == MnnLlmModels.LFM2_350M_ENJP ? NamesInText.apply(text, userNames()) : text;
        String prefill = "";
        String userPrompt = MnnLlmModels.buildUserPrompt(spec, config.sourceLang, config.targetLang, source, history,
            plain ? null : hits, prefill);
        int maxTokens = Math.min(256, 48 + 4 * text.length());
        String raw = MnnLlm.generate(userPrompt, maxTokens);
        String out = MnnLlmModels.cleanOutput(raw);
        if (!prefill.isEmpty() && out != null && !out.isEmpty()) out = prefill + out;
        return trimRunaway(out);
    }

    /**
     * Cuts a looping answer ("no, no, no, ...") after the second copy of the repeated part. Greedy
     * decoding sometimes falls into a loop on screams and long dashes.
     */
    static String trimRunaway(String s) {
        if (s == null || s.length() < 40) return s;
        for (int period = 2; period <= 40; period++) {
            int reps = 1;
            int end = s.length();
            while (end - (reps + 1) * period >= 0
                    && s.regionMatches(end - (reps + 1) * period, s, end - period, period)) {
                reps++;
            }
            if (reps * period >= 24 && reps >= 4) {
                return s.substring(0, end - (reps - 2) * period).trim();
            }
        }
        return s;
    }

    /**
     * Translates the source-language pieces a local model left in its answer (kana/kanji runs) with
     * ML Kit, when that model is already on the device. Japanese source to a non-CJK target only.
     */
    private String fillLeftoverSource(String s) {
        if (s == null || !TranslatorConfig.hasCjk(s)) return s;
        String src = config.sourceLang != null ? config.sourceLang.toLowerCase(Locale.ENGLISH) : "";
        String tgt = config.targetLang != null ? config.targetLang.toLowerCase(Locale.ENGLISH) : "";
        if (!"ja".equals(src) || "ja".equals(tgt) || "zh".equals(tgt) || "ko".equals(tgt)) return s;
        Matcher m = LEFTOVER_RUN.matcher(s);
        StringBuilder out = new StringBuilder();
        int last = 0;
        try {
            while (m.find()) {
                String run = m.group();
                if (!TranslatorConfig.hasCjk(run)) continue;
                String tr = translateMlKit(run);
                if (tr == null || tr.isEmpty() || TranslatorConfig.hasCjk(tr)) continue;
                out.append(s, last, m.start());
                if (out.length() > 0 && Character.isLetterOrDigit(out.charAt(out.length() - 1))) out.append(' ');
                out.append(tr);
                last = m.end();
                if (last < s.length() && Character.isLetterOrDigit(s.charAt(last))) out.append(' ');
            }
        }
        catch (Exception e) {
            return s;
        }
        out.append(s.substring(last));
        return out.toString();
    }

    /** A run of Japanese text, with the Japanese punctuation and quotes inside it. */
    private static final Pattern LEFTOVER_RUN = Pattern.compile(
        "[\\u3000-\\u30FF\\u3400-\\u9FFF\\uF900-\\uFAFF\\uFF01-\\uFF9D]+(?:[\\s\\u2026\\u2015\\u30FC]*[\\u3000-\\u30FF\\u3400-\\u9FFF\\uF900-\\uFAFF\\uFF01-\\uFF9D]+)*");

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

        String srcName = langName(config.sourceLang);
        String tgtName = langName(config.targetLang);
        String sysContent = "You are a professional " + srcName + " (" + config.sourceLang + ") to "
            + tgtName + " (" + config.targetLang + ") translator. Your goal is to accurately convey "
            + "the meaning and nuances of the original " + srcName + " text while adhering to "
            + tgtName + " grammar, vocabulary, and cultural sensitivities.\n\n"
            + "Produce only the " + tgtName + " translation, without any additional explanations or commentary.";
        String extraPrompt = TranslatorConfig.combinePrompts(config.customPrompt, gameRules);
        java.util.LinkedHashMap<String, String> names = namesIn(text, allNames());
        if (!names.isEmpty()) {
            StringBuilder nl = new StringBuilder("Use these name translations:");
            for (java.util.Map.Entry<String, String> e : names.entrySet()) {
                nl.append(' ').append(e.getKey()).append(" = ").append(e.getValue()).append(';');
            }
            extraPrompt = TranslatorConfig.combinePrompts(extraPrompt, nl.toString());
        }
        if (!extraPrompt.isEmpty()) {
            sysContent += "\n\nAdditional rules: " + extraPrompt;
        }
        String userContent = "Please translate the following " + srcName + " text into " + tgtName + ":\n\n" + text;
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject()
            .put("role", "system")
            .put("content", sysContent));
        List<String[]> history = snapshotContextFor(text);
        if (history != null) {
            for (String[] pair : history) {
                messages.put(new JSONObject().put("role", "user")
                    .put("content", "Please translate the following " + srcName + " text into " + tgtName + ":\n\n" + pair[0]));
                messages.put(new JSONObject().put("role", "assistant").put("content", pair[1]));
            }
        }
        messages.put(new JSONObject().put("role", "user").put("content", userContent));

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
        // Only the user's own LAN server gets the device name; it is saved next to the line there.
        String device = LineLogger.deviceNameFor(config.apiUrl);
        if (device != null) {
            conn.setRequestProperty("X-WinLutus-Device", java.net.URLEncoder.encode(device, "UTF-8"));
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
