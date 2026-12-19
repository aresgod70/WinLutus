package com.winlator.mkxp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import com.winlator.core.FileUtils;
import com.winlator.core.NativeCoverArt;
import com.winlator.win32.PEParser;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Locale;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * A game run natively by the mkxp-z (RGSS1/2/3) runtime. The game stays
 * in-place in user storage; only this lightweight metadata JSON is stored in
 * app files (mkxp_games/<id>.json).
 */
public class MkxpGame {
    public final String id;
    public String name;
    public File gameDir;
    public MkxpEngine engine;
    public String orientation = "landscape";
    public int controlsProfile = 0;
    public boolean showControls = false;
    public boolean stretch = false;
    public boolean smoothScaling = false;
    public boolean touchInput = true;
    public boolean vsync = true;
    public boolean frameSkip = false;
    /** 0 = use detected engine.rgssVersion; 1/2/3 = explicit override */
    public int rgssVersionOverride = 0;
    public boolean compatShim = true;

    private Bitmap iconBitmap;
    private boolean iconLoaded;

    public MkxpGame(String id) {
        this.id = id;
    }

    public static MkxpGame create(MkxpGameScanner.Candidate candidate) {
        MkxpGame game = new MkxpGame(UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        game.name = candidate.name;
        game.gameDir = candidate.gameDir;
        game.engine = candidate.engine;
        return game;
    }

    public static File getGamesDir(Context context) {
        File dir = new File(context.getFilesDir(), "mkxp_games");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    private File getFile(Context context) {
        return new File(getGamesDir(context), id + ".json");
    }

    public static String makeKey(File gameDir) {
        return "mkxp:" + gameDir.getAbsolutePath();
    }

    public String getKey() {
        return makeKey(gameDir);
    }

    public int getEffectiveRgssVersion() {
        if (rgssVersionOverride >= 1 && rgssVersionOverride <= 3) return rgssVersionOverride;
        return engine != null ? engine.rgssVersion : 0;
    }

    public boolean isZipArchive() {
        return gameDir != null && gameDir.isFile() && gameDir.getName().toLowerCase(Locale.ENGLISH).endsWith(".zip");
    }

    public boolean exists() {
        if (gameDir == null) return false;
        if (isZipArchive()) return gameDir.length() > 0;
        return gameDir.isDirectory() && MkxpGameScanner.isValidGameDir(gameDir);
    }

    /**
     * Extracts and caches the icon from the game's .exe (Game.exe, folder-named .exe,
     * or largest .exe), mirroring Html5Game.getIcon().
     */
    public Bitmap getIcon(Context context) {
        if (iconLoaded) return iconBitmap;
        iconLoaded = true;

        File cached = new File(getGamesDir(context), id + "_icon_v2.png");
        if (cached.isFile()) {
            iconBitmap = BitmapFactory.decodeFile(cached.getPath());
            if (iconBitmap != null) return iconBitmap;
        }

        if (gameDir == null) return null;

        if (gameDir.isDirectory()) {
            iconBitmap = com.winlator.core.NativeCoverArt.extractExeIconFromFolder(gameDir, null);
        }
        else if (isZipArchive()) {
            iconBitmap = extractExeIconFromZip(context, gameDir);
        }
        else {
            return null;
        }
        if (iconBitmap != null) {
            try (FileOutputStream output = new FileOutputStream(cached)) {
                iconBitmap.compress(Bitmap.CompressFormat.PNG, 100, output);
            }
            catch (IOException e) {}
            new File(getGamesDir(context), id + "_icon32.png").delete();
        }
        return iconBitmap;
    }

    private Bitmap extractExeIconFromZip(Context context, File zipFile) {
        final long maxExeBytes = 64L * 1024L * 1024L;
        String zipBase = zipFile.getName().toLowerCase(Locale.ENGLISH).replaceAll("\\.zip$", "");
        try (ZipFile zf = new ZipFile(zipFile)) {
            ZipEntry preferred = null;
            ZipEntry largest = null;
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String raw = entry.getName().replace('\\', '/');
                while (raw.startsWith("./")) raw = raw.substring(2);
                while (raw.startsWith("/")) raw = raw.substring(1);
                int firstSlash = raw.indexOf('/');
                int lastSlash = raw.lastIndexOf('/');
                // Accept root .exe or 1-level subfolder <folder>/*.exe
                if (firstSlash != lastSlash) continue;
                String fileName = firstSlash >= 0 ? raw.substring(firstSlash + 1) : raw;
                String lower = fileName.toLowerCase(Locale.ENGLISH);
                if (!lower.endsWith(".exe")) continue;
                if (lower.startsWith("unins") || lower.startsWith("setup") ||
                    lower.startsWith("crash") || lower.startsWith("config")) continue;
                long size = entry.getSize();
                if (size > maxExeBytes) continue;

                String base = lower.substring(0, lower.length() - 4);
                if (base.equals("game") || base.equals(zipBase)) {
                    preferred = entry;
                    break;
                }
                if (largest == null || size > largest.getSize()) {
                    largest = entry;
                }
            }

            ZipEntry target = preferred != null ? preferred : largest;
            if (target == null) return null;

            File tmpExe = new File(context.getCacheDir(), "mkxp_zip_icon_" + id + ".exe");
            try {
                try (InputStream in = zf.getInputStream(target);
                     FileOutputStream out = new FileOutputStream(tmpExe)) {
                    byte[] buf = new byte[16384];
                    long total = 0;
                    int read;
                    while ((read = in.read(buf)) > 0) {
                        total += read;
                        if (total > maxExeBytes) return null;
                        out.write(buf, 0, read);
                    }
                }
                return PEParser.extractIcon(tmpExe);
            }
            finally {
                tmpExe.delete();
            }
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    private File findExe() {
        File[] exes = gameDir.listFiles((dir, name) -> {
            String lower = name.toLowerCase(Locale.ENGLISH);
            return lower.endsWith(".exe") && !lower.startsWith("unins") && !lower.startsWith("setup") &&
                   !lower.startsWith("crash") && !lower.startsWith("config");
        });
        if (exes == null || exes.length == 0) return null;

        String folderName = gameDir.getName().toLowerCase(Locale.ENGLISH);
        File largest = null;
        for (File exe : exes) {
            String baseName = exe.getName().toLowerCase(Locale.ENGLISH).replaceAll("\\.exe$", "");
            if (baseName.equals("game") || baseName.equals(folderName)) return exe;
            if (largest == null || exe.length() > largest.length()) largest = exe;
        }
        return largest;
    }

    public void save(Context context) {
        try {
            JSONObject data = new JSONObject();
            data.put("name", name);
            data.put("gameDir", gameDir.getPath());
            data.put("engine", engine.name());
            data.put("orientation", orientation);
            data.put("controlsProfile", controlsProfile);
            data.put("showControls", showControls);
            data.put("stretch", stretch);
            data.put("smoothScaling", smoothScaling);
            data.put("touchInput", touchInput);
            data.put("vsync", vsync);
            data.put("frameSkip", frameSkip);
            data.put("rgssVersionOverride", rgssVersionOverride);
            data.put("compatShim", compatShim);
            FileUtils.writeString(getFile(context), data.toString(2));
        }
        catch (JSONException e) {}
    }

    public void remove(Context context) {
        getFile(context).delete();
        File dir = getGamesDir(context);
        new File(dir, id + ".png").delete();
        new File(dir, id + "_icon32.png").delete();
        new File(dir, id + "_icon_v2.png").delete();
        NativeCoverArt.deleteCovers(dir, id);
    }

    public static MkxpGame load(File file) {
        try {
            JSONObject data = new JSONObject(FileUtils.readString(file));
            String id = file.getName().replace(".json", "");
            MkxpGame game = new MkxpGame(id);
            game.name = data.getString("name");
            game.gameDir = new File(data.getString("gameDir"));
            game.engine = MkxpEngine.valueOf(data.optString("engine", MkxpEngine.RPG_MAKER_VX_ACE.name()));
            game.orientation = data.optString("orientation", "landscape");
            game.controlsProfile = data.optInt("controlsProfile", 0);
            game.showControls = data.optBoolean("showControls", false);
            game.stretch = data.optBoolean("stretch", false);
            game.smoothScaling = data.optBoolean("smoothScaling", false);
            game.touchInput = data.optBoolean("touchInput", true);
            game.vsync = data.optBoolean("vsync", true);
            game.frameSkip = data.optBoolean("frameSkip", false);
            game.rgssVersionOverride = data.optInt("rgssVersionOverride", 0);
            game.compatShim = data.optBoolean("compatShim", true);
            return game;
        }
        catch (Exception e) {
            return null;
        }
    }

    public static MkxpGame findById(Context context, String id) {
        File file = new File(getGamesDir(context), id + ".json");
        return file.isFile() ? load(file) : null;
    }

    public static ArrayList<MkxpGame> loadAll(Context context) {
        ArrayList<MkxpGame> games = new ArrayList<>();
        File[] files = getGamesDir(context).listFiles((dir, name) -> name.endsWith(".json"));
        if (files != null) {
            for (File file : files) {
                MkxpGame game = load(file);
                if (game != null) games.add(game);
            }
        }
        games.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        return games;
    }
}
