package com.winlator.runtime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import com.winlator.core.FileUtils;
import com.winlator.core.NativeCoverArt;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Saved Ren'Py or Godot game entry launched via an external companion runtime APK.
 */
public class ExternalRuntimeGame {
    public final String id;
    public String name;
    public File gameDir;
    public String entry = "";
    public ExternalEngineType engineType = ExternalEngineType.RENPY_85;
    public ExternalEngineType runtimeOverride = null;
    public String detectedVersion = "";
    public String orientation = "landscape";

    // Ren'Py runtime settings
    public boolean hwVideo = true;
    public boolean autosave = true;
    public boolean phoneSmallVariant = false;
    public boolean vsync = true;
    public boolean lessMemory = false;
    public boolean lessUpdates = false;
    public boolean dontUseGl2 = false;
    public boolean recompile = false;
    public boolean cheats = false;

    // Godot runtime settings
    public boolean compatibilityRenderer = true;
    public boolean hideGamepad = false;
    public boolean diagonalMovement = false;
    public boolean hapticFeedback = false;

    private Bitmap iconBitmap;
    private boolean iconLoaded;

    public ExternalRuntimeGame(String id) {
        this.id = id;
    }

    public static ExternalRuntimeGame create(
        File gameDir,
        String entry,
        ExternalEngineType engineType,
        String name,
        String detectedVersion
    ) {
        ExternalRuntimeGame game = new ExternalRuntimeGame(
            UUID.randomUUID().toString().replace("-", "").substring(0, 12)
        );
        game.name = name != null && !name.isEmpty() ? name : (gameDir != null ? gameDir.getName() : engineType.title);
        game.gameDir = gameDir;
        game.entry = entry != null ? entry : "";
        game.engineType = engineType != null ? engineType : ExternalEngineType.RENPY_85;
        game.detectedVersion = detectedVersion != null ? detectedVersion : "";
        return game;
    }

    public static File getGamesDir(Context context) {
        File dir = new File(context.getFilesDir(), "external_games");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    private File getFile(Context context) {
        return new File(getGamesDir(context), id + ".json");
    }

    public ExternalEngineType getEffectiveEngine() {
        return runtimeOverride != null ? runtimeOverride : engineType;
    }

    public String getDisplayEngineTitle() {
        ExternalEngineType effective = getEffectiveEngine();
        if (detectedVersion != null && !detectedVersion.isEmpty()) {
            return effective.title + " (" + detectedVersion + ")";
        }
        return effective.title;
    }

    public String getKey() {
        return makeKey(gameDir, entry);
    }

    public static String makeKey(File dir, String entry) {
        String path;
        try {
            path = dir != null ? dir.getCanonicalPath() : "";
        }
        catch (Exception e) {
            path = dir != null ? dir.getAbsolutePath() : "";
        }
        return path + "|" + (entry != null ? entry : "");
    }

    public boolean exists() {
        if (gameDir == null || !gameDir.isDirectory()) return false;
        if (entry != null && !entry.isEmpty()) {
            return new File(gameDir, entry).isFile();
        }
        return true;
    }

    public void save(Context context) {
        try {
            JSONObject data = new JSONObject();
            data.put("name", name);
            data.put("gameDir", gameDir != null ? gameDir.getAbsolutePath() : "");
            data.put("entry", entry != null ? entry : "");
            data.put("engineType", engineType.id);
            if (runtimeOverride != null) data.put("runtimeOverride", runtimeOverride.id);
            data.put("detectedVersion", detectedVersion != null ? detectedVersion : "");
            data.put("orientation", orientation);

            data.put("hwVideo", hwVideo);
            data.put("autosave", autosave);
            data.put("phoneSmallVariant", phoneSmallVariant);
            data.put("vsync", vsync);
            data.put("lessMemory", lessMemory);
            data.put("lessUpdates", lessUpdates);
            data.put("dontUseGl2", dontUseGl2);
            data.put("recompile", recompile);
            data.put("cheats", cheats);

            data.put("compatibilityRenderer", compatibilityRenderer);
            data.put("hideGamepad", hideGamepad);
            data.put("diagonalMovement", diagonalMovement);
            data.put("hapticFeedback", hapticFeedback);

            FileUtils.writeString(getFile(context), data.toString());
        }
        catch (JSONException ignored) {}
    }

    public void remove(Context context) {
        getFile(context).delete();
        new File(getGamesDir(context), id + "_icon_v2.png").delete();
        NativeCoverArt.deleteCovers(getGamesDir(context), id);
    }

    public Bitmap getIcon(Context context) {
        if (iconLoaded) return iconBitmap;
        iconLoaded = true;
        if (gameDir == null || context == null) return null;

        File cacheFile = new File(getGamesDir(context), id + "_icon_v2.png");
        if (cacheFile.isFile()) {
            iconBitmap = BitmapFactory.decodeFile(cacheFile.getAbsolutePath());
            if (iconBitmap != null) return iconBitmap;
        }

        File preferredExe = (entry != null && entry.toLowerCase().endsWith(".exe"))
            ? new File(gameDir, entry)
            : null;
        iconBitmap = NativeCoverArt.extractExeIconFromFolder(gameDir, preferredExe);
        if (iconBitmap != null) {
            try (FileOutputStream fos = new FileOutputStream(cacheFile)) {
                iconBitmap.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            catch (Exception ignored) {}
        }
        return iconBitmap;
    }

    public static List<ExternalRuntimeGame> loadAll(Context context) {
        ArrayList<ExternalRuntimeGame> games = new ArrayList<>();
        File[] files = getGamesDir(context).listFiles();
        if (files == null) return games;
        for (File file : files) {
            if (!file.getName().endsWith(".json")) continue;
            ExternalRuntimeGame game = load(file);
            if (game != null) games.add(game);
        }
        games.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        return games;
    }

    public static ExternalRuntimeGame findById(Context context, String id) {
        if (id == null || id.isEmpty()) return null;
        File file = new File(getGamesDir(context), id + ".json");
        return file.isFile() ? load(file) : null;
    }

    private static ExternalRuntimeGame load(File file) {
        String content = FileUtils.readString(file);
        if (content == null) return null;
        try {
            JSONObject data = new JSONObject(content);
            String id = file.getName().substring(0, file.getName().length() - 5);
            ExternalRuntimeGame game = new ExternalRuntimeGame(id);
            game.name = data.optString("name", id);
            String dirPath = data.optString("gameDir", "");
            if (dirPath.isEmpty()) return null;
            game.gameDir = new File(dirPath);
            game.entry = data.optString("entry", "");
            ExternalEngineType parsed = ExternalEngineType.fromId(data.optString("engineType", "renpy85"));
            game.engineType = parsed != null ? parsed : ExternalEngineType.RENPY_85;
            if (data.has("runtimeOverride")) {
                game.runtimeOverride = ExternalEngineType.fromId(data.optString("runtimeOverride", ""));
            }
            game.detectedVersion = data.optString("detectedVersion", "");
            game.orientation = data.optString("orientation", "landscape");

            game.hwVideo = data.optBoolean("hwVideo", true);
            game.autosave = data.optBoolean("autosave", true);
            game.phoneSmallVariant = data.optBoolean("phoneSmallVariant", false);
            game.vsync = data.optBoolean("vsync", true);
            game.lessMemory = data.optBoolean("lessMemory", false);
            game.lessUpdates = data.optBoolean("lessUpdates", false);
            game.dontUseGl2 = data.optBoolean("dontUseGl2", false);
            game.recompile = data.optBoolean("recompile", false);
            game.cheats = data.optBoolean("cheats", false);

            game.compatibilityRenderer = data.optBoolean("compatibilityRenderer", true);
            game.hideGamepad = data.optBoolean("hideGamepad", false);
            game.diagonalMovement = data.optBoolean("diagonalMovement", false);
            game.hapticFeedback = data.optBoolean("hapticFeedback", false);
            return game;
        }
        catch (Exception e) {
            return null;
        }
    }
}
