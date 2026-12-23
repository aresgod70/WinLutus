package com.winlator.html5;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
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
        HIDDEN_ENGINE,
        /** scripts load a native Node addon (a Windows DLL named .node), which usually
         *  decrypts the game data */
        NATIVE_ADDON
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
            // a script that only tries evalNWBin (a fix plugin for players
            // without NW.js) is fine when no compiled file comes with the game
            if (scriptsContain(game, webDir, MARKER) && hasCompiledFile(game, webDir)) return Reason.COMPILED_CODE;
            if (hasNativeAddon(game, webDir)) return Reason.NATIVE_ADDON;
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

    /** nwjc output (a V8 code cache) next to the page or its scripts */
    private static boolean hasCompiledFile(Html5Game game, String webDir) throws IOException {
        String[] dirs = webDir.isEmpty() ? new String[]{"", "js", "js/plugins", "js/libs"}
                                         : new String[]{webDir, join(webDir, "js"), join(webDir, "js/plugins"), join(webDir, "js/libs")};
        Html5Archive archive = game.archive != null ? game.getArchive() : null;
        if (game.archive != null && archive == null) return true;
        for (String dir : dirs) {
            if (archive != null) {
                List<String> list = archive.list(dir);
                if (list == null) continue;
                for (String name : list) {
                    Html5Archive.Entry entry = archive.getEntry(join(dir, name));
                    if (entry == null || entry.size < 16) continue;
                    byte[] head = new byte[4];
                    try (java.io.InputStream in = archive.openStream(entry)) {
                        if (in.read(head) == 4 && isCodeCache(head)) return true;
                    }
                }
            }
            else {
                File[] files = new File(game.gameDir, dir).listFiles();
                if (files == null) continue;
                for (File file : files) {
                    if (!file.isFile() || file.length() < 16) continue;
                    byte[] head = new byte[4];
                    try (java.io.InputStream in = new java.io.FileInputStream(file)) {
                        if (in.read(head) == 4 && isCodeCache(head)) return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isCodeCache(byte[] head) {
        // little-endian 0xC0DE0000 ^ a table size that changes with the V8 version
        return (head[2] & 0xff) == 0xde && (head[3] & 0xff) == 0xc0;
    }

    /** a Windows DLL with a .node name next to the scripts, and a script naming it */
    private static boolean hasNativeAddon(Html5Game game, String webDir) throws IOException {
        String[] dirs = webDir.isEmpty() ? new String[]{"", "js", "js/plugins"}
                                         : new String[]{"", webDir, join(webDir, "js"), join(webDir, "js/plugins")};
        Html5Archive archive = game.archive != null ? game.getArchive() : null;
        if (game.archive != null && archive == null) return false;
        List<byte[]> names = new ArrayList<>();
        for (String dir : dirs) {
            if (archive != null) {
                List<String> list = archive.list(dir);
                if (list == null) continue;
                for (String name : list) {
                    if (!isAddon(name)) continue;
                    Html5Archive.Entry entry = archive.getEntry(join(dir, name));
                    if (entry != null && entry.size > 2 && entry.size < MAX_SCRIPT_SIZE * 16
                        && isPe(archive.read(entry))) names.add(name.getBytes(StandardCharsets.UTF_8));
                }
            }
            else {
                File[] files = new File(game.gameDir, dir).listFiles();
                if (files == null) continue;
                for (File file : files) {
                    if (file.isFile() && isAddon(file.getName()) && isPe(readStart(file)))
                        names.add(file.getName().getBytes(StandardCharsets.UTF_8));
                }
            }
        }
        for (byte[] name : names) {
            if (scriptsContain(game, webDir, name)) return true;
            // the name hidden as character codes: String.fromCharCode(106,115,47,...)
            if (scriptsContain(game, webDir, charCodes(name, ",")) ||
                scriptsContain(game, webDir, charCodes(name, ", "))) return true;
        }
        return false;
    }

    private static byte[] charCodes(byte[] name, String separator) {
        StringBuilder codes = new StringBuilder();
        for (byte b : name) {
            codes.append(codes.length() == 0 ? "" : separator).append(b & 0xff);
        }
        return codes.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static boolean isAddon(String name) {
        return name.toLowerCase(Locale.ENGLISH).endsWith(".node");
    }

    private static boolean isPe(byte[] data) {
        return data != null && data.length >= 2 && data[0] == 'M' && data[1] == 'Z';
    }

    private static byte[] readStart(File file) throws IOException {
        byte[] data = new byte[2];
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            return in.read(data) == 2 ? data : null;
        }
    }

    private static boolean scriptsContain(Html5Game game, String webDir, byte[] marker) throws IOException {
        String[] dirs = {webDir, join(webDir, "js"), join(webDir, "js/plugins")};
        if (game.archive != null) {
            Html5Archive archive = game.getArchive();
            if (archive == null) return false;
            if (archiveHasMarker(archive, game.entry, marker)) return true;
            int count = 0;
            for (String dir : dirs) {
                List<String> names = archive.list(dir);
                if (names == null) continue;
                for (String name : names) {
                    if (!isScript(name) || ++count > MAX_SCRIPTS) continue;
                    if (archiveHasMarker(archive, join(dir, name), marker)) return true;
                }
            }
        }
        else {
            if (fileHasMarker(new File(game.gameDir, game.entry), marker)) return true;
            int count = 0;
            for (String dir : dirs) {
                File[] files = new File(game.gameDir, dir).listFiles();
                if (files == null) continue;
                for (File file : files) {
                    if (!file.isFile() || !isScript(file.getName()) || ++count > MAX_SCRIPTS) continue;
                    if (fileHasMarker(file, marker)) return true;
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

    private static boolean fileHasMarker(File file, byte[] marker) throws IOException {
        if (!file.isFile() || file.length() > MAX_SCRIPT_SIZE) return false;
        return contains(Files.readAllBytes(file.toPath()), marker);
    }

    private static boolean archiveHasMarker(Html5Archive archive, String path, byte[] marker) throws IOException {
        Html5Archive.Entry entry = archive.getEntry(path);
        if (entry == null || entry.size > MAX_SCRIPT_SIZE) return false;
        return contains(archive.read(entry), marker);
    }

    private static boolean contains(byte[] data, byte[] marker) {
        if (data == null) return false;
        outer:
        for (int i = 0, last = data.length - marker.length; i <= last; i++) {
            for (int j = 0; j < marker.length; j++) {
                if (data[i + j] != marker[j]) continue outer;
            }
            return true;
        }
        return false;
    }
}
