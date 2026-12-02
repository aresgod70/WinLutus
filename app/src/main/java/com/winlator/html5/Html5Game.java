package com.winlator.html5;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import com.winlator.core.FileUtils;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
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
    /** the page to open, relative to gameDir (e.g. "www/index.html") */
    public String entry;
    public Html5Engine engine;
    /** optional icon, relative to gameDir */
    public String icon;
    public String orientation = "landscape";

    private Bitmap iconBitmap;
    private boolean iconLoaded;

    public Html5Game(String id) {
        this.id = id;
    }

    public static Html5Game create(Html5GameScanner.Candidate candidate) {
        Html5Game game = new Html5Game(UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        game.name = candidate.name;
        game.gameDir = candidate.gameDir;
        game.entry = candidate.entry;
        game.engine = candidate.engine;
        game.icon = candidate.icon;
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

    public boolean exists() {
        return new File(gameDir, entry).isFile();
    }

    public Bitmap getIcon() {
        if (!iconLoaded) {
            iconLoaded = true;
            if (icon != null) {
                File file = new File(gameDir, icon);
                if (file.isFile()) {
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inSampleSize = 1;
                    iconBitmap = BitmapFactory.decodeFile(file.getPath(), options);
                }
            }
        }
        return iconBitmap;
    }

    public void save(Context context) {
        try {
            JSONObject data = new JSONObject();
            data.put("name", name);
            data.put("gameDir", gameDir.getPath());
            data.put("entry", entry);
            data.put("engine", engine.name());
            if (icon != null) data.put("icon", icon);
            data.put("orientation", orientation);
            FileUtils.writeString(getFile(context), data.toString(2));
        }
        catch (JSONException e) {}
    }

    public void remove(Context context) {
        getFile(context).delete();
    }

    public static Html5Game load(File file) {
        try {
            JSONObject data = new JSONObject(FileUtils.readString(file));
            String id = file.getName().replace(".json", "");
            Html5Game game = new Html5Game(id);
            game.name = data.getString("name");
            game.gameDir = new File(data.getString("gameDir"));
            game.entry = data.getString("entry");
            game.engine = Html5Engine.valueOf(data.optString("engine", Html5Engine.NWJS.name()));
            game.icon = data.has("icon") ? data.getString("icon") : null;
            game.orientation = data.optString("orientation", "landscape");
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
