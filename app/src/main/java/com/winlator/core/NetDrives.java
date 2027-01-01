package com.winlator.core;

import android.content.Context;
import android.os.Environment;
import android.util.Base64;

import com.winlator.winhandler.NetDriveServer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Network drives (SMB shares) for the Files tab, through the bundled rclone remote control server
 * ({@link NetDriveServer}). The server list is the one WFM uses:
 * /storage/emulated/0/WinLutus/WFM/net_drives.ini (UTF-16, one section per server, the password
 * rclone-obscured).
 */
public final class NetDrives {
    public static final class Server {
        public String name = "";
        public String host = "";
        public String user = "";
        /** rclone-obscured, as stored in the INI file */
        public String pass = "";
        public String domain = "";
    }

    public static final class Item {
        public final String name;
        public final boolean isDir;
        public final long size;
        public final long modified;

        Item(String name, boolean isDir, long size, long modified) {
            this.name = name;
            this.isDir = isDir;
            this.size = size;
            this.modified = modified;
        }
    }

    public interface ProgressListener {
        /** files: files transferred so far; totalFiles grows while rclone finds more. */
        void onProgress(long bytes, long totalBytes, long files, long totalFiles);
    }

    /** A running transfer; cancel() stops the current rclone job. */
    public static final class Job {
        private volatile boolean canceled;
        private volatile long jobId;

        public void cancel() {
            canceled = true;
        }

        public boolean isCanceled() {
            return canceled;
        }
    }

    public static class NetException extends Exception {
        public NetException(String message) {
            super(message);
        }
    }

    private final NetDriveServer server;
    private String baseUrl;
    private String auth;

    public NetDrives(Context context) {
        server = new NetDriveServer(context.getApplicationContext());
    }

    // ---- server list ----

    public static File getServersFile() {
        return new File(Environment.getExternalStorageDirectory(), "WinLutus/WFM/net_drives.ini");
    }

    public static ArrayList<Server> loadServers() {
        ArrayList<Server> servers = new ArrayList<>();
        File file = getServersFile();
        if (!file.isFile()) return servers;
        String text;
        try {
            text = decodeIni(Files.readAllBytes(file.toPath()));
        }
        catch (IOException e) {
            return servers;
        }
        Server current = null;
        for (String raw : text.split("\r?\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith(";")) continue;
            if (line.startsWith("[") && line.endsWith("]")) {
                current = new Server();
                current.name = line.substring(1, line.length() - 1);
                servers.add(current);
                continue;
            }
            int eq = line.indexOf('=');
            if (current == null || eq < 0) continue;
            String key = line.substring(0, eq).trim().toLowerCase(Locale.ENGLISH);
            String value = line.substring(eq + 1).trim();
            switch (key) {
                case "host": current.host = value; break;
                case "user": current.user = value; break;
                case "password": current.pass = value; break;
                case "domain": current.domain = value; break;
            }
        }
        servers.removeIf((s) -> s.host.isEmpty());
        return servers;
    }

    /** Writes the list in the same UTF-16 INI format WFM reads (Wine's profile functions). */
    public static boolean saveServers(List<Server> servers) {
        File file = getServersFile();
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return false;
        StringBuilder sb = new StringBuilder();
        for (Server s : servers) {
            sb.append('[').append(s.name).append("]\r\n");
            sb.append("Host=").append(s.host).append("\r\n");
            sb.append("User=").append(s.user).append("\r\n");
            sb.append("Password=").append(s.pass).append("\r\n");
            sb.append("Domain=").append(s.domain).append("\r\n");
        }
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(new byte[]{(byte) 0xff, (byte) 0xfe});
            out.write(sb.toString().getBytes(StandardCharsets.UTF_16LE));
            return true;
        }
        catch (IOException e) {
            return false;
        }
    }

    private static String decodeIni(byte[] data) {
        if (data.length >= 2 && (data[0] & 0xff) == 0xff && (data[1] & 0xff) == 0xfe)
            return new String(data, 2, data.length - 2, StandardCharsets.UTF_16LE);
        if (data.length >= 2 && (data[0] & 0xff) == 0xfe && (data[1] & 0xff) == 0xff)
            return new String(data, 2, data.length - 2, StandardCharsets.UTF_16BE);
        if (data.length >= 3 && (data[0] & 0xff) == 0xef && (data[1] & 0xff) == 0xbb && (data[2] & 0xff) == 0xbf)
            return new String(data, 3, data.length - 3, StandardCharsets.UTF_8);
        return new String(data, StandardCharsets.UTF_8);
    }

    // ---- rclone remote control ----

    public void stop() {
        server.stop();
        baseUrl = null;
    }

    private synchronized void ensureStarted() throws NetException {
        String info = server.start();
        if (info.isEmpty()) throw new NetException(server.getLastError());
        String[] parts = info.split(" ");
        baseUrl = "http://" + parts[0] + "/";
        auth = "Basic " + Base64.encodeToString((parts[1] + ":" + parts[2]).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    public JSONObject call(String method, JSONObject body) throws NetException {
        ensureStarted();
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(baseUrl + method).openConnection();
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Authorization", auth);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(120000);
            connection.setDoOutput(true);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = connection.getResponseCode();
            InputStream in = code < 400 ? connection.getInputStream() : connection.getErrorStream();
            String text = in != null ? readAll(in) : "";
            JSONObject result = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            if (code >= 400) throw new NetException(result.optString("error", "HTTP " + code));
            return result;
        }
        catch (IOException | JSONException e) {
            throw new NetException(e.getMessage() != null ? e.getMessage() : e.toString());
        }
        finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        int n;
        while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    /** rclone-obscures a password for the INI file (and for connection strings). */
    public String obscure(String password) throws NetException {
        try {
            return call("core/obscure", new JSONObject().put("clear", password)).optString("obscured", "");
        }
        catch (JSONException e) {
            throw new NetException(e.toString());
        }
    }

    /** "smb://server/share", "\\server\share" and "server" all give "server" ("server:port" stays). */
    public static String cleanHost(String host) {
        String h = host.trim();
        for (String scheme : new String[]{"smb:", "cifs:", "file:"}) {
            if (h.toLowerCase(Locale.ENGLISH).startsWith(scheme)) {
                h = h.substring(scheme.length());
                break;
            }
        }
        while (h.startsWith("/") || h.startsWith("\\")) h = h.substring(1);
        int end = indexOfSlash(h);
        if (end >= 0) h = h.substring(0, end);
        return h.trim();
    }

    /** The "share/dir" part typed after the server in the host field, or "". */
    public static String getHostPath(String host) {
        String h = host.trim();
        for (String scheme : new String[]{"smb:", "cifs:", "file:"}) {
            if (h.toLowerCase(Locale.ENGLISH).startsWith(scheme)) {
                h = h.substring(scheme.length());
                break;
            }
        }
        while (h.startsWith("/") || h.startsWith("\\")) h = h.substring(1);
        int end = indexOfSlash(h);
        if (end < 0) return "";
        String path = h.substring(end + 1).replace('\\', '/');
        while (path.startsWith("/")) path = path.substring(1);
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return path;
    }

    private static int indexOfSlash(String s) {
        int a = s.indexOf('/'), b = s.indexOf('\\');
        if (a < 0) return b;
        if (b < 0) return a;
        return Math.min(a, b);
    }

    private static void addParam(StringBuilder sb, String key, String value) {
        if (value == null || value.isEmpty()) return;
        sb.append(',').append(key).append("='").append(value.replace("'", "''")).append('\'');
    }

    /** ":smb,host=...:<path>" for a path on the server ("share/dir/..."). */
    public static String serverFs(Server server, String path) {
        String host = cleanHost(server.host);
        String port = null;
        int colon = host.indexOf(':');
        if (colon >= 0 && host.indexOf(':', colon + 1) < 0) {
            port = host.substring(colon + 1);
            host = host.substring(0, colon);
        }
        StringBuilder sb = new StringBuilder(":smb");
        addParam(sb, "host", host);
        addParam(sb, "port", port);
        addParam(sb, "user", server.user);
        addParam(sb, "pass", server.pass);
        addParam(sb, "domain", server.domain);
        // Each folder path is its own cached rclone backend with its own connection pool; close idle
        // connections soon so old pools don't use up the server's connection limit.
        addParam(sb, "idle_timeout", "10s");
        // rclone turns the full-width forms of the characters Windows forbids in names into the plain ones
        // (full-width question mark -> "?"), which Android's shared storage refuses. Leave names as they are.
        addParam(sb, "encoding", "Slash,Ctl,RightSpace,RightPeriod,InvalidUtf8,Dot");
        return sb.append(':').append(serverPath(path)).toString();
    }

    /**
     * A path as it is on the server: characters that Windows forbids in names become their full-width forms,
     * for typed names and for bookmarks saved when rclone listed such names with the plain characters.
     */
    private static String serverPath(String path) {
        StringBuilder sb = new StringBuilder(path);
        for (int i = 0; i < sb.length(); i++) {
            char c = sb.charAt(i);
            if ("<>\":?*|\\".indexOf(c) >= 0) sb.setCharAt(i, (char)(c + 0xFEE0));
        }
        return sb.toString();
    }

    /** A name for one side of a copy. */
    private static String nameOn(String fs, String name) {
        return fs.startsWith(":smb") ? serverPath(name) : name;
    }

    public static String localFs(File dir) {
        return ":local:" + dir.getAbsolutePath();
    }

    public static String join(String dir, String name) {
        return dir.isEmpty() ? name : dir + "/" + name;
    }

    /** Browsing gives up on an unreachable server after ~10 s instead of rclone's 1 min x retries. */
    private static final JSONObject BROWSE_CONFIG = new JSONObject();
    static {
        try {
            // nanoseconds: accepted by both time.Duration and fs.Duration
            BROWSE_CONFIG.put("ConnectTimeout", 10_000_000_000L).put("LowLevelRetries", 1);
        }
        catch (JSONException ignored) {}
    }

    /** Lists a folder on the server; path "" lists the shares. */
    public ArrayList<Item> list(Server server, String path) throws NetException {
        try {
            JSONObject result = call("operations/list", new JSONObject()
                .put("fs", serverFs(server, ""))
                .put("remote", serverPath(path))
                .put("_config", BROWSE_CONFIG));
            JSONArray list = result.optJSONArray("list");
            ArrayList<Item> items = new ArrayList<>();
            if (list == null) return items;
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.getJSONObject(i);
                items.add(new Item(o.optString("Name"), o.optBoolean("IsDir"), o.optLong("Size", 0),
                    path.isEmpty() ? 0 : parseTime(o.optString("ModTime"))));
            }
            items.sort((a, b) -> {
                int value = Boolean.compare(b.isDir, a.isDir);
                return value != 0 ? value : a.name.compareToIgnoreCase(b.name);
            });
            return items;
        }
        catch (JSONException e) {
            throw new NetException(e.toString());
        }
    }

    private static long parseTime(String text) {
        if (text == null || text.length() < 19) return 0;
        try {
            SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            long time = format.parse(text.substring(0, 19)).getTime();
            // The offset after the seconds (fractions skipped): "Z" or "+hh:mm" / "-hh:mm".
            int i = 19;
            while (i < text.length() && (text.charAt(i) == '.' || Character.isDigit(text.charAt(i)))) i++;
            if (i + 6 <= text.length() && (text.charAt(i) == '+' || text.charAt(i) == '-')) {
                int sign = text.charAt(i) == '+' ? 1 : -1;
                int h = Integer.parseInt(text.substring(i + 1, i + 3));
                int m = Integer.parseInt(text.substring(i + 4, i + 6));
                time -= sign * (h * 3600000L + m * 60000L);
            }
            return time;
        }
        catch (ParseException | RuntimeException e) {
            return 0;
        }
    }

    /** Size and date of one file or folder on the server, or null when it does not exist. */
    public Item stat(Server server, String path) throws NetException {
        try {
            JSONObject item = call("operations/stat", new JSONObject()
                .put("fs", serverFs(server, ""))
                .put("remote", serverPath(path))
                .put("_config", BROWSE_CONFIG)).optJSONObject("item");
            if (item == null) return null;
            return new Item(item.optString("Name"), item.optBoolean("IsDir"), item.optLong("Size", 0), parseTime(item.optString("ModTime")));
        }
        catch (JSONException e) {
            throw new NetException(e.toString());
        }
    }

    /** Copies one small file and waits for it, giving up soon on an unreachable server. */
    public void copySmallFile(String srcDirFs, String dstDirFs, String name) throws NetException {
        try {
            call("operations/copyfile", new JSONObject()
                .put("srcFs", srcDirFs).put("srcRemote", nameOn(srcDirFs, name))
                .put("dstFs", dstDirFs).put("dstRemote", nameOn(dstDirFs, name))
                // IgnoreTimes: always write, even when size and date look the same.
                .put("_config", new JSONObject().put("ConnectTimeout", 10_000_000_000L).put("LowLevelRetries", 1).put("IgnoreTimes", true)));
        }
        catch (JSONException e) {
            throw new NetException(e.toString());
        }
    }

    public void mkdir(Server server, String path) throws NetException {
        try {
            call("operations/mkdir", new JSONObject().put("fs", serverFs(server, "")).put("remote", serverPath(path)));
        }
        catch (JSONException e) {
            throw new NetException(e.toString());
        }
    }

    public void delete(Server server, String path, boolean isDir) throws NetException {
        try {
            if (isDir) call("operations/purge", new JSONObject().put("fs", serverFs(server, "")).put("remote", serverPath(path)));
            else call("operations/deletefile", new JSONObject().put("fs", serverFs(server, "")).put("remote", serverPath(path)));
        }
        catch (JSONException e) {
            throw new NetException(e.toString());
        }
    }

    /** Renames inside the same folder of the server. */
    public void rename(Server server, String path, String newPath, boolean isDir, Job job) throws NetException {
        try {
            String fs = serverFs(server, "");
            if (isDir) {
                runJob("sync/move", new JSONObject().put("srcFs", serverFs(server, path)).put("dstFs", serverFs(server, newPath))
                    .put("createEmptySrcDirs", true).put("deleteEmptySrcDirs", true), job, null);
                removeEmptyDirTree(serverFs(server, path), fs, path);
            }
            else {
                call("operations/movefile", new JSONObject().put("srcFs", fs).put("srcRemote", serverPath(path))
                    .put("dstFs", fs).put("dstRemote", serverPath(newPath)));
            }
        }
        catch (JSONException e) {
            throw new NetException(e.toString());
        }
    }

    /** Total file count and byte size of a remote directory. */
    public static final class SizeInfo {
        public final long count;
        public final long bytes;

        SizeInfo(long count, long bytes) {
            this.count = count;
            this.bytes = bytes;
        }
    }

    /** Counts total files and bytes under a remote directory via rclone operations/size (cancellable via job). */
    public SizeInfo size(Server server, String path, Job job) throws NetException {
        try {
            JSONObject body = new JSONObject().put("fs", serverFs(server, path));
            JSONObject out = runJob("operations/size", body, job, null);
            if (out == null) return new SizeInfo(0, 0);
            return new SizeInfo(out.optLong("count", 0), out.optLong("bytes", 0));
        }
        catch (JSONException e) {
            throw new NetException(e.toString());
        }
    }

    /**
     * Copies one file or folder from srcDirFs/name to dstDirFs/name (each side a connection string:
     * {@link #serverFs} or {@link #localFs}). Waits for the job, reporting progress.
     */
    public void copy(String srcDirFs, String dstDirFs, String name, boolean isDir, boolean move,
                     Job job, ProgressListener listener) throws NetException {
        copy(srcDirFs, dstDirFs, name, isDir, move, false, job, listener);
    }

    public void copy(String srcDirFs, String dstDirFs, String name, boolean isDir, boolean move,
                     boolean skipExisting, Job job, ProgressListener listener) throws NetException {
        try {
            JSONObject body = new JSONObject();
            String method;
            if (isDir) {
                method = move ? "sync/move" : "sync/copy";
                body.put("srcFs", joinFs(srcDirFs, name)).put("dstFs", joinFs(dstDirFs, name)).put("createEmptySrcDirs", true);
                if (move) body.put("deleteEmptySrcDirs", true);
            }
            else {
                method = move ? "operations/movefile" : "operations/copyfile";
                body.put("srcFs", srcDirFs).put("srcRemote", nameOn(srcDirFs, name)).put("dstFs", dstDirFs).put("dstRemote", nameOn(dstDirFs, name));
            }
            if (skipExisting) {
                body.put("_config", new JSONObject().put("IgnoreExisting", true));
            }
            runJob(method, body, job, listener);
            if (isDir && move) {
                // rclone sync/move with deleteEmptySrcDirs removes empty subdirectories inside srcFs,
                // but leaves the root srcFs folder itself behind; remove it if empty.
                removeEmptyDirTree(joinFs(srcDirFs, name), srcDirFs, name);
            }
        }
        catch (JSONException e) {
            throw new NetException(e.toString());
        }
    }

    /** Safely removes a directory tree only if it contains no remaining files (never deletes files). */
    private void removeEmptyDirTree(String fullFs, String parentFs, String remoteName) {
        try {
            call("operations/rmdirs", new JSONObject().put("fs", fullFs).put("leaveRoot", false));
        }
        catch (NetException | JSONException ignored) {
            try {
                call("operations/rmdir", new JSONObject().put("fs", parentFs).put("remote", nameOn(parentFs, remoteName)));
            }
            catch (NetException | JSONException ignored2) {}
        }
    }

    private static String joinFs(String dirFs, String name) {
        name = nameOn(dirFs, name);
        if (dirFs.endsWith(":") || dirFs.endsWith("/")) return dirFs + name;
        return dirFs + "/" + name;
    }

    private JSONObject runJob(String method, JSONObject body, Job job, ProgressListener listener) throws NetException, JSONException {
        body.put("_async", true);
        long jobId = call(method, body).optLong("jobid", -1);
        if (jobId < 0) throw new NetException("rclone did not start " + method);
        if (job != null) job.jobId = jobId;
        JSONObject jobBody = new JSONObject().put("jobid", jobId);
        JSONObject groupBody = new JSONObject().put("group", "job/" + jobId);
        boolean stopped = false;
        while (true) {
            try {
                Thread.sleep(300);
            }
            catch (InterruptedException e) {
                if (job != null) job.cancel();
            }
            if (job != null && job.isCanceled() && !stopped) {
                try {
                    call("job/stop", jobBody);
                }
                catch (NetException e) {}
                stopped = true;
            }
            if (listener != null) {
                try {
                    JSONObject stats = call("core/stats", groupBody);
                    listener.onProgress(stats.optLong("bytes", 0), stats.optLong("totalBytes", 0),
                        stats.optLong("transfers", 0), stats.optLong("totalTransfers", 0));
                }
                catch (NetException e) {}
            }
            JSONObject status = call("job/status", jobBody);
            if (status.optBoolean("finished")) {
                if (job != null && job.isCanceled()) throw new NetException("canceled");
                if (!status.optBoolean("success")) throw new NetException(status.optString("error", method + " failed"));
                return status.optJSONObject("output");
            }
        }
    }
}
