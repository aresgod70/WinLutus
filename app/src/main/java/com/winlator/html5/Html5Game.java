package com.winlator.html5;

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
 * A game run by the HTML5 runtime. The game stays in its own folder;
 * only this small entry is kept in the app's files (html5_games/<id>.json).
 */
public class Html5Game {
    public final String id;
    public String name;
    /** the game's folder: the root of the served site and of the fs shim */
    public File gameDir;
    /**
     * zip the game is packed in (package.nw, or the .exe with the zip appended),
     * relative to gameDir; null when the game's files are loose in gameDir.
     * A plain .zip of a game is "../Game.zip", or "../Game.zip!/Game/" when the
     * game is in a folder inside the zip: gameDir is then the folder "Game" next
     * to the zip, made when the game first saves.
     */
    public String archive;
    /** the page to open, relative to gameDir (e.g. "www/index.html") */
    public String entry;
    public Html5Engine engine;
    /** optional icon, relative to gameDir */
    public String icon;
    public String orientation = "landscape";
    /** on-screen controls profile id, 0 = none chosen yet */
    public int controlsProfile = 0;
    public boolean showControls = false;
    /** stretch the game to fill the screen instead of keeping its aspect ratio */
    public boolean stretch = false;
    /** taps on the screen reach the game (off: only the on-screen gamepad works) */
    public boolean touchInput = true;
    /** the screen is a touchpad that moves a mouse pointer (Html5VirtualMouse) */
    public boolean virtualMouse = false;
    /** RPG Maker MV renderer: "webgl" (default) or "canvas" */
    public String renderer = "webgl";
    /** Html5Protection ran on the first start and the game didn't need Wine, or the user started it anyway */
    public boolean protectionChecked = false;

    private Bitmap iconBitmap;
    private boolean iconLoaded;

    public Html5Game(String id) {
        this.id = id;
    }

    boolean isRpgMaker() {
        return engine == Html5Engine.RPGMAKER_MV || engine == Html5Engine.RPGMAKER_MZ;
    }

    public static Html5Game create(Html5GameScanner.Candidate candidate) {
        Html5Game game = new Html5Game(UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        game.name = candidate.name;
        game.gameDir = candidate.gameDir;
        game.archive = candidate.archive;
        game.entry = candidate.entry;
        game.engine = candidate.engine;
        game.icon = candidate.icon;
        game.showControls = game.isRpgMaker();
        return game;
    }

    public static File getGamesDir(Context context) {
        File dir = new File(context.getFilesDir(), "html5_games");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    private File getFile(Context context) {
        return new File(getGamesDir(context), id + ".json");
    }

    /** identifies the game's entry page, to notice a game that was already added */
    public static String makeKey(File gameDir, String archive, String entry) {
        String dir = gameDir.getAbsolutePath();
        return archive != null ? dir + "/" + archive + "!/" + entry : dir + "/" + entry;
    }

    public String getKey() {
        return makeKey(gameDir, archive, entry);
    }

    /** the zip the game is packed in, or null for a game with loose files */
    public Html5Archive getArchive() {
        if (archive == null) return null;
        int separator = archive.indexOf("!/");
        String path = separator >= 0 ? archive.substring(0, separator) : archive;
        String root = separator >= 0 ? archive.substring(separator + 2) : null;
        // "../" without needing gameDir itself to exist
        File base = gameDir;
        while (path.startsWith("../") && base != null) {
            base = base.getParentFile();
            path = path.substring(3);
        }
        return base != null ? Html5Archive.open(new File(base, path), root) : null;
    }

    public boolean exists() {
        if (archive == null) return new File(gameDir, entry).isFile();
        Html5Archive packed = getArchive();
        return packed != null && packed.getEntry(entry) != null;
    }

    /**
     * The game's icon: icon.png named by the game, else the icon of its .exe
     * (extracted once and kept as html5_games/<id>.png).
     */
    public Bitmap getIcon(Context context) {
        if (iconLoaded) return iconBitmap;
        iconLoaded = true;

        if (icon != null) {
            File file = new File(gameDir, icon);
            if (file.isFile()) iconBitmap = BitmapFactory.decodeFile(file.getPath());
            else {
                Html5Archive packed = getArchive();
                Html5Archive.Entry iconEntry = packed != null ? packed.getEntry(icon) : null;
                if (iconEntry != null && iconEntry.size < 8 * 1024 * 1024) {
                    try {
                        byte[] data = packed.read(iconEntry);
                        iconBitmap = BitmapFactory.decodeByteArray(data, 0, data.length);
                    }
                    catch (IOException e) {}
                }
            }
            if (iconBitmap != null) return iconBitmap;
        }

        File cached = new File(getGamesDir(context), id + "_icon_v2.png");
        if (cached.isFile()) {
            iconBitmap = BitmapFactory.decodeFile(cached.getPath());
            if (iconBitmap != null) return iconBitmap;
        }

        File preferredExe = (engine == Html5Engine.FLASH && entry != null && entry.toLowerCase(Locale.ENGLISH).endsWith(".exe"))
            ? new File(gameDir, entry) : null;
        iconBitmap = com.winlator.core.NativeCoverArt.extractExeIconFromFolder(gameDir, preferredExe);
        if (iconBitmap != null) {
            try (FileOutputStream output = new FileOutputStream(cached)) {
                iconBitmap.compress(Bitmap.CompressFormat.PNG, 100, output);
            }
            catch (IOException e) {}
            new File(getGamesDir(context), id + "_icon32.png").delete();
        }
        return iconBitmap;
    }

    /** the game's own .exe: Game.exe, else one named like the folder, else the largest */
    private File findExe() {
        File[] exes = gameDir.listFiles((dir, name) -> {
            String lower = name.toLowerCase(Locale.ENGLISH);
            return lower.endsWith(".exe") && !lower.startsWith("unins") && !lower.startsWith("notification_helper") &&
                   !lower.startsWith("nwjc") && !lower.startsWith("crash") && !lower.startsWith("payload");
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
            if (archive != null) data.put("archive", archive);
            data.put("entry", entry);
            data.put("engine", engine.name());
            if (icon != null) data.put("icon", icon);
            data.put("orientation", orientation);
            data.put("controlsProfile", controlsProfile);
            data.put("showControls", showControls);
            data.put("stretch", stretch);
            data.put("touchInput", touchInput);
            if (virtualMouse) data.put("virtualMouse", true);
            data.put("renderer", renderer);
            if (protectionChecked) data.put("protectionChecked", true);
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

    public static Html5Game load(File file) {
        try {
            JSONObject data = new JSONObject(FileUtils.readString(file));
            String id = file.getName().replace(".json", "");
            Html5Game game = new Html5Game(id);
            game.name = data.getString("name");
            game.gameDir = new File(data.getString("gameDir"));
            game.archive = data.has("archive") ? data.getString("archive") : null;
            game.entry = data.getString("entry");
            game.engine = Html5Engine.valueOf(data.optString("engine", Html5Engine.NWJS.name()));
            game.icon = data.has("icon") ? data.getString("icon") : null;
            game.orientation = data.optString("orientation", "landscape");
            game.controlsProfile = data.optInt("controlsProfile", 0);
            // RPG Maker games are played with the on-screen controls: shown by default
            game.showControls = data.optBoolean("showControls", false) || game.isRpgMaker();
            game.stretch = data.optBoolean("stretch", false);
            game.touchInput = data.optBoolean("touchInput", true);
            game.virtualMouse = data.optBoolean("virtualMouse", false);
            game.renderer = data.optString("renderer", "webgl");
            game.protectionChecked = data.optBoolean("protectionChecked", false);
            return game;
        }
        catch (Exception e) {
            return null;
        }
    }

    public static Html5Game findById(Context context, String id) {
        File file = new File(getGamesDir(context), id + ".json");
        return file.isFile() ? load(file) : null;
    }

    public static ArrayList<Html5Game> loadAll(Context context) {
        ArrayList<Html5Game> games = new ArrayList<>();
        File[] files = getGamesDir(context).listFiles((dir, name) -> name.endsWith(".json"));
        if (files != null) {
            for (File file : files) {
                Html5Game game = load(file);
                if (game != null) games.add(game);
            }
        }
        games.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        return games;
    }
}
