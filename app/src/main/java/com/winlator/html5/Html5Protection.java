package com.winlator.html5;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;

/**
 * Finds games the WebView can't run, so they can be offered to Wine instead.
 */
public final class Html5Protection {
    public enum Reason {
        /** scripts load code compiled for the game's own NW.js build (nwjc output run with
         *  evalNWBin); only that NW.js can run it, and the game usually needs it to read its data */
        COMPILED_CODE,
        /** the engine scripts on disk are stand-ins that throw; a modified NW.js puts
         *  the real ones in place while loading them */
        HIDDEN_ENGINE
    }

    private static final String[] ENGINE_SCRIPTS = {"rmmz_core.js", "rmmz_managers.js", "rpg_core.js", "rpg_managers.js"};
    private static final int MAX_STAND_IN_SIZE = 1024;

    private static final byte[] MARKER = "evalNWBin".getBytes(StandardCharsets.US_ASCII);
    private static final long MAX_SCRIPT_SIZE = 4 * 1024 * 1024;
    private static final int MAX_SCRIPTS = 400;

    private Html5Protection() {}

    public static boolean needsWine(Html5Game game) {
        return check(game) != null;
    }

    /** why the game needs Wine, or null when the WebView can run it */
    public static Reason check(Html5Game game) {
        if (game == null || game.entry == null) return null;
        int slash = game.entry.lastIndexOf('/');
        String webDir = slash >= 0 ? game.entry.substring(0, slash) : "";
        try {
            if (hasStandInEngine(game, join(webDir, "js"))) return Reason.HIDDEN_ENGINE;
            if (hasCompiledCode(game, webDir)) return Reason.COMPILED_CODE;
        }
        catch (IOException | RuntimeException e) {
            return null;
        }
        return null;
    }

    private static boolean hasStandInEngine(Html5Game game, String jsDir) throws IOException {
        Html5Archive archive = game.archive != null ? game.getArchive() : null;
        if (game.archive != null && archive == null) return false;
        for (String name : ENGINE_SCRIPTS) {
            String path = join(jsDir, name);
            byte[] data = null;
            if (archive != null) {
                Html5Archive.Entry entry = archive.getEntry(path);
                if (entry != null && entry.size < MAX_STAND_IN_SIZE) data = archive.read(entry);
            }
            else {
                File file = new File(game.gameDir, path);
                if (file.isFile() && file.length() < MAX_STAND_IN_SIZE) data = Files.readAllBytes(file.toPath());
            }
            if (data != null && new String(data, StandardCharsets.UTF_8).trim().startsWith("throw ")) return true;
        }
        return false;
    }

    private static boolean hasCompiledCode(Html5Game game, String webDir) throws IOException {
        String[] dirs = {webDir, join(webDir, "js"), join(webDir, "js/plugins")};
        if (game.archive != null) {
            Html5Archive archive = game.getArchive();
            if (archive == null) return false;
            if (archiveHasMarker(archive, game.entry)) return true;
            int count = 0;
            for (String dir : dirs) {
                List<String> names = archive.list(dir);
                if (names == null) continue;
                for (String name : names) {
                    if (!isScript(name) || ++count > MAX_SCRIPTS) continue;
                    if (archiveHasMarker(archive, join(dir, name))) return true;
                }
            }
        }
        else {
            if (fileHasMarker(new File(game.gameDir, game.entry))) return true;
            int count = 0;
            for (String dir : dirs) {
                File[] files = new File(game.gameDir, dir).listFiles();
                if (files == null) continue;
                for (File file : files) {
                    if (!file.isFile() || !isScript(file.getName()) || ++count > MAX_SCRIPTS) continue;
                    if (fileHasMarker(file)) return true;
                }
            }
        }
        return false;
    }

    private static String join(String dir, String name) {
        return dir.isEmpty() ? name : dir + "/" + name;
    }

    private static boolean isScript(String name) {
        return name.toLowerCase(Locale.ENGLISH).endsWith(".js");
    }

    private static boolean fileHasMarker(File file) throws IOException {
        if (!file.isFile() || file.length() > MAX_SCRIPT_SIZE) return false;
        return contains(Files.readAllBytes(file.toPath()));
    }

    private static boolean archiveHasMarker(Html5Archive archive, String path) throws IOException {
        Html5Archive.Entry entry = archive.getEntry(path);
        if (entry == null || entry.size > MAX_SCRIPT_SIZE) return false;
        return contains(archive.read(entry));
    }

    private static boolean contains(byte[] data) {
        if (data == null) return false;
        outer:
        for (int i = 0, last = data.length - MARKER.length; i <= last; i++) {
            for (int j = 0; j < MARKER.length; j++) {
                if (data[i + j] != MARKER[j]) continue outer;
            }
            return true;
        }
        return false;
    }
}
