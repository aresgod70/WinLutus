package com.winlutus.translator;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Catalog, on-demand downloader/extractor, and chat-template builder for the MNN on-device
 * translation LLMs: PlayTranslate's Apache-2.0 packs (HY-MT2 1.8B, Qwen 3.5 2B, Gemma 4 E2B),
 * CAT-Translate 1.4B (MIT, copied in by hand) and LFM2-350M-ENJP-MT (taobao-mnn pack).
 * Models are stored in /storage/emulated/0/Winlutus/translator/llm/<id>/ so WinLutus and
 * all companion runtime APKs share the same downloaded weights.
 */
public final class MnnLlmModels {
    public interface DownloadProgress {
        void onProgress(String phase, int itemNum, int totalItems, long bytesRead, long totalBytes);
    }

    public static final class FileSpec {
        public final String path;
        public final String url;
        public final long size;
        public final String sha256;

        FileSpec(String path, String url, long size, String sha256) {
            this.path = path;
            this.url = url;
            this.size = size;
            this.sha256 = sha256;
        }
    }

    public static final class ModelSpec {
        public final String backendId;
        public final String dirName;
        public final String displayName;
        public final String sizeLabel;
        public final boolean isZip;
        public final String zipUrl;
        public final long zipSize;
        public final String zipSha256;
        public final FileSpec[] files;
        /** No download source: the folder is copied to the llm directory by hand. */
        public final boolean manualOnly;

        ModelSpec(String backendId, String dirName, String displayName, String sizeLabel,
                  String zipUrl, long zipSize, String zipSha256) {
            this.backendId = backendId;
            this.dirName = dirName;
            this.displayName = displayName;
            this.sizeLabel = sizeLabel;
            this.isZip = true;
            this.zipUrl = zipUrl;
            this.zipSize = zipSize;
            this.zipSha256 = zipSha256;
            this.files = null;
            this.manualOnly = false;
        }

        ModelSpec(String backendId, String dirName, String displayName, String sizeLabel,
                  FileSpec[] files) {
            this.backendId = backendId;
            this.dirName = dirName;
            this.displayName = displayName;
            this.sizeLabel = sizeLabel;
            this.isZip = false;
            this.zipUrl = null;
            this.zipSize = 0;
            this.zipSha256 = null;
            this.files = files;
            this.manualOnly = files.length == 0;
        }

        public String sentinelValue() {
            if (isZip) return zipSha256;
            StringBuilder sb = new StringBuilder();
            for (FileSpec f : files) sb.append(f.path).append(':').append(f.sha256).append('\n');
            return sha256String(sb.toString());
        }
    }

    public static final ModelSpec HY_MT2_1_8B = new ModelSpec(
        TranslatorConfig.BACKEND_HYMT2,
        "hy-mt2-1-8b-mnn",
        "HY-MT2 1.8B (Offline LLM)",
        "~966 MB",
        new FileSpec[] {
            new FileSpec("config.json",
                "https://packs.playtranslate.com/models/playtranslate/hy-mt2-1.8b-mnn/config.json",
                502L, "801311d0461dceffb4fe06f71a38b8ffb9616022626109537d3343ecc747619f"),
            new FileSpec("llm.mnn",
                "https://packs.playtranslate.com/models/playtranslate/hy-mt2-1.8b-mnn/llm.mnn",
                575192L, "e58616348ba5d80d6e2d51913104edaa08c4aea6926ed61ecc72865462f979ce"),
            new FileSpec("llm.mnn.weight",
                "https://packs.playtranslate.com/models/playtranslate/hy-mt2-1.8b-mnn/llm.mnn.weight",
                1008538714L, "bae6b34bff0234e95c98460649578f7fb6febbca340e72bc99c37a3412fc39f0"),
            new FileSpec("tokenizer.mtok",
                "https://packs.playtranslate.com/models/playtranslate/hy-mt2-1.8b-mnn/tokenizer.mtok",
                3454710L, "c8b146938905b88f5aeff4dac65aeea5f3dc0e3a2f8e0e9f1ae56b405e4a71aa"),
            new FileSpec("llm_config.json",
                "https://packs.playtranslate.com/models/playtranslate/hy-mt2-1.8b-mnn/llm_config.json",
                1233L, "b72080d8d0096ab93dfbcb164a2d7ff0ee1716335eac97ef41d61681cb2d7196")
        }
    );

    public static final ModelSpec QWEN_3_5_2B = new ModelSpec(
        TranslatorConfig.BACKEND_QWEN35,
        "qwen-3-5-2b-mnn",
        "Qwen 3.5 2B (Offline LLM)",
        "~1.3 GB",
        "https://packs.playtranslate.com/models/playtranslate/qwen3.5-2b-mnn/qwen3.5-2b-mnn.zip",
        1381347361L,
        "48c4d09a93759280dac816cd680d4080f34133bbb452bd6868f741e8059d38da"
    );

    public static final ModelSpec GEMMA_4_E2B = new ModelSpec(
        TranslatorConfig.BACKEND_GEMMA4,
        "gemma-4-e2b-mnn",
        "Gemma 4 E2B (Offline LLM)",
        "~2.8 GB",
        "https://packs.playtranslate.com/models/playtranslate/gemma-4-E2B-it-mnn/gemma-4-E2B-it-mnn.zip",
        2886914305L,
        "72d8b68a9c5d9fc39f5e6e5ce06e60e9ff459d36cc7750208211be0534059d81"
    );

    // MIT. Converted from cyberagent/CAT-Translate-1.4b (8-bit weights and embeddings, SentencePiece
    // tokenizer without the dummy prefix). No hosted copy: the folder is copied to the phone by hand.
    public static final ModelSpec CAT_TRANSLATE_1_4B = new ModelSpec(
        TranslatorConfig.BACKEND_CAT14,
        "cat-translate-1.4b-mnn",
        "CAT-Translate 1.4B (Offline LLM)",
        "~1.5 GB",
        new FileSpec[0]
    );

    private static final String LFM2_BASE = "https://huggingface.co/taobao-mnn/LFM2-350M-ENJP-MT-MNN/resolve/main/";

    public static final ModelSpec LFM2_350M_ENJP = new ModelSpec(
        TranslatorConfig.BACKEND_LFM2,
        "lfm2-350m-enjp-mnn",
        "LFM2 350M JA/EN (Offline LLM)",
        "~220 MB",
        new FileSpec[] {
            new FileSpec("config.json", LFM2_BASE + "config.json",
                210L, "c4bd25dbbc950feffccc3b154d634fdfbce96fbed453dd738bda4abfc763b73a"),
            new FileSpec("llm.mnn", LFM2_BASE + "llm.mnn",
                329296L, "ac6d9c94b143956efa8eca78a06bfb451ffb956b2d25ad1f98edbf3a294b5ca0"),
            new FileSpec("llm.mnn.weight", LFM2_BASE + "llm.mnn.weight",
                221790210L, "9dbb11225f3c2bbcd6e1735877ce8c5f698bd0f234058c0d7415ce535ce0af0e"),
            new FileSpec("llm_config.json", LFM2_BASE + "llm_config.json",
                1704L, "5fee4fb7976a8904bc23289085ceda6e2a707561874256980ad5891208fefd59"),
            new FileSpec("tokenizer.txt", LFM2_BASE + "tokenizer.txt",
                671077L, "ca3b3f97aa3f3dd3429665f1409f2e7c7691c4a0c382e5ee055fe9fc32f1cc7f")
        }
    );

    /** Small translation-only models: recent lines as context and free-text rules make them worse. */
    public static boolean isPlainTranslator(ModelSpec spec) {
        return spec == HY_MT2_1_8B || spec == CAT_TRANSLATE_1_4B || spec == LFM2_350M_ENJP;
    }

    public static ModelSpec forBackend(String backendId) {
        if (TranslatorConfig.BACKEND_HYMT2.equals(backendId)) return HY_MT2_1_8B;
        if (TranslatorConfig.BACKEND_QWEN35.equals(backendId)) return QWEN_3_5_2B;
        if (TranslatorConfig.BACKEND_GEMMA4.equals(backendId)) return GEMMA_4_E2B;
        if (TranslatorConfig.BACKEND_CAT14.equals(backendId)) return CAT_TRANSLATE_1_4B;
        if (TranslatorConfig.BACKEND_LFM2.equals(backendId)) return LFM2_350M_ENJP;
        return null;
    }

    public static File getModelDir(ModelSpec spec) {
        return new File(TranslatorConfig.getLlmBaseDir(), spec.dirName);
    }

    public static File getConfigFile(ModelSpec spec) {
        return new File(getModelDir(spec), "config.json");
    }

    public static boolean isInstalled(ModelSpec spec) {
        if (spec == null) return false;
        File dir = getModelDir(spec);
        File cfg = new File(dir, "config.json");
        File mnn = new File(dir, "llm.mnn");
        File weight = new File(dir, "llm.mnn.weight");
        if (!dir.isDirectory() || !cfg.isFile() || !mnn.isFile() || !weight.isFile()) return false;
        if (weight.length() < 10L * 1024L * 1024L) return false;

        File sentinel = new File(dir, ".sentinel");
        if (sentinel.isFile()) {
            try {
                byte[] b = new byte[(int) Math.min(sentinel.length(), 256)];
                try (FileInputStream fis = new FileInputStream(sentinel)) {
                    int n = fis.read(b);
                    if (n > 0) {
                        String stored = new String(b, 0, n, StandardCharsets.UTF_8).trim();
                        if (!stored.isEmpty()) return spec.sentinelValue().equalsIgnoreCase(stored);
                    }
                }
            }
            catch (Exception ignored) {}
        }
        return true;
    }

    public static void deleteModel(ModelSpec spec) {
        if (spec == null) return;
        File base = TranslatorConfig.getLlmBaseDir();
        deleteRecursively(new File(base, spec.dirName));
        deleteRecursively(new File(base, spec.dirName + ".tmp"));
        File zip = new File(base, spec.dirName + ".zip.part");
        if (zip.exists()) zip.delete();
    }

    public static void downloadModel(ModelSpec spec, AtomicBoolean cancelled, DownloadProgress progress) throws Exception {
        if (spec == null) throw new IllegalArgumentException("Unknown LLM model");
        if (isInstalled(spec)) return;
        if (spec.manualOnly) {
            throw new IOException("No download for " + spec.displayName + ": copy the " + spec.dirName
                + " folder to " + TranslatorConfig.getLlmBaseDir().getAbsolutePath());
        }

        File base = TranslatorConfig.getLlmBaseDir();
        if (!base.isDirectory() && !base.mkdirs()) {
            throw new IOException("Cannot create folder: " + base.getAbsolutePath());
        }

        File finalDir = getModelDir(spec);
        File tmpDir = new File(base, spec.dirName + ".tmp");

        if (spec.isZip) {
            File zipPart = new File(base, spec.dirName + ".zip.part");
            downloadFileWithResume(spec.zipUrl, zipPart, spec.zipSize, spec.displayName, 1, 1, cancelled, progress);

            if (progress != null) progress.onProgress("Verifying " + spec.displayName + "…", 1, 1, 0, -1);
            String sha = sha256File(zipPart, cancelled);
            if (!spec.zipSha256.equalsIgnoreCase(sha)) {
                zipPart.delete();
                throw new IOException("SHA-256 mismatch for " + spec.displayName);
            }

            deleteRecursively(tmpDir);
            tmpDir.mkdirs();
            if (progress != null) progress.onProgress("Extracting " + spec.displayName + "…", 1, 1, 0, -1);
            extractZip(zipPart, tmpDir, cancelled, progress);
            zipPart.delete();
        }
        else {
            if (!tmpDir.isDirectory() && !tmpDir.mkdirs()) {
                throw new IOException("Cannot create staging dir: " + tmpDir.getAbsolutePath());
            }
            for (int i = 0; i < spec.files.length; i++) {
                if (cancelled != null && cancelled.get()) throw new IOException("Cancelled");
                FileSpec fs = spec.files[i];
                File dst = new File(tmpDir, fs.path);
                if (dst.isFile() && dst.length() == fs.size) {
                    if (fs.sha256.equalsIgnoreCase(sha256File(dst, cancelled))) continue;
                }
                File part = new File(tmpDir, fs.path + ".part");
                downloadFileWithResume(fs.url, part, fs.size, fs.path, i + 1, spec.files.length, cancelled, progress);
                if (progress != null) progress.onProgress("Verifying " + fs.path + "…", i + 1, spec.files.length, fs.size, fs.size);
                String sha = sha256File(part, cancelled);
                if (!fs.sha256.equalsIgnoreCase(sha)) {
                    part.delete();
                    throw new IOException("SHA-256 mismatch for " + fs.path);
                }
                if (dst.exists()) dst.delete();
                if (!part.renameTo(dst)) {
                    throw new IOException("Failed to finalize " + fs.path);
                }
            }
        }

        File sentinel = new File(tmpDir, ".sentinel");
        try (FileOutputStream fos = new FileOutputStream(sentinel)) {
            fos.write(spec.sentinelValue().getBytes(StandardCharsets.UTF_8));
        }

        deleteRecursively(finalDir);
        if (!tmpDir.renameTo(finalDir)) {
            // Fallback for Android FUSE filesystems where directory rename can fail
            if (!finalDir.isDirectory() && !finalDir.mkdirs()) {
                throw new IOException("Failed to create final model directory");
            }
            File[] kids = tmpDir.listFiles();
            if (kids != null) {
                for (File f : kids) {
                    File dst = new File(finalDir, f.getName());
                    if (!f.renameTo(dst)) {
                        throw new IOException("Failed to move " + f.getName());
                    }
                }
            }
            deleteRecursively(tmpDir);
        }
    }

    private static void downloadFileWithResume(
            String urlStr, File partFile, long expectedSize, String label,
            int itemNum, int totalItems, AtomicBoolean cancelled, DownloadProgress progress) throws Exception {
        long existing = partFile.isFile() ? partFile.length() : 0L;
        if (expectedSize > 0 && existing == expectedSize) return;
        if (expectedSize > 0 && existing > expectedSize) {
            partFile.delete();
            existing = 0L;
        }

        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(45000);
        if (existing > 0) {
            conn.setRequestProperty("Range", "bytes=" + existing + "-");
        }
        conn.connect();
        int code = conn.getResponseCode();
        boolean append = (code == 206 && existing > 0);
        if (code != 200 && code != 206) {
            conn.disconnect();
            throw new IOException("HTTP " + code + " downloading " + label);
        }
        long contentLen = conn.getContentLengthLong();
        long total = expectedSize > 0 ? expectedSize : (contentLen > 0 ? (append ? existing + contentLen : contentLen) : -1L);
        long readTotal = append ? existing : 0L;

        byte[] buf = new byte[131072];
        try (InputStream is = conn.getInputStream();
             FileOutputStream fos = new FileOutputStream(partFile, append)) {
            int n;
            while ((n = is.read(buf)) > 0) {
                if (cancelled != null && cancelled.get()) throw new IOException("Cancelled");
                fos.write(buf, 0, n);
                readTotal += n;
                if (progress != null) progress.onProgress("Downloading " + label, itemNum, totalItems, readTotal, total);
            }
        }
        finally {
            conn.disconnect();
        }
    }

    private static void extractZip(File zipFile, File destDir, AtomicBoolean cancelled, DownloadProgress progress) throws Exception {
        String canonicalDest = destDir.getCanonicalPath() + File.separator;
        long totalZip = zipFile.length();
        long extracted = 0L;
        byte[] buf = new byte[131072];
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile), 131072))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (cancelled != null && cancelled.get()) throw new IOException("Cancelled");
                String name = entry.getName();
                if (name == null || name.isEmpty() || name.startsWith("__MACOSX/")) continue;
                File outFile = new File(destDir, name);
                if (!outFile.getCanonicalPath().startsWith(canonicalDest)) {
                    throw new IOException("Invalid zip entry: " + name);
                }
                if (entry.isDirectory()) {
                    outFile.mkdirs();
                }
                else {
                    File parent = outFile.getParentFile();
                    if (parent != null && !parent.isDirectory()) parent.mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        int n;
                        while ((n = zis.read(buf)) > 0) {
                            if (cancelled != null && cancelled.get()) throw new IOException("Cancelled");
                            fos.write(buf, 0, n);
                            extracted += n;
                            if (progress != null) {
                                progress.onProgress("Extracting " + outFile.getName(), 1, 1, extracted, totalZip);
                            }
                        }
                    }
                }
                zis.closeEntry();
            }
        }
    }

    // ---- Chat Templates (matching PlayTranslate's validated MNN envelopes) ----

    public static String buildSystemPrompt(ModelSpec spec, String sourceLang, String targetLang, String customPrompt) {
        String srcCode = sourceLang != null ? sourceLang.toLowerCase(Locale.ENGLISH) : "ja";
        String tgtCode = targetLang != null ? targetLang.toLowerCase(Locale.ENGLISH) : "en";
        String srcName = langName(srcCode);
        String tgtName = langName(tgtCode);
        String extra = customPrompt != null ? customPrompt.trim() : "";
        if (spec == HY_MT2_1_8B) {
            // Names come back through NameFixer: as good as HY-MT2's terminology prompt in tests,
            // without re-reading the instruction for every line.
            StringBuilder sb = new StringBuilder();
            sb.append("<｜hy_begin▁of▁sentence｜><｜hy_User｜>")
              .append("Translate the following text into ").append(tgtName)
              .append(". Note that you should only output the translated result without any additional explanation");
            if (!extra.isEmpty()) {
                sb.append(". Additional rules: ").append(extra);
            }
            sb.append(":\n\n");
            return sb.toString();
        }
        if (spec == CAT_TRANSLATE_1_4B) {
            // Translates everything it is given, rules included, so no extra text here.
            return "<|user|>Translate the following " + srcName + " text into " + tgtName + ".\n\n";
        }
        if (spec == LFM2_350M_ENJP) {
            // Trained on exactly these two system prompts.
            return "<|startoftext|><|im_start|>system\nTranslate to " + ("ja".equals(tgtCode) ? "Japanese" : "English")
                + ".<|im_end|>\n";
        }
        StringBuilder sys = new StringBuilder();
        sys.append("You are a professional ").append(srcName).append(" (").append(srcCode)
           .append(") to ").append(tgtName).append(" (").append(tgtCode).append(") translator. ")
           .append("Your goal is to accurately convey the meaning and nuances of the original ").append(srcName)
           .append(" text while adhering to ").append(tgtName).append(" grammar, vocabulary, and cultural sensitivities.\n\n")
           .append("Produce only the ").append(tgtName).append(" translation, without any additional explanations or commentary.");
        if (!extra.isEmpty()) {
            sys.append("\n\nAdditional rules: ").append(extra);
        }
        if (spec == GEMMA_4_E2B) {
            return "<bos><|turn>system\n" + sys + "<turn|>\n";
        }
        // Qwen 3.5 2B
        return "<|im_start|>system\n" + sys + "<|im_end|>\n";
    }

    public static String buildUserPrompt(ModelSpec spec, String sourceLang, String targetLang, String text) {
        return buildUserPrompt(spec, sourceLang, targetLang, text, null, null, "");
    }

    /**
     * Builds the user prompt. [history] holds recent [source, translation] turns (instruction-following
     * models only) so they keep speaker gender, names and tone; [names] holds the name-list entries found
     * in this line (instruction-following models only); [prefill] starts the answer (e.g. the speaker's English name) and is not returned by
     * the model, so the caller puts it back in front.
     */
    public static String buildUserPrompt(
            ModelSpec spec, String sourceLang, String targetLang, String text, java.util.List<String[]> history,
            java.util.Map<String, String> names, String prefill) {
        String srcName = langName(sourceLang);
        String tgtName = langName(targetLang);
        String pre = prefill != null ? prefill : "";
        boolean hasNames = names != null && !names.isEmpty();
        if (spec == HY_MT2_1_8B) {
            return text + "<｜hy_Assistant｜>" + pre;
        }
        if (spec == CAT_TRANSLATE_1_4B) {
            return text + "</s><|assistant|>" + pre;
        }
        if (spec == LFM2_350M_ENJP) {
            return "<|im_start|>user\n" + text + "<|im_end|>\n<|im_start|>assistant\n" + pre;
        }

        StringBuilder sb = new StringBuilder();
        if (history != null && !history.isEmpty()) {
            for (String[] pair : history) {
                String histBody = "Please translate the following " + srcName + " text into " + tgtName + ":\n\n" + pair[0];
                if (spec == GEMMA_4_E2B) {
                    sb.append("<|turn>user\n").append(histBody).append("<turn|>\n")
                      .append("<|turn>model\n").append(pair[1]).append("<turn|>\n");
                }
                else {
                    sb.append("<|im_start|>user\n").append(histBody).append("<|im_end|>\n")
                      .append("<|im_start|>assistant\n<think>\n\n</think>\n\n").append(pair[1]).append("<|im_end|>\n");
                }
            }
        }
        StringBuilder userBody = new StringBuilder();
        if (hasNames) {
            userBody.append("Use these name translations: ");
            boolean first = true;
            for (java.util.Map.Entry<String, String> e : names.entrySet()) {
                if (!first) userBody.append(", ");
                userBody.append(e.getKey()).append(" = ").append(e.getValue());
                first = false;
            }
            userBody.append("\n\n");
        }
        userBody.append("Please translate the following ").append(srcName).append(" text into ").append(tgtName)
                .append(":\n\n").append(text);
        if (spec == GEMMA_4_E2B) {
            sb.append("<|turn>user\n").append(userBody).append("<turn|>\n<|turn>model\n").append(pre);
        }
        else {
            // Qwen 3.5 2B (non-thinking marker skips reasoning monologue)
            sb.append("<|im_start|>user\n").append(userBody).append("<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n").append(pre);
        }
        return sb.toString();
    }

    public static String cleanOutput(String raw) {
        if (raw == null) return "";
        String s = raw;
        int thinkEnd = s.indexOf("</think>");
        if (thinkEnd >= 0) {
            s = s.substring(thinkEnd + "</think>".length());
        }
        s = s.replace("<|im_end|>", "")
             .replace("</s>", "")
             .replace("\u2581", " ")
             .replace("<turn|>", "")
             .replace("<｜hy_place▁holder▁no▁2｜>", "")
             .trim();
        return s;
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

    private static String sha256File(File f, AtomicBoolean cancelled) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[131072];
        try (InputStream is = new FileInputStream(f)) {
            int n;
            while ((n = is.read(buf)) > 0) {
                if (cancelled != null && cancelled.get()) throw new IOException("Cancelled");
                md.update(buf, 0, n);
            }
        }
        return toHex(md.digest());
    }

    private static String sha256String(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        }
        catch (Exception e) {
            return "";
        }
    }

    private static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File c : kids) deleteRecursively(c);
            }
        }
        f.delete();
    }
}
