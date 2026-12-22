package com.winlator.html5;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;

/**
 * Finds games the WebView can't run, so they can be offered to Wine instead.
 * Today that is a game whose scripts load code compiled for its own NW.js build
 * (nwjc output run with evalNWBin): only that NW.js can run it, and the game
 * usually needs it to read its data.
 */
public final class Html5Protection {
    private static final byte[] MARKER = "evalNWBin".getBytes(StandardCharsets.US_ASCII);
    private static final long MAX_SCRIPT_SIZE = 4 * 1024 * 1024;
    private static final int MAX_SCRIPTS = 400;

    private Html5Protection() {}

    /** true when the game's scripts run compiled NW.js code */
    public static boolean needsWine(Html5Game game) {
        if (game == null || game.entry == null) return false;
        int slash = game.entry.lastIndexOf('/');
        String webDir = slash >= 0 ? game.entry.substring(0, slash) : "";
        String[] dirs = {webDir, join(webDir, "js"), join(webDir, "js/plugins")};
        try {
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
        }
        catch (IOException | RuntimeException e) {
            return false;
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
