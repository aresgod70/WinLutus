package com.winlator.core;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import com.winlator.container.Shortcut;
import com.winlator.html5.Html5Game;
import com.winlator.krkr2.KrkrGame;
import com.winlator.mkxp.MkxpGame;
import com.winlator.win32.PEParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/**
 * Loads card artwork for Native Games and Wine Shortcuts in strict priority order:
 *   1. User-selected custom cover ("Change Cover" in 3-dot menu)
 *   2. Cover.* image file in the game folder (Cover.png / Cover.jpg / Cover.jpeg / Cover.webp / Cover.bmp)
 *   3. 32-bit EXE icon
 *   4. Default icon_gamepad.png (handled by caller when null is returned)
 */
public final class NativeCoverArt {
    private static final int MAX_COVER_DIM = 512;
    private static final int MAX_CUSTOM_COVER_DIM = 640;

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

    private static File legacyAutoCoverFile(File gamesDir, String id) {
        return new File(gamesDir, id + "_cover.jpg");
    }

    private static File legacyNoCoverMarker(File gamesDir, String id) {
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
        legacyAutoCoverFile(gamesDir, id).delete();
        legacyNoCoverMarker(gamesDir, id).delete();
    }

    public static Result loadForKrkr(Context context, KrkrGame game) {
        if (context == null || game == null) return null;
        File gamesDir = KrkrGame.getGamesDir(context);
        Result cover = loadCustomOrFolderCover(gamesDir, game.id, game.gameDir);
        if (cover != null) return cover;

        Bitmap icon = game.getIcon(context);
        return icon != null ? new Result(icon, false) : null;
    }

    public static Result loadForMkxp(Context context, MkxpGame game) {
        if (context == null || game == null) return null;
        File gamesDir = MkxpGame.getGamesDir(context);
        Result cover = loadCustomOrFolderCover(gamesDir, game.id, game.gameDir);
        if (cover != null) return cover;

        Bitmap icon = game.getIcon(context);
        return icon != null ? new Result(icon, false) : null;
    }

    public static Result loadForHtml5(Context context, Html5Game game) {
        if (context == null || game == null) return null;
        File gamesDir = Html5Game.getGamesDir(context);
        Result cover = loadCustomOrFolderCover(gamesDir, game.id, game.gameDir);
        if (cover != null) return cover;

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
        File exeFile = resolveShortcutExe(shortcut);
        File gameDir = exeFile != null ? exeFile.getParentFile() : null;

        Result cover = loadCustomOrFolderCover(coversDir, id, gameDir);
        if (cover != null) return cover;

        if (exeFile != null && exeFile.isFile()) {
            try {
                Bitmap exeIcon = PEParser.extractIcon(exeFile);
                return exeIcon != null ? new Result(exeIcon, false) : null;
            }
            catch (Exception ignored) {
                return null;
            }
        }
        Bitmap icon = shortcut.getIcon();
        return icon != null ? new Result(icon, false) : null;
    }

    private static Result loadCustomOrFolderCover(File cacheDir, String id, File gameDir) {
        File custom = customCoverFile(cacheDir, id);
        if (custom.isFile()) {
            Bitmap bmp = BitmapFactory.decodeFile(custom.getPath());
            if (bmp != null) return new Result(bmp, true);
        }

        File folderCover = findFolderCoverFile(gameDir);
        if (folderCover != null) {
            Bitmap bmp = decodeCoverFile(folderCover);
            if (bmp != null) return new Result(bmp, true);
        }
        return null;
    }

    /** Looks for Cover.png / Cover.jpg / Cover.jpeg / Cover.webp / Cover.bmp (case-insensitive) in gameDir. */
    private static File findFolderCoverFile(File gameDir) {
        if (gameDir == null || !gameDir.isDirectory()) return null;
        File[] files = gameDir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            if (!f.isFile()) continue;
            String lower = f.getName().toLowerCase(Locale.ENGLISH);
            if (lower.equals("cover.png") || lower.equals("cover.jpg") ||
                lower.equals("cover.jpeg") || lower.equals("cover.webp") ||
                lower.equals("cover.bmp")) {
                return f;
            }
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

    private static Bitmap decodeCoverFile(File file) {
        if (file == null || !file.isFile()) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_COVER_DIM);
        Bitmap raw = BitmapFactory.decodeFile(file.getPath(), opts);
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
