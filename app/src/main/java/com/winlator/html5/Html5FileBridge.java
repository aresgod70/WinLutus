package com.winlator.html5;

import android.util.Base64;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;

/**
 * File access for the shim's fs module. Paths are game paths: "/" is the
 * game's folder, so "/www/save/file1.rpgsave" is <gameDir>/www/save/file1.rpgsave.
 * Nothing outside the game's folder can be reached. For a packed game, the
 * files of its zip show through wherever the folder has no file of that name;
 * they can be read but not changed (writes go to the folder).
 */
class Html5FileBridge {
    private final Html5GameActivity activity;
    private final File rootDir;
    private final File exeDir;
    private final Html5Archive archive;
    /**
     * zip files the game deleted or renamed away (lower case game paths): the
     * zip can't change, so they are hidden, and the list is kept in the folder
     */
    private final HashSet<String> hidden = new HashSet<>();
    private final File hiddenList;

    /** unpacks a zip entry to the cache once (the game server's), or null */
    private java.util.function.Function<Html5Archive.Entry, File> unpacker;
    private static final long UNPACK_FOR_RANGES = 4L * 1024 * 1024;

    void setUnpacker(java.util.function.Function<Html5Archive.Entry, File> unpacker) {
        this.unpacker = unpacker;
    }

    Html5FileBridge(Html5GameActivity activity, Html5Game game) {
        this.activity = activity;
        this.rootDir = canonical(game.gameDir);
        File resources = rootDir.getParentFile();
        this.exeDir = rootDir.getName().equalsIgnoreCase("app") && resources != null
            && resources.getName().equalsIgnoreCase("resources") && resources.getParentFile() != null
            ? resources.getParentFile() : null;
        this.archive = game.getArchive();
        this.hiddenList = new File(rootDir, ".winlutus-deleted");
        if (archive != null && hiddenList.isFile()) {
            for (String line : com.winlator.core.FileUtils.readString(hiddenList).split("\n")) {
                if (!line.trim().isEmpty()) hidden.add(line.trim());
            }
        }
    }

    private static String hiddenKey(String path) {
        String name = Html5Archive.normalize(gamePath(path));
        return name != null ? name.toLowerCase(Locale.ENGLISH) : null;
    }

    private boolean isHidden(String path) {
        if (hidden.isEmpty()) return false;
        String key = hiddenKey(path);
        return key != null && hidden.contains(key);
    }

    private void setHidden(String path, boolean hide) {
        String key = hiddenKey(path);
        if (key == null || key.isEmpty() || (hide ? !hidden.add(key) : !hidden.remove(key))) return;
        File parent = hiddenList.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        try (FileOutputStream output = new FileOutputStream(hiddenList)) {
            output.write((String.join("\n", hidden) + "\n").getBytes(StandardCharsets.UTF_8));
        }
        catch (IOException e) {}
    }

    static File canonical(File file) {
        try {
            return file.getCanonicalFile();
        }
        catch (IOException e) {
            return file.getAbsoluteFile();
        }
    }

    /** maps a game path to a file inside rootDir, or null if it points elsewhere */
    static File resolve(File rootDir, String path) {
        if (path == null) return null;
        path = path.replace('\\', '/');
        int scheme = path.indexOf("://");
        if (scheme >= 0) {
            int slash = path.indexOf('/', scheme + 3);
            path = slash >= 0 ? path.substring(slash) : "/";
        }
        if (path.matches("^/?[A-Za-z]:/.*")) return null;

        File file = canonical(new File(rootDir, path));
        String root = rootDir.getPath();
        String filePath = file.getPath();
        if (!filePath.equals(root) && !filePath.startsWith(root + "/")) return null;
        return file.exists() ? file : matchCase(rootDir, file);
    }

    /**
     * Windows paths are case-insensitive and games rely on it (code asks for
     * audio/voice, the folder is Audio/voice). Finds each missing part of the
     * path by a case-insensitive match; parts that don't exist stay as given.
     */
    private static File matchCase(File rootDir, File file) {
        String root = rootDir.getPath();
        String rest = file.getPath().substring(root.length());
        File current = rootDir;
        boolean changed = false;
        for (String part : rest.split("/")) {
            if (part.isEmpty()) continue;
            File next = new File(current, part);
            if (!next.exists()) {
                String[] names = current.list();
                if (names != null) {
                    String match = null;
                    for (String name : names) {
                        if (name.equalsIgnoreCase(part)) {
                            match = name;
                            break;
                        }
                    }
                    // Japanese names a bad unzip turned into DOS code page characters,
                    // or names with the file mode left on the end
                    if (match == null) match = Html5MojibakeNames.find(part, java.util.Arrays.asList(names));
                    if (match != null) {
                        next = new File(current, match);
                        changed = true;
                    }
                }
            }
            current = next;
        }
        return changed ? current : file;
    }

    private File resolve(String path) {
        File file = resolve(rootDir, path);
        // an Electron game with its app unpacked runs from resources/app, but
        // process.execPath's folder (files beside the exe, like data/) is two
        // levels up; our shim puts the exe at "/", so look there for what's missing
        if ((file == null || !file.exists()) && exeDir != null) {
            File outer = resolve(exeDir, path);
            if (outer != null && outer.exists()) return outer;
        }
        return file;
    }

    /** the zip entry for a game path, when the game is packed and the folder has no such file */
    private Html5Archive.Entry archiveEntry(String path, File file) {
        if (archive == null || (file != null && file.exists()) || isHidden(path)) return null;
        return archive.getEntry(gamePath(path));
    }

    private boolean isArchiveDirectory(String path, File file) {
        return archive != null && (file == null || !file.exists()) && !isHidden(path) && archive.isDirectory(gamePath(path));
    }

    /** a path inside the game, without a scheme or drive */
    private static String gamePath(String path) {
        if (path == null) return null;
        path = path.replace('\\', '/');
        int scheme = path.indexOf("://");
        if (scheme >= 0) {
            int slash = path.indexOf('/', scheme + 3);
            path = slash >= 0 ? path.substring(slash) : "/";
        }
        return path;
    }

    @JavascriptInterface
    public String stat(String path) {
        File file = resolve(path);
        if (file == null || !file.exists()) return archiveStat(path, file);
        try {
            JSONObject result = new JSONObject();
            result.put("dir", file.isDirectory());
            result.put("size", file.isFile() ? file.length() : 0);
            result.put("mtime", file.lastModified());
            return result.toString();
        }
        catch (Exception e) {
            return null;
        }
    }

    private String archiveStat(String path, File file) {
        // paths outside the game folder never reach the zip either
        if (file == null) return null;
        Html5Archive.Entry entry = archiveEntry(path, file);
        boolean dir = entry == null && isArchiveDirectory(path, file);
        if (entry == null && !dir) return null;
        try {
            JSONObject result = new JSONObject();
            result.put("dir", dir);
            result.put("size", entry != null ? entry.size : 0);
            result.put("mtime", entry != null ? entry.time : archive.file.lastModified());
            return result.toString();
        }
        catch (Exception e) {
            return null;
        }
    }

    @JavascriptInterface
    public String readText(String path) {
        byte[] data = readBytes(path);
        return data != null ? new String(data, StandardCharsets.UTF_8) : null;
    }

    @JavascriptInterface
    public String readBase64(String path) {
        byte[] data = readBytes(path);
        return data != null ? Base64.encodeToString(data, Base64.NO_WRAP) : null;
    }

    @JavascriptInterface
    public String readBase64Range(String path, long offset, int length) {
        if (offset < 0 || length < 0) return null;
        if (length == 0) return "";
        File file = resolve(path);
        if (file != null && file.isFile()) {
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                long fileLen = raf.length();
                if (offset >= fileLen) return "";
                int toRead = (int) Math.min(length, fileLen - offset);
                byte[] buf = new byte[toRead];
                raf.seek(offset);
                int total = 0;
                while (total < toRead) {
                    int n = raf.read(buf, total, toRead - total);
                    if (n < 0) break;
                    total += n;
                }
                return Base64.encodeToString(buf, 0, total, Base64.NO_WRAP);
            }
            catch (IOException e) {
                return null;
            }
        }
        Html5Archive.Entry entry = file != null ? archiveEntry(path, file) : null;
        if (entry == null) return null;
        if (offset >= entry.size) return "";
        int toRead = (int) Math.min(length, entry.size - offset);
        // a compressed entry can only be read from its start: a game that
        // reads parts of a large pack file would inflate it again for every
        // part, so unpack it to the cache once and read that
        if (entry.isCompressed() && entry.size > UNPACK_FOR_RANGES && unpacker != null) {
            File unpacked = unpacker.apply(entry);
            if (unpacked != null) {
                try (RandomAccessFile raf = new RandomAccessFile(unpacked, "r")) {
                    byte[] buf = new byte[toRead];
                    raf.seek(offset);
                    int total = 0;
                    while (total < toRead) {
                        int n = raf.read(buf, total, toRead - total);
                        if (n < 0) break;
                        total += n;
                    }
                    return Base64.encodeToString(buf, 0, total, Base64.NO_WRAP);
                }
                catch (IOException e) {
                    // fall back to reading the zip
                }
            }
        }
        try (InputStream in = archive.openStream(entry)) {
            long remaining = offset;
            while (remaining > 0) {
                long skipped = in.skip(remaining);
                if (skipped <= 0) {
                    if (in.read() < 0) return "";
                    remaining--;
                }
                else remaining -= skipped;
            }
            byte[] buf = new byte[toRead];
            int total = 0;
            while (total < toRead) {
                int n = in.read(buf, total, toRead - total);
                if (n < 0) break;
                total += n;
            }
            return Base64.encodeToString(buf, 0, total, Base64.NO_WRAP);
        }
        catch (IOException e) {
            return null;
        }
    }

    private byte[] readBytes(String path) {
        File file = resolve(path);
        if (file == null || !file.isFile()) {
            Html5Archive.Entry entry = file != null ? archiveEntry(path, file) : null;
            if (entry == null) return null;
            try {
                return archive.read(entry);
            }
            catch (IOException e) {
                return null;
            }
        }
        try {
            return Html5GameServer.readAll(new FileInputStream(file));
        }
        catch (IOException e) {
            return null;
        }
    }

    @JavascriptInterface
    public boolean writeText(String path, String data, boolean append) {
        return writeBytes(path, data != null ? data.getBytes(StandardCharsets.UTF_8) : new byte[0], append);
    }

    @JavascriptInterface
    public boolean writeBase64(String path, String data, boolean append) {
        try {
            return writeBytes(path, Base64.decode(data != null ? data : "", Base64.DEFAULT), append);
        }
        catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean writeBytes(String path, byte[] data, boolean append) {
        File file = resolve(path);
        if (file == null || file.isDirectory()) return false;
        File parent = file.getParentFile();
        // a packed game's folders (www/save/) may exist only in its zip, and
        // the game's own folder only once something is written
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) return false;
        try (FileOutputStream output = new FileOutputStream(file, append)) {
            output.write(data);
            return true;
        }
        catch (IOException e) {
            return false;
        }
    }

    @JavascriptInterface
    public boolean mkdir(String path, boolean recursive) {
        File file = resolve(path);
        if (file == null) return false;
        if (file.isDirectory()) return recursive;
        if (recursive) return file.mkdirs();
        // a packed game's parent folders exist in its zip, not yet on disk
        File parent = file.getParentFile();
        if (archive != null && parent != null && !parent.isDirectory()) parent.mkdirs();
        return file.mkdir();
    }

    @JavascriptInterface
    public String readdir(String path) {
        File file = resolve(path);
        if (file == null) return null;
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        String[] files = file.list();
        if (files != null) java.util.Collections.addAll(names, files);
        java.util.List<String> packed = archive != null && !isHidden(path) ? archive.list(gamePath(path)) : null;
        if (packed != null) {
            String dir = gamePath(path);
            for (String name : packed) {
                if (!isHidden(dir + "/" + name)) names.add(name);
            }
        }
        if (files == null && packed == null) return null;
        JSONArray result = new JSONArray();
        for (String name : names) result.put(name);
        return result.toString();
    }

    @JavascriptInterface
    public boolean unlink(String path) {
        File file = resolve(path);
        if (file == null) return false;
        boolean deleted = file.isFile() && file.delete();
        if (archive != null && !isHidden(path) && archive.getEntry(gamePath(path)) != null) {
            setHidden(path, true);
            deleted = true;
        }
        return deleted;
    }

    @JavascriptInterface
    public boolean rmdir(String path) {
        File file = resolve(path);
        return file != null && file.isDirectory() && !file.equals(rootDir) && file.delete();
    }

    @JavascriptInterface
    public boolean rename(String from, String to) {
        File source = resolve(from);
        File target = resolve(to);
        if (source == null || target == null) return false;
        if (!source.exists()) {
            // a file of the zip: copy it out, then hide it (MZ renames its save
            // to a backup before writing the new one)
            Html5Archive.Entry entry = archiveEntry(from, source);
            if (entry == null) return false;
            byte[] data;
            try {
                data = archive.read(entry);
            }
            catch (IOException e) {
                return false;
            }
            if (!writeBytes(to, data, false)) return false;
            setHidden(from, true);
            return true;
        }
        if (target.isFile()) target.delete();
        if (!source.renameTo(target)) return false;
        if (archive != null && !isHidden(from) && archive.getEntry(gamePath(from)) != null) setHidden(from, true);
        return true;
    }

    @JavascriptInterface
    public void exit() {
        activity.exitGame();
    }
}
