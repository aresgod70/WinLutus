package com.winlator.core;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import com.winlator.container.Shortcut;
import com.winlator.html5.Html5Archive;
import com.winlator.html5.Html5Game;
import com.winlator.krkr2.KrkrGame;
import com.winlator.krkr2.KrkrGameScanner;
import com.winlator.mkxp.MkxpGame;
import com.winlator.win32.PEParser;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Loads, extracts, and caches cover art for Native Games (KiriKiri2, RPG Maker XP/VX/Ace,
 * HTML5 / RPG Maker MV & MZ / TyranoScript) with fallback to each game's icon.
 */
public final class NativeCoverArt {
    private static final int MAX_COVER_DIM = 512;
    private static final int MAX_CUSTOM_COVER_DIM = 640;
    private static final int MIN_COVER_DIM = 120;

    public static final class Result {
        public final Bitmap bitmap;
        public final boolean isCover;

        public Result(Bitmap bitmap, boolean isCover) {
            this.bitmap = bitmap;
            this.isCover = isCover;
        }
    }

    private NativeCoverArt() {}

    private static File customCoverFile(File gamesDir, String id) {
        return new File(gamesDir, id + "_custom_cover.jpg");
    }

    private static File autoCoverFile(File gamesDir, String id) {
        return new File(gamesDir, id + "_cover.jpg");
    }

    private static File noCoverMarker(File gamesDir, String id) {
        return new File(gamesDir, id + "_nocover");
    }

    public static boolean hasCustomCover(File gamesDir, String id) {
        return gamesDir != null && id != null && customCoverFile(gamesDir, id).isFile();
    }

    public static boolean saveCustomCover(Context context, File gamesDir, String id, Uri imageUri) {
        if (context == null || gamesDir == null || id == null || imageUri == null) return false;
        try {
            byte[] raw = readAllBytes(context, imageUri, 20 * 1024 * 1024);
            if (raw == null || raw.length == 0) return false;
            Bitmap bmp = decodeScaled(raw, MAX_CUSTOM_COVER_DIM);
            if (bmp == null) return false;
            File out = customCoverFile(gamesDir, id);
            boolean ok = writeJpeg(out, bmp, 90);
            bmp.recycle();
            if (ok) noCoverMarker(gamesDir, id).delete();
            return ok;
        }
        catch (Exception e) {
            return false;
        }
    }

    public static void clearCustomCover(File gamesDir, String id) {
        if (gamesDir == null || id == null) return;
        customCoverFile(gamesDir, id).delete();
    }

    public static void deleteCovers(File gamesDir, String id) {
        if (gamesDir == null || id == null) return;
        customCoverFile(gamesDir, id).delete();
        autoCoverFile(gamesDir, id).delete();
        noCoverMarker(gamesDir, id).delete();
    }

    public static Result loadForKrkr(Context context, KrkrGame game) {
        if (context == null || game == null) return null;
        File gamesDir = KrkrGame.getGamesDir(context);
        Result cached = loadCachedCover(gamesDir, game.id);
        if (cached != null) return cached;

        if (!noCoverMarker(gamesDir, game.id).exists() && game.gameDir != null && game.gameDir.isDirectory()) {
            Bitmap cover = extractKrkrCover(game.gameDir);
            if (cover != null) {
                writeJpeg(autoCoverFile(gamesDir, game.id), cover, 86);
                return new Result(cover, true);
            }
            touchMarker(noCoverMarker(gamesDir, game.id));
        }

        Bitmap icon = game.getIcon(context);
        return icon != null ? new Result(icon, false) : null;
    }

    public static Result loadForMkxp(Context context, MkxpGame game) {
        if (context == null || game == null) return null;
        File gamesDir = MkxpGame.getGamesDir(context);
        Result cached = loadCachedCover(gamesDir, game.id);
        if (cached != null) return cached;

        if (!noCoverMarker(gamesDir, game.id).exists() && game.gameDir != null && game.gameDir.isDirectory()) {
            Bitmap cover = extractMkxpCover(game.gameDir);
            if (cover != null) {
                writeJpeg(autoCoverFile(gamesDir, game.id), cover, 86);
                return new Result(cover, true);
            }
            touchMarker(noCoverMarker(gamesDir, game.id));
        }

        Bitmap icon = game.getIcon(context);
        return icon != null ? new Result(icon, false) : null;
    }

    public static Result loadForHtml5(Context context, Html5Game game) {
        if (context == null || game == null) return null;
        File gamesDir = Html5Game.getGamesDir(context);
        Result cached = loadCachedCover(gamesDir, game.id);
        if (cached != null) return cached;

        if (!noCoverMarker(gamesDir, game.id).exists() && game.gameDir != null && game.gameDir.isDirectory()) {
            Bitmap cover = extractHtml5Cover(game);
            if (cover != null) {
                writeJpeg(autoCoverFile(gamesDir, game.id), cover, 86);
                return new Result(cover, true);
            }
            touchMarker(noCoverMarker(gamesDir, game.id));
        }

        Bitmap icon = game.getIcon(context);
        return icon != null ? new Result(icon, false) : null;
    }

    public static File getShortcutCoversDir(Context context) {
        File dir = new File(context.getFilesDir(), "shortcut_covers");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    public static String getShortcutCoverId(Shortcut shortcut) {
        String key = shortcut != null && shortcut.file != null ? shortcut.file.getAbsolutePath() : "";
        return String.format(Locale.ENGLISH, "sc_%08x_%d", key.hashCode(), key.length());
    }

    public static Result loadForShortcut(Context context, Shortcut shortcut) {
        if (context == null || shortcut == null || shortcut.file == null || shortcut.file.isDirectory()) return null;
        File coversDir = getShortcutCoversDir(context);
        String id = getShortcutCoverId(shortcut);
        Result cached = loadCachedCover(coversDir, id);
        if (cached != null) return cached;

        File exeFile = resolveShortcutExe(shortcut);
        File gameDir = exeFile != null ? exeFile.getParentFile() : null;

        if (!noCoverMarker(coversDir, id).exists() && gameDir != null && gameDir.isDirectory()) {
            Bitmap cover = extractGenericGameDirCover(gameDir);
            if (cover != null) {
                writeJpeg(autoCoverFile(coversDir, id), cover, 86);
                return new Result(cover, true);
            }
            touchMarker(noCoverMarker(coversDir, id));
        }

        Bitmap icon = shortcut.getIcon();
        if (icon != null) return new Result(icon, false);
        if (exeFile != null && exeFile.isFile()) {
            try {
                Bitmap exeIcon = PEParser.extractIcon(exeFile);
                if (exeIcon != null) return new Result(exeIcon, false);
            }
            catch (Exception ignored) {}
        }
        return null;
    }

    private static File resolveShortcutExe(Shortcut shortcut) {
        if (shortcut == null || shortcut.path == null || shortcut.path.isEmpty() || shortcut.container == null) return null;
        try {
            String unixPath = WineUtils.dosToUnixPath(shortcut.path, shortcut.container);
            if (unixPath != null && !unixPath.isEmpty()) {
                File f = new File(unixPath);
                if (f.exists()) return f;
            }
        }
        catch (Exception ignored) {}
        return null;
    }

    private static Bitmap extractGenericGameDirCover(File gameDir) {
        File loose = findBestLooseImage(gameDir, new String[]{
            "", "data", "data/bgimage", "data/image", "data/system", "bgimage", "image",
            "www/img/titles1", "img/titles1", "Graphics/Titles", "Graphics/Titles1", "images"
        });
        if (loose != null) {
            Bitmap bmp = decodeCoverFile(loose);
            if (bmp != null) return bmp;
        }

        String[] prefixes = {"", "www", "resources/app", "resources/app/www"};
        for (String prefix : prefixes) {
            File base = prefix.isEmpty() ? gameDir : resolveIgnoreCase(gameDir, prefix);
            if (base == null || !base.isDirectory()) continue;
            Bitmap rpgCover = extractRpgMakerMvCoverFromDir(base);
            if (rpgCover != null) return rpgCover;
        }

        byte[] xp3Image = KrkrGameScanner.extractCoverFromXp3(gameDir);
        if (xp3Image != null) {
            Bitmap bmp = decodeCoverBytes(xp3Image);
            if (bmp != null) return bmp;
        }
        return null;
    }

    private static Result loadCachedCover(File gamesDir, String id) {
        File custom = customCoverFile(gamesDir, id);
        if (custom.isFile()) {
            Bitmap bmp = BitmapFactory.decodeFile(custom.getPath());
            if (bmp != null) return new Result(bmp, true);
        }
        File auto = autoCoverFile(gamesDir, id);
        if (auto.isFile()) {
            Bitmap bmp = BitmapFactory.decodeFile(auto.getPath());
            if (bmp != null) return new Result(bmp, true);
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // KiriKiri2 cover extraction
    // -------------------------------------------------------------------------
    private static Bitmap extractKrkrCover(File gameDir) {
        File bestLoose = findBestLooseImage(gameDir, new String[]{
            "", "data", "data/bgimage", "data/image", "data/system", "bgimage", "image", "system", "cg", "evimage"
        });
        if (bestLoose != null) {
            Bitmap bmp = decodeCoverFile(bestLoose);
            if (bmp != null) return bmp;
        }

        byte[] xp3Image = KrkrGameScanner.extractCoverFromXp3(gameDir);
        if (xp3Image != null) {
            Bitmap bmp = decodeCoverBytes(xp3Image);
            if (bmp != null) return bmp;
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // RPG Maker XP / VX / VX Ace cover extraction
    // -------------------------------------------------------------------------
    private static Bitmap extractMkxpCover(File gameDir) {
        File looseRoot = findBestLooseImage(gameDir, new String[]{""});
        if (looseRoot != null) {
            Bitmap bmp = decodeCoverFile(looseRoot);
            if (bmp != null) return bmp;
        }

        String[] titleDirs = {
            "Graphics/Titles",
            "Graphics/Titles1",
            "Graphics/Titles2",
            "Graphics/System",
            "Graphics/Pictures"
        };
        for (String rel : titleDirs) {
            File dir = resolveIgnoreCase(gameDir, rel);
            if (dir == null || !dir.isDirectory()) continue;
            boolean isTitleDir = rel.toLowerCase(Locale.ENGLISH).contains("title");
            File best = pickBestImageInDir(dir, isTitleDir);
            if (best != null) {
                Bitmap bmp = decodeCoverFile(best);
                if (bmp != null) return bmp;
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // HTML5 / RPG Maker MV & MZ / TyranoScript cover extraction
    // -------------------------------------------------------------------------
    private static Bitmap extractHtml5Cover(Html5Game game) {
        File gameDir = game.gameDir;
        File looseRoot = findBestLooseImage(gameDir, new String[]{""});
        if (looseRoot != null) {
            Bitmap bmp = decodeCoverFile(looseRoot);
            if (bmp != null) return bmp;
        }

        // Check RPG Maker MV / MZ System.json -> title1Name (loose files)
        String[] prefixes = {"", "www", "resources/app", "resources/app/www"};
        for (String prefix : prefixes) {
            File base = prefix.isEmpty() ? gameDir : resolveIgnoreCase(gameDir, prefix);
            if (base == null || !base.isDirectory()) continue;
            Bitmap rpgCover = extractRpgMakerMvCoverFromDir(base);
            if (rpgCover != null) return rpgCover;
        }

        // Check TyranoScript / general HTML5 background & title folders
        File looseSub = findBestLooseImage(gameDir, new String[]{
            "data/bgimage", "resources/app/data/bgimage", "www/img/titles1", "img/titles1",
            "img/pictures", "www/img/pictures", "images", "assets/images", "bgimage", "title"
        });
        if (looseSub != null) {
            Bitmap bmp = decodeCoverFile(looseSub);
            if (bmp != null) return bmp;
        }

        // Check packed archive (.nw / .asar / appended zip)
        Html5Archive archive = game.getArchive();
        if (archive != null) {
            Bitmap archiveCover = extractHtml5CoverFromArchive(archive);
            if (archiveCover != null) return archiveCover;
        }
        return null;
    }

    private static Bitmap extractRpgMakerMvCoverFromDir(File baseDir) {
        File sysJson = resolveIgnoreCase(baseDir, "data/System.json");
        File titles1Dir = resolveIgnoreCase(baseDir, "img/titles1");
        if (titles1Dir == null || !titles1Dir.isDirectory()) return null;

        String title1Name = null;
        String encKey = null;
        if (sysJson != null && sysJson.isFile() && sysJson.length() < 4 * 1024 * 1024) {
            try {
                String text = FileUtils.readString(sysJson);
                if (text != null) {
                    JSONObject obj = new JSONObject(text);
                    title1Name = obj.optString("title1Name", "");
                    encKey = obj.optString("encryptionKey", "");
                }
            }
            catch (Exception ignored) {}
        }

        if (title1Name != null && !title1Name.isEmpty()) {
            String[] exts = {".png", ".jpg", ".jpeg", ".webp", ".rpgmvp", ".png_"};
            for (String ext : exts) {
                File f = resolveIgnoreCase(titles1Dir, title1Name + ext);
                if (f != null && f.isFile()) {
                    Bitmap bmp = decodeMaybeEncryptedRpgMvFile(f, encKey);
                    if (bmp != null) return bmp;
                }
            }
        }

        File[] files = titles1Dir.listFiles();
        if (files == null) return null;
        File best = null;
        for (File f : files) {
            if (!f.isFile() || f.length() < 4096 || f.length() > 10 * 1024 * 1024) continue;
            String lower = f.getName().toLowerCase(Locale.ENGLISH);
            if (isImageName(lower) || lower.endsWith(".rpgmvp") || lower.endsWith(".png_")) {
                if (best == null || f.length() > best.length()) best = f;
            }
        }
        return best != null ? decodeMaybeEncryptedRpgMvFile(best, encKey) : null;
    }

    private static Bitmap extractHtml5CoverFromArchive(Html5Archive archive) {
        String[] prefixes = {"", "www/"};
        for (String p : prefixes) {
            Html5Archive.Entry sysEntry = archive.getEntry(p + "data/System.json");
            String title1Name = null;
            String encKey = null;
            if (sysEntry != null && sysEntry.size > 0 && sysEntry.size < 4 * 1024 * 1024) {
                try {
                    String json = new String(archive.read(sysEntry), StandardCharsets.UTF_8);
                    JSONObject obj = new JSONObject(json);
                    title1Name = obj.optString("title1Name", "");
                    encKey = obj.optString("encryptionKey", "");
                }
                catch (Exception ignored) {}
            }
            if (title1Name != null && !title1Name.isEmpty()) {
                String[] exts = {".png", ".jpg", ".jpeg", ".webp", ".rpgmvp", ".png_"};
                for (String ext : exts) {
                    Html5Archive.Entry e = archive.getEntry(p + "img/titles1/" + title1Name + ext);
                    if (e != null && e.size > 0 && e.size < 10 * 1024 * 1024) {
                        try {
                            byte[] data = archive.read(e);
                            Bitmap bmp = decodeMaybeEncryptedRpgMvBytes(data, e.name, encKey);
                            if (bmp != null) return bmp;
                        }
                        catch (IOException ignored) {}
                    }
                }
            }

            String[] dirs = {p + "img/titles1", p + "data/bgimage", p + "images", p + "bgimage"};
            for (String dir : dirs) {
                List<String> names = archive.list(dir);
                if (names == null || names.isEmpty()) continue;
                String bestPath = null;
                int bestScore = -1;
                for (String n : names) {
                    String full = dir + "/" + n;
                    Html5Archive.Entry e = archive.getEntry(full);
                    if (e == null || e.size < 4096 || e.size > 10 * 1024 * 1024) continue;
                    String lower = n.toLowerCase(Locale.ENGLISH);
                    boolean enc = lower.endsWith(".rpgmvp") || lower.endsWith(".png_");
                    int score = enc ? 70 : KrkrGameScanner.scoreCoverImagePath(full, e.size);
                    if (dir.endsWith("titles1") && score <= 0 && (isImageName(lower) || enc)) score = 60;
                    if (score > bestScore) {
                        bestScore = score;
                        bestPath = full;
                    }
                }
                if (bestPath != null) {
                    Html5Archive.Entry e = archive.getEntry(bestPath);
                    if (e != null) {
                        try {
                            Bitmap bmp = decodeMaybeEncryptedRpgMvBytes(archive.read(e), e.name, encKey);
                            if (bmp != null) return bmp;
                        }
                        catch (IOException ignored) {}
                    }
                }
            }
        }
        return null;
    }

    private static Bitmap decodeMaybeEncryptedRpgMvFile(File f, String encKey) {
        String lower = f.getName().toLowerCase(Locale.ENGLISH);
        if (!lower.endsWith(".rpgmvp") && !lower.endsWith(".png_")) {
            return decodeCoverFile(f);
        }
        try {
            byte[] raw = FileUtils.read(f);
            return decodeMaybeEncryptedRpgMvBytes(raw, lower, encKey);
        }
        catch (Exception e) {
            return null;
        }
    }

    private static Bitmap decodeMaybeEncryptedRpgMvBytes(byte[] raw, String name, String encKey) {
        if (raw == null || raw.length < 32) return null;
        String lower = name != null ? name.toLowerCase(Locale.ENGLISH) : "";
        if (!lower.endsWith(".rpgmvp") && !lower.endsWith(".png_")) {
            return decodeCoverBytes(raw);
        }
        // RPG Maker MV/MZ header: 16 bytes magic ("RPGMV..."), followed by 16 XORed PNG header bytes.
        if (encKey == null || encKey.length() != 32) return null;
        byte[] key = new byte[16];
        try {
            for (int i = 0; i < 16; i++) {
                key[i] = (byte) Integer.parseInt(encKey.substring(i * 2, i * 2 + 2), 16);
            }
        }
        catch (NumberFormatException e) {
            return null;
        }
        int outLen = raw.length - 16;
        byte[] decrypted = new byte[outLen];
        System.arraycopy(raw, 16, decrypted, 0, outLen);
        for (int i = 0; i < 16 && i < outLen; i++) {
            decrypted[i] = (byte) (decrypted[i] ^ key[i]);
        }
        return decodeCoverBytes(decrypted);
    }

    // -------------------------------------------------------------------------
    // Loose file search helpers
    // -------------------------------------------------------------------------
    private static File findBestLooseImage(File root, String[] relativeDirs) {
        File best = null;
        int bestScore = 0;
        long bestSize = 0;
        for (String rel : relativeDirs) {
            File dir = rel.isEmpty() ? root : resolveIgnoreCase(root, rel);
            if (dir == null || !dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (!f.isFile()) continue;
                long len = f.length();
                if (len < 12 * 1024 || len > 10 * 1024 * 1024) continue;
                String relPath = rel.isEmpty() ? f.getName() : rel + "/" + f.getName();
                int score = KrkrGameScanner.scoreCoverImagePath(relPath, len);
                if (rel.isEmpty() && score >= 100) score += 20; // Prefer explicit root cover/title files
                if (score > bestScore || (score == bestScore && score > 0 && len > bestSize)) {
                    bestScore = score;
                    bestSize = len;
                    best = f;
                }
            }
        }
        return best;
    }

    private static File pickBestImageInDir(File dir, boolean acceptAnyImage) {
        File[] files = dir.listFiles();
        if (files == null) return null;
        File best = null;
        int bestScore = 0;
        long bestSize = 0;
        for (File f : files) {
            if (!f.isFile()) continue;
            long len = f.length();
            if (len < 8 * 1024 || len > 10 * 1024 * 1024) continue;
            String lower = f.getName().toLowerCase(Locale.ENGLISH);
            if (!isImageName(lower)) continue;
            int score = KrkrGameScanner.scoreCoverImagePath(f.getName(), len);
            if (acceptAnyImage && score == 0) score = 30;
            if (score > bestScore || (score == bestScore && score > 0 && len > bestSize)) {
                bestScore = score;
                bestSize = len;
                best = f;
            }
        }
        return best;
    }

    private static File resolveIgnoreCase(File base, String relPath) {
        File current = base;
        for (String seg : relPath.split("/")) {
            if (seg.isEmpty()) continue;
            File exact = new File(current, seg);
            if (exact.exists()) {
                current = exact;
                continue;
            }
            File[] children = current.listFiles();
            if (children == null) return null;
            File matched = null;
            for (File c : children) {
                if (c.getName().equalsIgnoreCase(seg)) {
                    matched = c;
                    break;
                }
            }
            if (matched == null) return null;
            current = matched;
        }
        return current;
    }

    private static boolean isImageName(String lower) {
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
               lower.endsWith(".webp") || lower.endsWith(".bmp");
    }

    // -------------------------------------------------------------------------
    // Bitmap decode / scale / cache helpers
    // -------------------------------------------------------------------------
    private static Bitmap decodeCoverFile(File file) {
        if (file == null || !file.isFile()) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        if (bounds.outWidth < MIN_COVER_DIM || bounds.outHeight < MIN_COVER_DIM) return null;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_COVER_DIM);
        Bitmap raw = BitmapFactory.decodeFile(file.getPath(), opts);
        return downscaleIfNeeded(raw, MAX_COVER_DIM);
    }

    private static Bitmap decodeCoverBytes(byte[] data) {
        if (data == null || data.length < 16) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        if (bounds.outWidth < MIN_COVER_DIM || bounds.outHeight < MIN_COVER_DIM) return null;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_COVER_DIM);
        Bitmap raw = BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        return downscaleIfNeeded(raw, MAX_COVER_DIM);
    }

    private static Bitmap decodeScaled(byte[] data, int maxDim) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, maxDim);
        Bitmap raw = BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        return downscaleIfNeeded(raw, maxDim);
    }

    private static int computeSampleSize(int w, int h, int maxDim) {
        int sample = 1;
        while ((w / (sample * 2)) >= maxDim && (h / (sample * 2)) >= maxDim) {
            sample *= 2;
        }
        return sample;
    }

    private static Bitmap downscaleIfNeeded(Bitmap src, int maxDim) {
        if (src == null) return null;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= maxDim && h <= maxDim) return src;
        float scale = Math.min((float) maxDim / w, (float) maxDim / h);
        int nw = Math.max(1, Math.round(w * scale));
        int nh = Math.max(1, Math.round(h * scale));
        Bitmap scaled = Bitmap.createScaledBitmap(src, nw, nh, true);
        if (scaled != src) src.recycle();
        return scaled;
    }

    private static boolean writeJpeg(File file, Bitmap bmp, int quality) {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            return bmp.compress(Bitmap.CompressFormat.JPEG, quality, fos);
        }
        catch (IOException e) {
            return false;
        }
    }

    private static void touchMarker(File file) {
        try {
            file.createNewFile();
        }
        catch (IOException ignored) {}
    }

    private static byte[] readAllBytes(Context context, Uri uri, int maxBytes) throws IOException {
        try (InputStream is = context.getContentResolver().openInputStream(uri)) {
            if (is == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int total = 0;
            int n;
            while ((n = is.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) return null;
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
}
