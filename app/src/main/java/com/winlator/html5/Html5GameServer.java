package com.winlator.html5;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Serves a game's folder to the WebView under a made-up https origin, one per
 * game so their localStorage/IndexedDB stay apart. Files are read in place;
 * nothing is copied or changed on disk. The entry page gets our shim injected.
 */
class Html5GameServer {
    static final String SHIM_PATH = "/__winlator/shim.js";
    private static final Pattern RANGE_RE = Pattern.compile("bytes=(\\d*)-(\\d*)");
    private static final Map<String, String> MIME_TYPES = new HashMap<>();
    private static final Map<String, String> ALTERNATE_EXTENSIONS = new HashMap<>();

    static {
        // plain and encrypted (MV .rpgmv*, MZ *_) audio, and video
        String[][] alternates = {{"m4a", "ogg"}, {"rpgmvm", "rpgmvo"}, {"m4a_", "ogg_"}, {"mp4", "webm"}};
        for (String[] pair : alternates) {
            ALTERNATE_EXTENSIONS.put(pair[0], pair[1]);
            ALTERNATE_EXTENSIONS.put(pair[1], pair[0]);
        }

        String[][] types = {
            {"html", "text/html"}, {"htm", "text/html"}, {"js", "text/javascript"}, {"mjs", "text/javascript"},
            {"json", "application/json"}, {"css", "text/css"}, {"txt", "text/plain"}, {"xml", "text/xml"},
            {"csv", "text/csv"}, {"png", "image/png"}, {"jpg", "image/jpeg"}, {"jpeg", "image/jpeg"},
            {"gif", "image/gif"}, {"webp", "image/webp"}, {"bmp", "image/bmp"}, {"svg", "image/svg+xml"},
            {"ico", "image/x-icon"}, {"ogg", "audio/ogg"}, {"oga", "audio/ogg"}, {"m4a", "audio/mp4"},
            {"mp3", "audio/mpeg"}, {"wav", "audio/wav"}, {"opus", "audio/ogg"}, {"mp4", "video/mp4"},
            {"webm", "video/webm"}, {"ogv", "video/ogg"}, {"woff", "font/woff"}, {"woff2", "font/woff2"},
            {"ttf", "font/ttf"}, {"otf", "font/otf"}, {"wasm", "application/wasm"}
        };
        for (String[] type : types) MIME_TYPES.put(type[0], type[1]);
    }

    private final Context context;
    private final Html5Game game;
    private final String host;
    private final File rootDir;
    private final Consumer<String> logger;

    Html5GameServer(Context context, Html5Game game, Consumer<String> logger) {
        this.context = context;
        this.game = game;
        this.host = game.id + ".game.winlator";
        this.rootDir = Html5FileBridge.canonical(game.gameDir);
        this.logger = logger;
    }

    String getEntryUrl() {
        return "https://" + host + "/" + Uri.encode(game.entry, "/");
    }

    boolean isGameUrl(Uri url) {
        return host.equals(url.getHost());
    }

    WebResourceResponse handle(WebResourceRequest request) {
        Uri url = request.getUrl();
        if (!isGameUrl(url)) return null;

        String path = url.getPath();
        if (path == null || path.isEmpty() || path.equals("/")) path = "/" + game.entry;

        if (path.equals(SHIM_PATH)) return serveAsset("html5/shim.js", "text/javascript");

        File file = Html5FileBridge.resolve(rootDir, path);
        if (file != null && !file.isFile()) {
            File alternate = findAlternate(file);
            if (alternate != null) file = alternate;
        }
        if (file == null || !file.isFile()) {
            logger.accept("not found: " + path);
            return error(404, "Not Found");
        }

        try {
            if (path.equals("/" + game.entry)) return serveEntry(file);
            return serveFile(file, request.getRequestHeaders());
        }
        catch (IOException e) {
            logger.accept("read error: " + path + ": " + e);
            return error(500, "Internal Error");
        }
    }

    /**
     * RPG Maker MV asks for .m4a audio and .mp4 video on phones, but games
     * built for Windows usually ship only .ogg and .webm (and the reverse can
     * happen). Serve the other format of the same file when it exists.
     */
    private static File findAlternate(File file) {
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        if (dot < 0) return null;
        String ext = name.substring(dot + 1).toLowerCase(Locale.ENGLISH);
        String other = ALTERNATE_EXTENSIONS.get(ext);
        if (other == null) return null;
        File alternate = new File(file.getParentFile(), name.substring(0, dot + 1) + other);
        return alternate.isFile() ? alternate : null;
    }

    private WebResourceResponse serveEntry(File file) throws IOException {
        String html = new String(readAll(new FileInputStream(file)), StandardCharsets.UTF_8);
        String shimTag = "<script src=\"" + SHIM_PATH + "\"></script>";
        Matcher head = Pattern.compile("<head[^>]*>", Pattern.CASE_INSENSITIVE).matcher(html);
        if (head.find()) {
            html = html.substring(0, head.end()) + shimTag + html.substring(head.end());
        }
        else html = shimTag + html;
        return response(200, "OK", "text/html", "UTF-8", new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)), null);
    }

    private WebResourceResponse serveFile(File file, Map<String, String> requestHeaders) throws IOException {
        String mimeType = getMimeType(file.getName());
        long length = file.length();

        String range = null;
        if (requestHeaders != null) {
            for (Map.Entry<String, String> header : requestHeaders.entrySet()) {
                if (header.getKey().equalsIgnoreCase("Range")) range = header.getValue();
            }
        }

        if (range != null) {
            Matcher matcher = RANGE_RE.matcher(range.trim());
            if (matcher.matches() && length > 0) {
                long start, end;
                if (matcher.group(1).isEmpty()) {
                    long suffix = Long.parseLong(matcher.group(2));
                    start = Math.max(0, length - suffix);
                    end = length - 1;
                }
                else {
                    start = Long.parseLong(matcher.group(1));
                    end = matcher.group(2).isEmpty() ? length - 1 : Math.min(Long.parseLong(matcher.group(2)), length - 1);
                }

                if (start <= end && start < length) {
                    RandomAccessFile raf = new RandomAccessFile(file, "r");
                    raf.seek(start);
                    final long count = end - start + 1;
                    InputStream input = new RangeInputStream(raf, count);
                    Map<String, String> headers = new HashMap<>();
                    headers.put("Content-Range", "bytes " + start + "-" + end + "/" + length);
                    headers.put("Content-Length", String.valueOf(count));
                    return response(206, "Partial Content", mimeType, null, input, headers);
                }
            }
        }

        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Length", String.valueOf(length));
        headers.put("Accept-Ranges", "bytes");
        return response(200, "OK", mimeType, null, new FileInputStream(file), headers);
    }

    private WebResourceResponse serveAsset(String assetPath, String mimeType) {
        try {
            return response(200, "OK", mimeType, "UTF-8", context.getAssets().open(assetPath), null);
        }
        catch (IOException e) {
            return error(404, "Not Found");
        }
    }

    private static WebResourceResponse response(int status, String reason, String mimeType, String encoding, InputStream data, Map<String, String> extraHeaders) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Cache-Control", "no-cache");
        if (extraHeaders != null) headers.putAll(extraHeaders);
        return new WebResourceResponse(mimeType, encoding, status, reason, headers, data);
    }

    private static WebResourceResponse error(int status, String reason) {
        return response(status, reason, "text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]), null);
    }

    static String getMimeType(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ENGLISH) : "";
        String type = MIME_TYPES.get(ext);
        return type != null ? type : "application/octet-stream";
    }

    static byte[] readAll(InputStream input) throws IOException {
        try (InputStream in = input) {
            java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) output.write(buffer, 0, n);
            return output.toByteArray();
        }
    }

    /** reads at most count bytes from an already positioned file */
    private static class RangeInputStream extends InputStream {
        private final RandomAccessFile file;
        private long remaining;

        RangeInputStream(RandomAccessFile file, long count) {
            this.file = file;
            this.remaining = count;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = file.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (remaining <= 0) return -1;
            int n = file.read(buffer, offset, (int)Math.min(length, remaining));
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }
}
