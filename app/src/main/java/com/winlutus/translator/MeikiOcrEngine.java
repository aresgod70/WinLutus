package com.winlutus.translator;

import android.graphics.Bitmap;
import android.graphics.Rect;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Pure-Java + MNN driver for Meiki OCR (Japanese game/VN D-FINE detector + horizontal/vertical recognizers).
 * Models are downloaded on demand into /storage/emulated/0/Winlutus/translator/meiki-ja/.
 */
public final class MeikiOcrEngine implements Closeable {
    public static final class TextBlock {
        public final Rect bounds;
        public final String text;
        public final boolean vertical;
        /** Rows of text in the block. */
        public final int lineCount;

        public TextBlock(Rect bounds, String text, boolean vertical) {
            this(bounds, text, vertical, 1);
        }

        public TextBlock(Rect bounds, String text, boolean vertical, int lineCount) {
            this.bounds = bounds;
            this.text = text;
            this.vertical = vertical;
            this.lineCount = lineCount;
        }
    }

    public interface DownloadProgress {
        void onProgress(String fileName, int fileIndex, int totalFiles, long bytesRead, long totalBytes);
    }

    private static final String[] MODEL_FILES = {
        "det.mnn",
        "rec_horizontal.mnn",
        "rec_vertical.mnn"
    };
    private static final String[] MODEL_URLS = {
        "https://packs.playtranslate.com/models/playtranslate/ocr-models/meiki-ja/det.mnn",
        "https://packs.playtranslate.com/models/playtranslate/ocr-models/meiki-ja/rec_horizontal.mnn",
        "https://packs.playtranslate.com/models/playtranslate/ocr-models/meiki-ja/rec_vertical.mnn"
    };
    private static final String[] MODEL_SHA256 = {
        "7ff93668ddd0cf454b18e44ac398d050758fd5bdfcaf2805d943af70f4d6373b",
        "a018031161d1c967d57ec9bd379368f8595f912e31b3a1492c7aaa23871832b9",
        "492169ab5dc65ccf8df2d4e73c6b48041aceb99db7614cec5a72f0f95eaef095"
    };

    private static final int DET_W = 960;
    private static final int DET_H = 544;
    private static final float DET_CONF = 0.4f;
    private static final float DET_DEDUP_IOU = 0.8f;

    private static final int REC_H_W = 960;
    private static final int REC_H_H = 32;
    private static final int REC_V_W = 32;
    private static final int REC_V_H = 480;
    private static final float REC_CONF = 0.25f;
    private static final float OVERLAP = 0.3f;
    // The detector's line boxes sit tight on the glyphs; the recognizer drops or misreads the first/last
    // character (a leading 「, a dakuten on a short name) unless the crop has some margin.
    private static final float CROP_PAD_X = 0.15f;
    private static final float CROP_PAD_Y = 0.075f;

    private final MnnInterpreter det;
    private final MnnInterpreter recH;
    private final MnnInterpreter recV;

    private MeikiOcrEngine(MnnInterpreter det, MnnInterpreter recH, MnnInterpreter recV) {
        this.det = det;
        this.recH = recH;
        this.recV = recV;
    }

    public static boolean isInstalled() {
        File dir = TranslatorConfig.getMeikiModelDir();
        for (String name : MODEL_FILES) {
            File f = new File(dir, name);
            if (!f.isFile() || f.length() < 1024 * 1024) return false;
        }
        return MnnInterpreter.isNativeAvailable();
    }

    public static void deleteModels() {
        File dir = TranslatorConfig.getMeikiModelDir();
        if (!dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) f.delete();
        }
    }

    public static void downloadModels(DownloadProgress progress) throws Exception {
        File dir = TranslatorConfig.getMeikiModelDir();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IllegalStateException("Cannot create folder: " + dir.getAbsolutePath());
        }

        for (int i = 0; i < MODEL_FILES.length; i++) {
            String name = MODEL_FILES[i];
            File target = new File(dir, name);
            if (target.isFile() && target.length() > 1024 * 1024) continue;

            File tmp = new File(dir, name + ".tmp");
            if (tmp.exists()) tmp.delete();

            HttpURLConnection conn = (HttpURLConnection) new URL(MODEL_URLS[i]).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.connect();
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new IllegalStateException("HTTP " + code + " downloading " + name);
            }
            long total = conn.getContentLengthLong();
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            long readTotal = 0;
            try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
                int n;
                while ((n = is.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    md.update(buf, 0, n);
                    readTotal += n;
                    if (progress != null) progress.onProgress(name, i + 1, MODEL_FILES.length, readTotal, total);
                }
            }
            finally {
                conn.disconnect();
            }

            String hex = toHex(md.digest());
            if (!MODEL_SHA256[i].equalsIgnoreCase(hex)) {
                tmp.delete();
                throw new IllegalStateException("SHA-256 mismatch for " + name);
            }
            if (!tmp.renameTo(target)) {
                tmp.delete();
                throw new IllegalStateException("Failed to save " + target.getAbsolutePath());
            }
        }
    }

    public static MeikiOcrEngine open() {
        File dir = TranslatorConfig.getMeikiModelDir();
        // Use Normal (fp32) precision for detector & recognizers to avoid fp16 score underflow on some SoCs
        MnnInterpreter det = MnnInterpreter.fromFile(new File(dir, "det.mnn").getAbsolutePath(), 4, 0);
        MnnInterpreter recH = MnnInterpreter.fromFile(new File(dir, "rec_horizontal.mnn").getAbsolutePath(), 4, 0);
        MnnInterpreter recV = MnnInterpreter.fromFile(new File(dir, "rec_vertical.mnn").getAbsolutePath(), 4, 0);
        return new MeikiOcrEngine(det, recH, recV);
    }

    public synchronized List<TextBlock> recognizeFrame(Bitmap bitmap) {
        List<DetBox> boxes = detect(bitmap);
        if (boxes.isEmpty()) return Collections.emptyList();

        List<TextBlock> lines = new ArrayList<>();
        for (DetBox db : boxes) {
            Rect r = db.rect;
            int w = r.width();
            int h = r.height();
            if (w < 2 || h < 2) continue;
            boolean vertical = h > w * 1.3f;
            int across = vertical ? w : h;
            int padAlong = Math.round(across * CROP_PAD_X);
            int padAcross = Math.round(across * CROP_PAD_Y);
            int padX = vertical ? padAcross : padAlong;
            int padY = vertical ? padAlong : padAcross;
            int cl = Math.max(0, r.left - padX);
            int ct = Math.max(0, r.top - padY);
            int cr = Math.min(bitmap.getWidth(), r.right + padX);
            int cb = Math.min(bitmap.getHeight(), r.bottom + padY);
            Bitmap crop = Bitmap.createBitmap(bitmap, cl, ct, cr - cl, cb - ct);
            RecResult rec;
            try {
                rec = recognizeLong(crop, vertical, 2);
            }
            finally {
                if (crop != bitmap) crop.recycle();
            }
            List<List<CharCand>> segments = splitAtGaps(rec.chars);
            for (List<CharCand> seg : segments) {
                StringBuilder sb = new StringBuilder(seg.size());
                for (CharCand c : seg) sb.append(c.s);
                String text = stripCursorMarks(sb.toString());
                if (text.isEmpty()) continue;
                Rect sr = r;
                if (segments.size() > 1) {
                    int a = Math.round(seg.get(0).lo * rec.toCrop);
                    int b = Math.round(seg.get(seg.size() - 1).hi * rec.toCrop);
                    if (vertical) {
                        sr = new Rect(r.left, clamp(ct + a, r.top, r.bottom - 1), r.right, clamp(ct + b, r.top + 1, r.bottom));
                    }
                    else {
                        sr = new Rect(clamp(cl + a, r.left, r.right - 1), r.top, clamp(cl + b, r.left + 1, r.right), r.bottom);
                    }
                    if (sr.width() < 2 || sr.height() < 2) sr = r;
                }
                lines.add(new TextBlock(sr, text, vertical));
            }
        }
        return groupNearbyLines(dropCovered(lines));
    }

    /**
     * Menus laid out in one row (title screen "はじめから　つづきから　オプション…") come back from the
     * detector as a single line. Split where the gap between two characters is wider than ~0.6 of a
     * character, except after sentence punctuation or inside brackets, where dialogue uses full-width spaces.
     */
    private static List<List<CharCand>> splitAtGaps(List<CharCand> chars) {
        List<List<CharCand>> out = new ArrayList<>();
        if (chars.isEmpty()) return out;
        if (chars.size() < 4) {
            out.add(chars);
            return out;
        }
        // Prose: a row with 、 or 。 before its last character is sentence text, not a row of menu items.
        // Its gaps are characters the recognizer dropped (生活 -> 生, 普段 -> 段), and a row wrapped mid-word
        // ("…ゲームをし") doesn't end like a sentence either.
        for (int i = 0; i < chars.size() - 1; i++) {
            String t = chars.get(i).s;
            if (t.length() == 1 && "\u3001\u3002\uff0c\uff0e".indexOf(t.charAt(0)) >= 0) {
                out.add(chars);
                return out;
            }
        }
        float[] widths = new float[chars.size()];
        for (int i = 0; i < widths.length; i++) widths[i] = chars.get(i).hi - chars.get(i).lo;
        Arrays.sort(widths);
        float minGap = widths[widths.length / 2] * 0.6f;
        List<CharCand> cur = new ArrayList<>();
        // A line closing a quote opened on an earlier line ("…ふ、ふふふふっ」") is inside the quote until
        // its closing bracket; a gap there is a missed 、, not a menu column.
        int opens = 0, closes = 0;
        for (CharCand c : chars) {
            if (c.s.length() != 1) continue;
            if (OPEN_BRACKETS.indexOf(c.s.charAt(0)) >= 0) opens++;
            else if (CLOSE_BRACKETS.indexOf(c.s.charAt(0)) >= 0) closes++;
        }
        int depth = Math.max(0, closes - opens);
        // A dialogue row ending a sentence ("…なのよ♪また今度お話聞かせてね！") can have a wide gap where a
        // symbol the recognizer dropped (♪, ♥) sat. Menu items in a row are short and don't end in 。！？.
        String lastS = chars.get(chars.size() - 1).s;
        boolean endsSentence = lastS.length() == 1
            && ("\u3002\uff01\uff1f!?\u2026".indexOf(lastS.charAt(0)) >= 0 || PAUSE_END.indexOf(lastS.charAt(0)) >= 0);
        for (int i = 0; i < chars.size(); i++) {
            CharCand c = chars.get(i);
            if (!cur.isEmpty()) {
                CharCand prev = cur.get(cur.size() - 1);
                boolean afterPunct = prev.s.length() == 1 && NO_SPLIT_AFTER.indexOf(prev.s.charAt(0)) >= 0;
                // A full-width space after a cut-off sound ("こんなのっ　気持ちいい！") is a pause in speech.
                boolean afterPause = prev.s.length() == 1 && PAUSE_END.indexOf(prev.s.charAt(0)) >= 0;
                boolean insideSentence = endsSentence && chars.size() - i >= 3 && (cur.size() >= 8 || afterPause);
                if (c.lo - prev.hi > minGap && depth <= 0 && !afterPunct && !insideSentence) {
                    out.add(cur);
                    cur = new ArrayList<>();
                }
            }
            if (c.s.length() == 1) {
                if (OPEN_BRACKETS.indexOf(c.s.charAt(0)) >= 0) depth++;
                else if (CLOSE_BRACKETS.indexOf(c.s.charAt(0)) >= 0) depth--;
            }
            cur.add(c);
        }
        out.add(cur);
        return out;
    }

    private static final String NO_SPLIT_AFTER = "\uff01\uff1f!?\u3002\u3001\u2026\u300d\u300f\uff09)\u266a\u2665\u2661\u2606\u2605";
    private static final String PAUSE_END = "\u3063\u30c3\u3041\u3043\u3045\u3047\u3049\u3083\u3085\u3087\u30a1\u30a3\u30a5\u30a7\u30a9\u30fc\uff5e\u301c";
    private static final String OPEN_BRACKETS = "\u300c\u300e\uff08(\u3010";
    private static final String CLOSE_BRACKETS = "\u300d\u300f\uff09)\u3011";

    /** Drops a block lying mostly inside a bigger one (the detector also boxes single items of a row). */
    static List<TextBlock> dropCovered(List<TextBlock> lines) {
        if (lines.size() < 2) return lines;
        boolean[] drop = new boolean[lines.size()];
        for (int i = 0; i < lines.size(); i++) {
            for (int j = 0; j < lines.size(); j++) {
                if (i == j || drop[i] || drop[j]) continue;
                Rect a = lines.get(i).bounds, b = lines.get(j).bounds;
                long areaA = (long) a.width() * a.height(), areaB = (long) b.width() * b.height();
                if (areaA > areaB || (areaA == areaB && i < j)) continue;
                int iw = Math.min(a.right, b.right) - Math.max(a.left, b.left);
                int ih = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
                if (iw > 0 && ih > 0 && (long) iw * ih > areaA * 0.6f) drop[i] = true;
            }
        }
        List<TextBlock> out = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) if (!drop[i]) out.add(lines.get(i));
        return out;
    }

    private static final class RecResult {
        static final RecResult EMPTY = new RecResult(Collections.emptyList(), 1f);
        final List<CharCand> chars;
        /** Canvas units along the reading axis -> crop pixels. */
        final float toCrop;
        /** the recognizer gave (nearly) as many characters as it can output: some may be missing */
        boolean capped;
        RecResult(List<CharCand> chars, float toCrop) { this.chars = chars; this.toCrop = toCrop; }
    }

    /**
     * The recognizer outputs a fixed number of characters (48). A longer row (a full-width dialogue line
     * of 50+ characters) loses its lowest-scoring ones, often complex kanji (生活 -> 生, 普段 -> 段).
     * When the result is capped, read the row again as two halves overlapping by about a character,
     * keeping from each half the characters whose middle is on its side of the cut.
     */
    private RecResult recognizeLong(Bitmap crop, boolean vertical, int depth) {
        RecResult rec = recognizeCrop(crop, vertical);
        int along = vertical ? crop.getHeight() : crop.getWidth();
        int across = vertical ? crop.getWidth() : crop.getHeight();
        if (!rec.capped || depth <= 0 || along < across * 8) return rec;

        int mid = along / 2;
        int overlap = Math.max(4, across);
        int aEnd = Math.min(along, mid + overlap);
        int bStart = Math.max(0, mid - overlap);
        Bitmap a = vertical ? Bitmap.createBitmap(crop, 0, 0, crop.getWidth(), aEnd)
                            : Bitmap.createBitmap(crop, 0, 0, aEnd, crop.getHeight());
        Bitmap b = vertical ? Bitmap.createBitmap(crop, 0, bStart, crop.getWidth(), along - bStart)
                            : Bitmap.createBitmap(crop, bStart, 0, along - bStart, crop.getHeight());
        RecResult ra, rb;
        try {
            ra = recognizeLong(a, vertical, depth - 1);
            rb = recognizeLong(b, vertical, depth - 1);
        }
        finally {
            if (a != crop) a.recycle();
            if (b != crop) b.recycle();
        }
        List<CharCand> merged = new ArrayList<>();
        for (CharCand c : ra.chars) {
            float lo = c.lo * ra.toCrop, hi = c.hi * ra.toCrop;
            if ((lo + hi) / 2f < mid) merged.add(new CharCand(c.s, c.score, lo, hi));
        }
        for (CharCand c : rb.chars) {
            float lo = c.lo * rb.toCrop + bStart, hi = c.hi * rb.toCrop + bStart;
            if ((lo + hi) / 2f >= mid) merged.add(new CharCand(c.s, c.score, lo, hi));
        }
        // keep the single read when the halves found fewer characters (blank or garbled halves)
        if (merged.size() <= rec.chars.size()) return rec;
        return new RecResult(merged, 1f);
    }

    private static final class DetBox {
        final Rect rect;
        final float score;
        DetBox(Rect rect, float score) { this.rect = rect; this.score = score; }
    }

    private List<DetBox> detect(Bitmap bitmap) {
        float scale = Math.min((float) DET_W / bitmap.getWidth(), (float) DET_H / bitmap.getHeight());
        int newW = Math.min(DET_W, Math.max(1, Math.round(bitmap.getWidth() * scale)));
        int newH = Math.min(DET_H, Math.max(1, Math.round(bitmap.getHeight() * scale)));

        Bitmap scaled = scaleSmooth(bitmap, newW, newH);
        int[] px = new int[newW * newH];
        scaled.getPixels(px, 0, newW, 0, 0, newW, newH);
        if (scaled != bitmap) scaled.recycle();

        float[] input = new float[3 * DET_W * DET_H];
        int plane = DET_W * DET_H;
        for (int y = 0; y < newH; y++) {
            int src = y * newW;
            int dst = y * DET_W;
            for (int x = 0; x < newW; x++) {
                int p = px[src + x];
                int d = dst + x;
                input[d] = (p & 0xff) / 255f;
                input[plane + d] = ((p >>> 8) & 0xff) / 255f;
                input[2 * plane + d] = ((p >>> 16) & 0xff) / 255f;
            }
        }

        List<MnnInterpreter.NamedTensor> outs = det.runMulti(Arrays.asList(
            new MnnInterpreter.NamedTensor("images", new int[]{1, 3, DET_H, DET_W}, input),
            new MnnInterpreter.NamedTensor("orig_target_sizes", new int[]{1, 2}, new int[]{DET_W, DET_H})
        ));
        float[] boxes = boxesOf(outs);
        float[] scores = scoresOf(outs);
        if (boxes == null || scores == null) return Collections.emptyList();

        float inv = 1f / scale;
        List<DetBox> kept = new ArrayList<>();
        for (int i = 0; i < scores.length; i++) {
            if (scores[i] < DET_CONF) continue;
            int x1 = clamp(Math.round(boxes[i * 4] * inv), 0, bitmap.getWidth() - 1);
            int y1 = clamp(Math.round(boxes[i * 4 + 1] * inv), 0, bitmap.getHeight() - 1);
            int x2 = clamp(Math.round(boxes[i * 4 + 2] * inv), 1, bitmap.getWidth());
            int y2 = clamp(Math.round(boxes[i * 4 + 3] * inv), 1, bitmap.getHeight());
            if (x2 - x1 >= 2 && y2 - y1 >= 2) {
                kept.add(new DetBox(new Rect(x1, y1, x2, y2), scores[i]));
            }
        }
        return dedupByIou(kept);
    }

    private RecResult recognizeCrop(Bitmap crop, boolean vertical) {
        int cropW = crop.getWidth();
        int cropH = crop.getHeight();
        int iw = vertical ? REC_V_W : REC_H_W;
        int ih = vertical ? REC_V_H : REC_H_H;

        int newW, newH;
        if (vertical) {
            newW = iw;
            newH = Math.max(1, (int) Math.round(cropH * ((double) iw / cropW)));
            if (newH > ih) {
                newH = ih;
                newW = Math.max(1, (int) Math.round(cropW * ((double) ih / cropH)));
            }
        }
        else {
            newH = ih;
            newW = Math.max(1, (int) Math.round(cropW * ((double) ih / cropH)));
            if (newW > iw) {
                newW = iw;
                newH = Math.max(1, (int) Math.round(cropH * ((double) iw / cropW)));
            }
        }

        Bitmap scaled = scaleSmooth(crop, newW, newH);
        int[] px = new int[newW * newH];
        scaled.getPixels(px, 0, newW, 0, 0, newW, newH);
        if (scaled != crop) scaled.recycle();

        float[] input = new float[3 * iw * ih];
        int plane = iw * ih;
        for (int y = 0; y < newH; y++) {
            int src = y * newW;
            int dst = y * iw;
            for (int x = 0; x < newW; x++) {
                int p = px[src + x];
                int d = dst + x;
                input[d] = (p & 0xff) / 255f;
                input[plane + d] = ((p >>> 8) & 0xff) / 255f;
                input[2 * plane + d] = ((p >>> 16) & 0xff) / 255f;
            }
        }

        MnnInterpreter session = vertical ? recV : recH;
        List<MnnInterpreter.NamedTensor> outs = session.runMulti(Arrays.asList(
            new MnnInterpreter.NamedTensor("images", new int[]{1, 3, ih, iw}, input),
            new MnnInterpreter.NamedTensor("orig_target_sizes", new int[]{1, 2}, new int[]{iw, ih})
        ));
        int[] codes = codesOf(outs);
        float[] boxes = boxesOf(outs);
        float[] scores = scoresOf(outs);
        if (codes == null || boxes == null || scores == null) return RecResult.EMPTY;

        int axLo = vertical ? 1 : 0;
        List<CharCand> cands = new ArrayList<>();
        for (int i = 0; i < scores.length; i++) {
            if (scores[i] < REC_CONF) continue;
            int cp = i < codes.length ? codes[i] : 0;
            if (cp <= 0) continue;
            try {
                String ch = new String(Character.toChars(cp));
                float lo = boxes[i * 4 + axLo];
                float hi = boxes[i * 4 + axLo + 2];
                cands.add(new CharCand(ch, scores[i], lo, hi));
            }
            catch (Exception ignored) {}
        }

        Collections.sort(cands, (a, b) -> Float.compare(b.score, a.score));
        List<CharCand> kept = new ArrayList<>();
        for (CharCand c : cands) {
            float wdt = (c.hi - c.lo) + 1e-6f;
            boolean overlapped = false;
            for (CharCand k : kept) {
                float ov = Math.max(0f, Math.min(c.hi, k.hi) - Math.max(c.lo, k.lo));
                if (ov / wdt > OVERLAP) {
                    overlapped = true;
                    break;
                }
            }
            if (!overlapped) kept.add(c);
        }
        Collections.sort(kept, Comparator.comparingDouble(a -> a.lo));

        if (kept.isEmpty()) return RecResult.EMPTY;
        if (kept.size() <= 4) {
            float sumScore = 0f;
            for (CharCand c : kept) sumScore += c.score;
            if (sumScore / kept.size() < 0.45f) return RecResult.EMPTY;
        }

        RecResult result = new RecResult(kept, vertical ? (float) cropH / newH : (float) cropW / newW);
        result.capped = kept.size() >= scores.length - 4;
        return result;
    }

    /**
     * Bitmap.createScaledBitmap filters bilinearly from the 4 nearest pixels only, so a large shrink skips
     * pixels and thin strokes (dakuten, small kana) break up. Halve in steps first (each 2x step averages
     * 2x2 blocks), then do the final bilinear step from less than 2x away.
     */
    static Bitmap scaleSmooth(Bitmap src, int w, int h) {
        Bitmap cur = src;
        while (cur.getWidth() >= w * 2 && cur.getHeight() >= h * 2) {
            Bitmap half = Bitmap.createScaledBitmap(cur, Math.max(1, cur.getWidth() / 2),
                Math.max(1, cur.getHeight() / 2), true);
            if (cur != src) cur.recycle();
            cur = half;
        }
        if (cur.getWidth() == w && cur.getHeight() == h) return cur;
        Bitmap out = Bitmap.createScaledBitmap(cur, w, h, true);
        if (cur != src && cur != out) cur.recycle();
        return out;
    }

    /** Drops message-advance cursors / arrows and border pipes read at the ends of a line. */
    static String stripCursorMarks(String text) {
        String marks = "\u25bc\u25bd\u25b2\u25b3\u25b8\u25be\u25c2\u25c0\u25b6\u25ba\u25c4\u2193\u2191\u2190\u2192\u21b5\u21a9|";
        int a = 0, b = text.length();
        while (a < b && (Character.isWhitespace(text.charAt(a)) || marks.indexOf(text.charAt(a)) >= 0)) a++;
        while (b > a && (Character.isWhitespace(text.charAt(b - 1)) || marks.indexOf(text.charAt(b - 1)) >= 0)) b--;
        return text.substring(a, b);
    }

    private static final class CharCand {
        final String s;
        final float score, lo, hi;
        CharCand(String s, float score, float lo, float hi) {
            this.s = s; this.score = score; this.lo = lo; this.hi = hi;
        }
    }

    /** Groups adjacent horizontal dialogue lines into coherent paragraphs so translation has full sentence context. */
    static List<TextBlock> groupNearbyLines(List<TextBlock> lines) {
        if (lines.size() <= 1) return lines;
        List<TextBlock> horiz = new ArrayList<>();
        List<TextBlock> vert = new ArrayList<>();
        for (TextBlock tb : lines) {
            if (tb.vertical) vert.add(tb);
            else horiz.add(tb);
        }
        Collections.sort(horiz, Comparator.comparingInt(a -> a.bounds.top));
        List<TextBlock> grouped = new ArrayList<>();
        List<Integer> groupLineCounts = new ArrayList<>();
        List<Rect> lastLines = new ArrayList<>();
        for (TextBlock tb : horiz) {
            boolean merged = false;
            for (int i = grouped.size() - 1; i >= 0; i--) {
                TextBlock prev = grouped.get(i);
                int lineCount = groupLineCounts.get(i);
                // Dialogue paragraphs are 1-4 lines; 5+ stacked lines are menus/lists
                if (lineCount >= 4) continue;
                int singleLineH = Math.max(8, prev.bounds.height() / lineCount);
                int h2 = tb.bounds.height();
                int minH = Math.max(8, Math.min(singleLineH, h2));
                int maxH = Math.max(singleLineH, h2);
                int vGap = tb.bounds.top - prev.bounds.bottom;
                boolean similarSize = maxH <= minH * 1.55f;
                // Keep stacked menu/choice items and speaker headers separate:
                // 1) Two short lines (<= 10 chars each, e.g. "はい"/"いいえ", even with punctuation/brackets)
                //    are choices/menu rows, never a wrapped paragraph (wrapped line 1 is longer).
                // 2) Short standalone labels (<= 12 chars without sentence punctuation).
                // 3) Speaker name header above dialogue: either followed by an opening quote ("「"/"『"/"（"),
                //    OR much narrower than the line below it (< 62% width, e.g. "エリル", "【エリル】", "？？？")
                //    since a wrapped paragraph's first line always fills most of the box width.
                String prevTrim = prev.text.trim();
                String curTrim = tb.text.trim();
                boolean bothVeryShort = (lineCount == 1)
                    && prevTrim.length() <= 10
                    && curTrim.length() <= 10;
                boolean hasSentencePunct = prevTrim.indexOf('。') >= 0
                    || prevTrim.indexOf('！') >= 0
                    || prevTrim.indexOf('、') >= 0
                    || prevTrim.indexOf('…') >= 0
                    || prevTrim.indexOf('「') >= 0
                    || prevTrim.indexOf('『') >= 0;
                boolean speakerHeader = (lineCount == 1)
                    && prevTrim.length() <= 12
                    && !hasSentencePunct
                    && (prev.bounds.width() < tb.bounds.width() * 0.62f
                        || curTrim.startsWith("「") || curTrim.startsWith("『") || curTrim.startsWith("（"));
                boolean looksLikeMenuPair = bothVeryShort || speakerHeader
                    || (isShortMenuLabel(prev.text, minH, prev.bounds.width())
                        && isShortMenuLabel(tb.text, minH, tb.bounds.width()));
                boolean sameLeftCol = Math.abs(prev.bounds.left - tb.bounds.left) <= minH * 2.0f;
                boolean hOverlap = tb.bounds.left < prev.bounds.right + minH * 0.4f
                    && prev.bounds.left < tb.bounds.right + minH * 0.4f;
                if (!looksLikeMenuPair && similarSize && sameLeftCol
                        && vGap >= -minH * 0.30f && vGap <= minH * 0.65f && hOverlap) {
                    Rect mergedRect = new Rect(
                        Math.min(prev.bounds.left, tb.bounds.left),
                        Math.min(prev.bounds.top, tb.bounds.top),
                        Math.max(prev.bounds.right, tb.bounds.right),
                        Math.max(prev.bounds.bottom, tb.bounds.bottom)
                    );
                    grouped.set(i, new TextBlock(mergedRect, prev.text + tb.text, false, lineCount + 1));
                    groupLineCounts.set(i, lineCount + 1);
                    lastLines.set(i, new Rect(tb.bounds));
                    merged = true;
                    break;
                }
            }
            if (!merged) {
                grouped.add(tb);
                groupLineCounts.add(1);
                lastLines.add(new Rect(tb.bounds));
            }
        }
        joinRowPieces(grouped, groupLineCounts, lastLines);
        // Sort vertical lines right-to-left (Japanese tategaki reading order)
        Collections.sort(vert, (a, b) -> Integer.compare(b.bounds.right, a.bounds.right));
        grouped.addAll(vert);
        return grouped;
    }

    /**
     * A paragraph's last row can come back in pieces ("こんなのっ" | "気持ちよすぎて…") when the splitter took a
     * pause for a menu gap; the first piece joins the paragraph, the rest would be boxes of their own drawn
     * over its translation. Pieces on that row, right of it and close by, belong to the paragraph.
     */
    static void joinRowPieces(List<TextBlock> grouped, List<Integer> counts, List<Rect> lastLines) {
        for (int g = 0; g < grouped.size(); g++) {
            if (counts.get(g) < 2) continue;
            boolean changed = true;
            while (changed) {
                changed = false;
                Rect last = lastLines.get(g);
                int h = Math.max(8, last.height());
                int best = -1;
                for (int k = 0; k < grouped.size(); k++) {
                    if (k == g || counts.get(k) != 1) continue;
                    Rect b = grouped.get(k).bounds;
                    int ov = Math.min(b.bottom, last.bottom) - Math.max(b.top, last.top);
                    boolean sameRow = ov >= Math.min(b.height(), h) * 0.6f && b.height() <= h * 1.5f;
                    boolean rightOf = b.left >= last.right - h / 2 && b.left - last.right <= h * 4;
                    if (sameRow && rightOf && (best < 0 || b.left < grouped.get(best).bounds.left)) best = k;
                }
                if (best >= 0) {
                    TextBlock gb = grouped.get(g), pb = grouped.get(best);
                    Rect r = new Rect(gb.bounds);
                    r.union(pb.bounds);
                    grouped.set(g, new TextBlock(r, gb.text + pb.text, false, gb.lineCount));
                    Rect nl = new Rect(last);
                    nl.union(pb.bounds);
                    lastLines.set(g, nl);
                    grouped.remove(best);
                    counts.remove(best);
                    lastLines.remove(best);
                    if (best < g) g--;
                    changed = true;
                }
            }
        }
    }

    private static boolean isShortMenuLabel(String text, int lineH, int boxW) {
        if (text == null) return true;
        String s = text.trim();
        if (s.length() > 12 || boxW > lineH * 13) return false;
        // Dialogue lines typically contain sentence/clause punctuation or are longer
        if (s.indexOf('。') >= 0 || s.indexOf('、') >= 0 || s.indexOf('「') >= 0
            || s.indexOf('」') >= 0 || s.indexOf('！') >= 0 || s.indexOf('？') >= 0
            || s.indexOf('!') >= 0 || s.indexOf('?') >= 0) {
            return false;
        }
        return true;
    }

    private static List<DetBox> dedupByIou(List<DetBox> boxes) {
        if (boxes.size() < 2) return boxes;
        List<Integer> order = new ArrayList<>(boxes.size());
        for (int i = 0; i < boxes.size(); i++) order.add(i);
        Collections.sort(order, (a, b) -> Float.compare(boxes.get(b).score, boxes.get(a).score));

        boolean[] suppressed = new boolean[boxes.size()];
        for (int oi = 0; oi < order.size(); oi++) {
            int i = order.get(oi);
            if (suppressed[i]) continue;
            for (int oj = oi + 1; oj < order.size(); oj++) {
                int j = order.get(oj);
                if (!suppressed[j] && iou(boxes.get(i).rect, boxes.get(j).rect) > DET_DEDUP_IOU) {
                    suppressed[j] = true;
                }
            }
        }
        List<DetBox> out = new ArrayList<>();
        for (int i = 0; i < boxes.size(); i++) {
            if (!suppressed[i]) out.add(boxes.get(i));
        }
        return out;
    }

    private static float iou(Rect a, Rect b) {
        int iw = Math.min(a.right, b.right) - Math.max(a.left, b.left);
        int ih = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
        if (iw <= 0 || ih <= 0) return 0f;
        float inter = (float) iw * ih;
        return inter / ((float) a.width() * a.height() + (float) b.width() * b.height() - inter);
    }

    private static int[] codesOf(List<MnnInterpreter.NamedTensor> outs) {
        for (MnnInterpreter.NamedTensor t : outs) if (t.isInt()) return t.ints;
        return null;
    }

    private static float[] boxesOf(List<MnnInterpreter.NamedTensor> outs) {
        for (MnnInterpreter.NamedTensor t : outs) if (!t.isInt() && t.shape.length >= 3) return t.floats;
        return null;
    }

    private static float[] scoresOf(List<MnnInterpreter.NamedTensor> outs) {
        for (MnnInterpreter.NamedTensor t : outs) if (!t.isInt() && t.shape.length < 3) return t.floats;
        return null;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    @Override
    public synchronized void close() {
        det.close();
        recH.close();
        recV.close();
    }
}
