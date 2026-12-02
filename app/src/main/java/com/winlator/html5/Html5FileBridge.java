package com.winlator.html5;

import android.util.Base64;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * File access for the shim's fs module. Paths are game paths: "/" is the
 * game's folder, so "/www/save/file1.rpgsave" is <gameDir>/www/save/file1.rpgsave.
 * Nothing outside the game's folder can be reached.
 */
class Html5FileBridge {
    private final Html5GameActivity activity;
    private final File rootDir;

    Html5FileBridge(Html5GameActivity activity, Html5Game game) {
        this.activity = activity;
        this.rootDir = canonical(game.gameDir);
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
        if (filePath.equals(root) || filePath.startsWith(root + "/")) return file;
        return null;
    }

    private File resolve(String path) {
        return resolve(rootDir, path);
    }

    @JavascriptInterface
    public String stat(String path) {
        File file = resolve(path);
        if (file == null || !file.exists()) return null;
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

    private byte[] readBytes(String path) {
        File file = resolve(path);
        if (file == null || !file.isFile()) return null;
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
        if (parent == null || !parent.isDirectory()) return false;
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
        return recursive ? file.mkdirs() : file.mkdir();
    }

    @JavascriptInterface
    public String readdir(String path) {
        File file = resolve(path);
        String[] names = file != null ? file.list() : null;
        if (names == null) return null;
        JSONArray result = new JSONArray();
        for (String name : names) result.put(name);
        return result.toString();
    }

    @JavascriptInterface
    public boolean unlink(String path) {
        File file = resolve(path);
        return file != null && file.isFile() && file.delete();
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
        if (source == null || target == null || !source.exists()) return false;
        if (target.isFile()) target.delete();
        return source.renameTo(target);
    }

    @JavascriptInterface
    public void exit() {
        activity.exitGame();
    }
}
