package com.winlator.krkr2;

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
import java.util.ArrayList;
import java.util.Locale;
import java.util.UUID;

/**
 * A KiriKiri2 / KiriKiriZ visual novel run natively via 2468785842/krkr2 (SDL3).
 * The game stays in-place in user storage; only lightweight metadata is stored in
 * app files (krkr2_games/<id>.json).
 */
public class KrkrGame {
    public static final String ENGINE_TITLE = "KiriKiri2";

    public final String id;
    public String name;
    public File gameDir;
    /** Relative entry file (e.g. "data.xp3" or "game.exe"), or "" for a directory with startup.tjs. */
    public String entry = "";
    public boolean manualEntry = false;
    public String orientation = "landscape";
    public int controlsProfile = 0;
    public boolean showControls = false;
    public boolean touchInput = true;
    public boolean virtualMouse = false;
    public boolean showFps = false;
    public boolean forceDefaultFont = false;
    public boolean stretchScreen = false;
    /** The archives aren't encrypted, or the user starts the game natively anyway. */
    public boolean protectionChecked = false;

    private Bitmap iconBitmap;
    private boolean iconLoaded;

    public KrkrGame(String id) {
        this.id = id;
    }

    public static KrkrGame create(KrkrGameScanner.Candidate candidate) {
        KrkrGame game = new KrkrGame(UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        game.name = candidate.name;
        game.gameDir = candidate.gameDir;
        game.entry = candidate.entry != null ? candidate.entry : "";
        return game;
    }

    public static File getGamesDir(Context context) {
        File dir = new File(context.getFilesDir(), "krkr2_games");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    private File getFile(Context context) {
        return new File(getGamesDir(context), id + ".json");
    }

    public static String makeKey(File gameDir, String entry) {
        String base = "krkr2:" + gameDir.getAbsolutePath();
        return (entry != null && !entry.isEmpty()) ? base + "/" + entry : base;
    }

    public String getKey() {
        return makeKey(gameDir, entry);
    }

    /** Returns the path passed to krkr2 --game: archive/exe file or directory containing startup.tjs. */
    public File getLaunchTarget() {
        if (gameDir == null) return null;
        if (entry != null && !entry.isEmpty()) return new File(gameDir, entry);
        return gameDir;
    }

    public boolean exists() {
        File target = getLaunchTarget();
        if (target == null) return false;
        if (target.isDirectory()) return KrkrGameScanner.hasStartupTjs(target);
        return target.isFile();
    }

    public Bitmap getIcon(Context context) {
        if (iconLoaded) return iconBitmap;
        iconLoaded = true;

        File cached = new File(getGamesDir(context), id + "_icon_v2.png");
        if (cached.isFile()) {
            iconBitmap = BitmapFactory.decodeFile(cached.getPath());
            if (iconBitmap != null) return iconBitmap;
        }

        if (gameDir == null || !gameDir.isDirectory()) return null;

        for (String name : new String[]{"icon.png", "Icon.png", "game.png"}) {
            File f = new File(gameDir, name);
            if (f.isFile()) {
                iconBitmap = BitmapFactory.decodeFile(f.getPath());
                if (iconBitmap != null) return iconBitmap;
            }
        }

        File preferredExe = (entry != null && entry.toLowerCase(Locale.ENGLISH).endsWith(".exe"))
            ? new File(gameDir, entry) : null;
        iconBitmap = com.winlator.core.NativeCoverArt.extractExeIconFromFolder(gameDir, preferredExe);
        if (iconBitmap != null) {
            try (FileOutputStream output = new FileOutputStream(cached)) {
                iconBitmap.compress(Bitmap.CompressFormat.PNG, 100, output);
            }
            catch (IOException ignored) {}
            new File(getGamesDir(context), id + "_icon32.png").delete();
        }
        return iconBitmap;
    }

    private File findExe() {
        File[] exes = gameDir.listFiles((dir, name) -> {
            String lower = name.toLowerCase(Locale.ENGLISH);
            return lower.endsWith(".exe") && !lower.startsWith("unins") && !lower.startsWith("setup") &&
                   !lower.startsWith("crash") && !lower.startsWith("config") && !lower.startsWith("krkrconf");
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
            data.put("entry", entry != null ? entry : "");
            data.put("manualEntry", manualEntry);
            data.put("orientation", orientation);
            data.put("controlsProfile", controlsProfile);
            data.put("showControls", showControls);
            data.put("touchInput", touchInput);
            data.put("virtualMouse", virtualMouse);
            data.put("showFps", showFps);
            data.put("forceDefaultFont", forceDefaultFont);
            data.put("stretchScreen", stretchScreen);
            data.put("protectionChecked", protectionChecked);
            FileUtils.writeString(getFile(context), data.toString(2));
        }
        catch (JSONException ignored) {}
    }

    public void remove(Context context) {
        getFile(context).delete();
        File dir = getGamesDir(context);
        new File(dir, id + ".png").delete();
        new File(dir, id + "_icon32.png").delete();
        new File(dir, id + "_icon_v2.png").delete();
        NativeCoverArt.deleteCovers(dir, id);
    }

    public static KrkrGame load(File file) {
        try {
            JSONObject data = new JSONObject(FileUtils.readString(file));
            String id = file.getName().replace(".json", "");
            KrkrGame game = new KrkrGame(id);
            game.name = data.getString("name");
            game.gameDir = new File(data.getString("gameDir"));
            game.entry = data.optString("entry", "");
            game.manualEntry = data.optBoolean("manualEntry", false);
            game.orientation = data.optString("orientation", "landscape");
            game.controlsProfile = data.optInt("controlsProfile", 0);
            game.showControls = data.optBoolean("showControls", false);
            game.touchInput = data.optBoolean("touchInput", true);
            game.virtualMouse = data.optBoolean("virtualMouse", false);
            game.showFps = data.optBoolean("showFps", false);
            game.forceDefaultFont = data.optBoolean("forceDefaultFont", false);
            game.stretchScreen = data.optBoolean("stretchScreen", false);
            game.protectionChecked = data.optBoolean("protectionChecked", false);
            return game;
        }
        catch (Exception e) {
            return null;
        }
    }

    public static KrkrGame findById(Context context, String id) {
        File file = new File(getGamesDir(context), id + ".json");
        return file.isFile() ? load(file) : null;
    }

    public static ArrayList<KrkrGame> loadAll(Context context) {
        ArrayList<KrkrGame> games = new ArrayList<>();
        File[] files = getGamesDir(context).listFiles((dir, name) -> name.endsWith(".json"));
        if (files != null) {
            for (File file : files) {
                KrkrGame game = load(file);
                if (game != null) games.add(game);
            }
        }
        games.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        return games;
    }
}
