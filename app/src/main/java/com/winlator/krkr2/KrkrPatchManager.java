package com.winlator.krkr2;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import androidx.preference.PreferenceManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Manages KiriKiri2/Kirikiroid2 patch sources (default zeas2 GitHub Pages repository plus
 * user-added custom pages), parses alldata.js / JSON catalogs, and downloads patch files
 * (patch.tjs, xp3filter.tjs, patch*.xp3, etc., including zip extraction) into a game folder.
 */
public final class KrkrPatchManager {
    public static final String DEFAULT_SOURCE_NAME = "Kirikiroid2 Patch Library (zeas2)";
    public static final String DEFAULT_SOURCE_URL = "https://zeas2.github.io/Kirikiroid2_patch/patch/";
    private static final String PREF_CUSTOM_SOURCES = "krkr2_custom_patch_sources";
    private static final String USER_AGENT = "Winlator-KrKr2/1.0";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;

    private static final Set<String> KNOWN_PATCH_FILENAMES = new HashSet<>(Arrays.asList(
        "patch.tjs", "xp3filter.tjs", "override2.tjs", "afterstartup.tjs",
        "patch.xp3", "patch2.xp3", "patch3.xp3", "pbd.xp3", "others.xp3"
    ));

    private KrkrPatchManager() {}

    public static final class PatchSource {
        public final String name;
        public final String url;
        public final boolean builtIn;

        public PatchSource(String name, String url, boolean builtIn) {
            this.name = name;
            this.url = url;
            this.builtIn = builtIn;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    public static final class PatchEntry {
        public final long timestamp;
        public final String brand;
        public final String id;
        public final String title;
        public final List<String> files;
        public final String baseUrl;

        public PatchEntry(long timestamp, String brand, String id, String title, List<String> files, String baseUrl) {
            this.timestamp = timestamp;
            this.brand = brand != null ? brand : "";
            this.id = id != null ? id : "";
            this.title = title != null ? title : "";
            this.files = files != null ? files : new ArrayList<>();
            this.baseUrl = baseUrl;
        }

        public String getFileSummary() {
            if (files.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < files.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(extractFileName(files.get(i)));
            }
            return sb.toString();
        }
    }

    public static final class CatalogResult {
        public final boolean isCatalog;
        public final List<PatchEntry> entries;
        public final String webUrl;

        private CatalogResult(boolean isCatalog, List<PatchEntry> entries, String webUrl) {
            this.isCatalog = isCatalog;
            this.entries = entries;
            this.webUrl = webUrl;
        }

        public static CatalogResult catalog(List<PatchEntry> entries) {
            return new CatalogResult(true, entries, null);
        }

        public static CatalogResult webPage(String url) {
            return new CatalogResult(false, new ArrayList<>(), url);
        }
    }

    public interface DownloadProgress {
        void onProgress(String fileName, int fileIndex, int totalFiles, long bytesRead, long totalBytes);
    }

    public static List<PatchSource> getSources(Context context) {
        List<PatchSource> list = new ArrayList<>();
        list.add(new PatchSource(DEFAULT_SOURCE_NAME, DEFAULT_SOURCE_URL, true));

        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        String raw = prefs.getString(PREF_CUSTOM_SOURCES, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                String url = obj.optString("url", "").trim();
                String name = obj.optString("name", "").trim();
                if (!url.isEmpty()) {
                    if (name.isEmpty()) name = deriveSourceName(url);
                    list.add(new PatchSource(name, url, false));
                }
            }
        }
        catch (Exception ignored) {}
        return list;
    }

    public static PatchSource addCustomSource(Context context, String name, String rawUrl) {
        String normalized = normalizePageUrl(rawUrl);
        if (normalized == null) return null;
        String cleanName = (name != null && !name.trim().isEmpty()) ? name.trim() : deriveSourceName(normalized);

        List<PatchSource> existing = getSources(context);
        JSONArray custom = new JSONArray();
        for (PatchSource src : existing) {
            if (src.builtIn) continue;
            if (src.url.equalsIgnoreCase(normalized)) continue;
            try {
                JSONObject obj = new JSONObject();
                obj.put("name", src.name);
                obj.put("url", src.url);
                custom.put(obj);
            }
            catch (Exception ignored) {}
        }
        try {
            JSONObject added = new JSONObject();
            added.put("name", cleanName);
            added.put("url", normalized);
            custom.put(added);
        }
        catch (Exception ignored) {}

        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putString(PREF_CUSTOM_SOURCES, custom.toString())
            .apply();
        return new PatchSource(cleanName, normalized, false);
    }

    public static void removeCustomSource(Context context, String url) {
        if (url == null) return;
        List<PatchSource> existing = getSources(context);
        JSONArray custom = new JSONArray();
        for (PatchSource src : existing) {
            if (src.builtIn) continue;
            if (src.url.equalsIgnoreCase(url)) continue;
            try {
                JSONObject obj = new JSONObject();
                obj.put("name", src.name);
                obj.put("url", src.url);
                custom.put(obj);
            }
            catch (Exception ignored) {}
        }
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putString(PREF_CUSTOM_SOURCES, custom.toString())
            .apply();
    }

    public static String normalizePageUrl(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash).trim();
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            s = "https://" + s;
        }
        try {
            URL u = new URL(s);
            if (u.getHost() == null || u.getHost().isEmpty()) return null;
            return s;
        }
        catch (Exception e) {
            return null;
        }
    }

    private static String deriveSourceName(String url) {
        try {
            URL u = new URL(url);
            String host = u.getHost();
            String path = u.getPath();
            if (path != null && path.length() > 1) {
                String trimmed = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
                if (trimmed.length() > 28) trimmed = trimmed.substring(0, 28) + "...";
                return host + trimmed;
            }
            return host;
        }
        catch (Exception e) {
            return url;
        }
    }

    private static String toBaseDirectoryUrl(String pageUrl) {
        String s = pageUrl;
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        if (s.endsWith("/")) return s;
        int lastSlash = s.lastIndexOf('/');
        int protoEnd = s.indexOf("://");
        if (lastSlash <= protoEnd + 2) return s + "/";
        String lastSeg = s.substring(lastSlash + 1).toLowerCase(Locale.ENGLISH);
        if (lastSeg.endsWith(".html") || lastSeg.endsWith(".htm") ||
            lastSeg.endsWith(".js") || lastSeg.endsWith(".json")) {
            return s.substring(0, lastSlash + 1);
        }
        return s + "/";
    }

    /**
     * Fetches a patch source. If it exposes a Kirikiroid2 alldata.js or compatible JSON catalog,
     * returns CatalogResult.catalog(...); otherwise returns CatalogResult.webPage(...) so the UI
     * can open it in the built-in WebView patch browser with download interception.
     */
    public static CatalogResult fetchCatalog(PatchSource source) throws IOException {
        String url = source.url;
        String baseDir = toBaseDirectoryUrl(url);
        String lower = url.toLowerCase(Locale.ENGLISH);

        // 1) Direct .js / .json catalog URL
        if (lower.endsWith(".js") || lower.endsWith(".json")) {
            String body = downloadText(url);
            List<PatchEntry> parsed = parseCatalogText(body, baseDir);
            if (parsed != null) return CatalogResult.catalog(parsed);
            return CatalogResult.webPage(url);
        }

        // 2) Try <baseDir>alldata.js (Kirikiroid2_patch & compatible mirrors/forks)
        try {
            String body = downloadText(baseDir + "alldata.js");
            List<PatchEntry> parsed = parseCatalogText(body, baseDir);
            if (parsed != null) return CatalogResult.catalog(parsed);
        }
        catch (IOException e) {
            if (source.builtIn) throw e;
        }

        // 3) For custom pages without alldata.js, open as an interactive WebView patch browser
        return CatalogResult.webPage(url);
    }

    private static List<PatchEntry> parseCatalogText(String raw, String baseUrl) {
        if (raw == null) return null;
        int start = raw.indexOf('[');
        int end = raw.lastIndexOf(']');
        if (start < 0 || end <= start) return null;

        String jsonText = raw.substring(start, end + 1);
        // Strip optional trailing comma before closing bracket/brace
        jsonText = jsonText.replaceAll(",\\s*]", "]").replaceAll(",\\s*}", "}");

        try {
            JSONArray root = new JSONArray(jsonText);
            List<PatchEntry> entries = new ArrayList<>(root.length());
            for (int i = 0; i < root.length(); i++) {
                Object item = root.opt(i);
                if (item instanceof JSONArray) {
                    // alldata.js tuple: [timestamp, brand, id, title, [file1, file2, ...]]
                    JSONArray row = (JSONArray) item;
                    if (row.length() < 5) continue;
                    long ts = row.optLong(0, 0L);
                    String brand = row.optString(1, "");
                    String id = row.optString(2, "");
                    String title = row.optString(3, id);
                    JSONArray filesArr = row.optJSONArray(4);
                    List<String> files = new ArrayList<>();
                    if (filesArr != null) {
                        for (int j = 0; j < filesArr.length(); j++) {
                            String f = filesArr.optString(j, "").trim();
                            if (!f.isEmpty()) files.add(f);
                        }
                    }
                    if (!files.isEmpty()) {
                        entries.add(new PatchEntry(ts, brand, id, title, files, baseUrl));
                    }
                }
                else if (item instanceof JSONObject) {
                    // Generic object catalog: {title, brand, files: [...]}
                    JSONObject obj = (JSONObject) item;
                    String title = obj.optString("title", obj.optString("name", "")).trim();
                    String brand = obj.optString("brand", obj.optString("maker", "")).trim();
                    long ts = obj.optLong("timestamp", 0L);
                    List<String> files = new ArrayList<>();
                    JSONArray filesArr = obj.optJSONArray("files");
                    if (filesArr != null) {
                        for (int j = 0; j < filesArr.length(); j++) {
                            String f = filesArr.optString(j, "").trim();
                            if (!f.isEmpty()) files.add(f);
                        }
                    }
                    else {
                        String single = obj.optString("url", "").trim();
                        if (!single.isEmpty()) files.add(single);
                    }
                    if (!title.isEmpty() && !files.isEmpty()) {
                        entries.add(new PatchEntry(ts, brand, title, title, files, baseUrl));
                    }
                }
            }
            return entries;
        }
        catch (Exception e) {
            return null;
        }
    }

    /** Returns true if a file in a patch entry should be selected for download by default on Android. */
    public static boolean isDefaultCheckedFile(String fileRef) {
        String name = extractFileName(fileRef).toLowerCase(Locale.ENGLISH);
        if (name.endsWith(".exe") || name.endsWith(".bat") || name.endsWith(".cmd") ||
            name.endsWith(".dll") || name.endsWith(".key") ||
            name.equals("readme.md") || name.equals("readme.txt") || name.endsWith(".md")) {
            return false;
        }
        return true;
    }

    public static String extractFileName(String fileRef) {
        if (fileRef == null) return "";
        String s = fileRef;
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int h = s.indexOf('#');
        if (h >= 0) s = s.substring(0, h);
        int slash = s.lastIndexOf('/');
        String name = slash >= 0 ? s.substring(slash + 1) : s;
        try {
            name = URLDecoder.decode(name, "UTF-8");
        }
        catch (Exception ignored) {}
        name = name.replace('\\', '_').replace('/', '_').trim();
        if (name.equals(".") || name.equals("..")) return "";
        return name;
    }

    /** Resolves a relative or absolute patch file reference into a properly percent-encoded HTTP URL. */
    public static String resolveFileUrl(String baseUrl, String fileRef) throws IOException {
        if (fileRef == null || fileRef.trim().isEmpty()) throw new IOException("Empty patch file URL");
        String ref = fileRef.trim();
        if (ref.startsWith("http://") || ref.startsWith("https://")) {
            return ref.replace(" ", "%20");
        }

        // Resolve relative segments (including "../") against baseUrl path
        URL base = new URL(baseUrl);
        String basePath = base.getPath();
        if (!basePath.endsWith("/")) {
            int slash = basePath.lastIndexOf('/');
            basePath = slash >= 0 ? basePath.substring(0, slash + 1) : "/";
        }

        List<String> segments = new ArrayList<>();
        for (String seg : basePath.split("/")) {
            if (!seg.isEmpty()) segments.add(seg);
        }
        for (String seg : ref.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) {
                if (!segments.isEmpty()) segments.remove(segments.size() - 1);
            }
            else {
                segments.add(seg);
            }
        }

        StringBuilder encodedPath = new StringBuilder();
        for (String seg : segments) {
            encodedPath.append('/').append(encodeSegmentIfNeeded(seg));
        }
        StringBuilder out = new StringBuilder();
        out.append(base.getProtocol()).append("://").append(base.getHost());
        if (base.getPort() != -1) out.append(':').append(base.getPort());
        out.append(encodedPath);
        return out.toString();
    }

    private static String encodeSegmentIfNeeded(String seg) {
        // Avoid double-encoding segments that already contain %XX escapes
        boolean hasPercentEscape = false;
        for (int i = 0; i + 2 < seg.length(); i++) {
            if (seg.charAt(i) == '%' && isHex(seg.charAt(i + 1)) && isHex(seg.charAt(i + 2))) {
                hasPercentEscape = true;
                break;
            }
        }
        if (hasPercentEscape) return seg.replace(" ", "%20");
        return Uri.encode(seg);
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    /** Downloads all selected patch files into gameDir (extracting .zip archives automatically). */
    public static int downloadPatchFiles(String baseUrl, List<String> fileRefs, File gameDir, DownloadProgress progress) throws IOException {
        if (gameDir == null || !gameDir.isDirectory()) {
            throw new IOException("Game directory not found");
        }
        int installedCount = 0;
        int total = fileRefs.size();
        for (int i = 0; i < total; i++) {
            String ref = fileRefs.get(i);
            String fileName = extractFileName(ref);
            if (fileName.isEmpty()) continue;
            String resolvedUrl = resolveFileUrl(baseUrl, ref);
            installedCount += downloadSingleUrl(resolvedUrl, fileName, gameDir, i + 1, total, progress);
        }
        return installedCount;
    }

    /** Downloads a single URL (e.g. from a patch entry or WebView browser) into gameDir, unzipping if .zip. */
    public static int downloadSingleUrl(String url, String suggestedFileName, File gameDir,
                                        int fileIndex, int totalFiles, DownloadProgress progress) throws IOException {
        String fileName = (suggestedFileName != null && !suggestedFileName.trim().isEmpty())
            ? extractFileName(suggestedFileName)
            : extractFileName(url);
        if (fileName.isEmpty()) fileName = "patch.tjs";

        HttpURLConnection conn = openConnectionFollowingRedirects(url);
        try {
            long totalBytes = conn.getContentLengthLong();
            if (fileName.toLowerCase(Locale.ENGLISH).endsWith(".zip")) {
                File tmpZip = new File(gameDir, ".krkr_patch_download.tmp");
                try {
                    streamToFile(conn.getInputStream(), tmpZip, fileName, fileIndex, totalFiles, totalBytes, progress);
                    return extractZipToGameDir(tmpZip, gameDir);
                }
                finally {
                    tmpZip.delete();
                }
            }
            else {
                File target = new File(gameDir, fileName);
                streamToFile(conn.getInputStream(), target, fileName, fileIndex, totalFiles, totalBytes, progress);
                return 1;
            }
        }
        finally {
            conn.disconnect();
        }
    }

    private static void streamToFile(InputStream rawIn, File target, String displayName,
                                     int fileIndex, int totalFiles, long totalBytes,
                                     DownloadProgress progress) throws IOException {
        byte[] buf = new byte[16384];
        long readTotal = 0;
        long lastNotify = 0;
        if (progress != null) progress.onProgress(displayName, fileIndex, totalFiles, 0, totalBytes);
        try (InputStream in = new BufferedInputStream(rawIn);
             FileOutputStream out = new FileOutputStream(target, false)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
                readTotal += n;
                long now = System.currentTimeMillis();
                if (progress != null && now - lastNotify >= 100) {
                    lastNotify = now;
                    progress.onProgress(displayName, fileIndex, totalFiles, readTotal, totalBytes);
                }
            }
            out.flush();
        }
        if (progress != null) progress.onProgress(displayName, fileIndex, totalFiles, readTotal, totalBytes);
    }

    /** Extracts patch files from a zip directly into gameDir (flattening single top-level folder if present). */
    public static int extractZipToGameDir(File zipFile, File gameDir) throws IOException {
        int count = 0;
        byte[] buf = new byte[16384];
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new java.io.FileInputStream(zipFile)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String baseName = extractFileName(entry.getName());
                if (baseName.isEmpty() || baseName.startsWith(".")) continue;
                String lower = baseName.toLowerCase(Locale.ENGLISH);
                if (lower.endsWith(".exe") || lower.endsWith(".bat") || lower.endsWith(".cmd")) continue;

                File outFile = new File(gameDir, baseName);
                try (FileOutputStream out = new FileOutputStream(outFile, false)) {
                    int n;
                    while ((n = zis.read(buf)) >= 0) {
                        out.write(buf, 0, n);
                    }
                }
                count++;
                zis.closeEntry();
            }
        }
        return count;
    }

    /** Returns known Kirikiroid2 patch files currently installed in gameDir. */
    public static List<File> listInstalledPatchFiles(File gameDir) {
        List<File> found = new ArrayList<>();
        if (gameDir == null || !gameDir.isDirectory()) return found;
        File[] files = gameDir.listFiles();
        if (files == null) return found;
        Arrays.sort(files, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File f : files) {
            if (!f.isFile()) continue;
            String lower = f.getName().toLowerCase(Locale.ENGLISH);
            if (KNOWN_PATCH_FILENAMES.contains(lower)) {
                found.add(f);
            }
        }
        return found;
    }

    private static String downloadText(String urlStr) throws IOException {
        HttpURLConnection conn = openConnectionFollowingRedirects(urlStr);
        try (InputStream in = new BufferedInputStream(conn.getInputStream());
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
        finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openConnectionFollowingRedirects(String urlStr) throws IOException {
        String current = urlStr;
        for (int redirects = 0; redirects < 6; redirects++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IOException("Redirect without Location header");
                }
                current = new URL(new URL(current), location).toString();
                continue;
            }
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new IOException("HTTP " + code + " for " + current);
            }
            return conn;
        }
        throw new IOException("Too many redirects for " + urlStr);
    }
}
