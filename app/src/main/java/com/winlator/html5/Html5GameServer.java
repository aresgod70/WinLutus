package com.winlator.html5;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import com.winlator.core.FileUtils;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Serves a game's folder to the WebView under a made-up https origin, one per
 * game so their localStorage/IndexedDB stay apart. Files are read in place;
 * nothing is copied or changed on disk. A packed game is served from its zip,
 * with the folder behind it. The entry page gets our shim injected.
 */
class Html5GameServer {
    static final String SHIM_PATH = "/__winlator/shim.js";
    static final String RUFFLE_PLAYER_PATH = "/__winlator_ruffle_player.html";
    static final String RUFFLE_ASSET_PREFIX = "/__winlator/ruffle/";
    static final String RUFFLE_PROJECTOR_SWF_PATH = "/__winlator_projector.swf";
    private static final Pattern RANGE_RE = Pattern.compile("bytes=(\\d*)-(\\d*)");
    private static final Pattern HEAD_RE = Pattern.compile("<head(\\s[^>]*)?>", Pattern.CASE_INSENSITIVE);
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
            {"html", "text/html"}, {"htm", "text/html"}, {"js", "text/javascript"}, {"mjs", "text/javascript"}, {"cjs", "text/javascript"},
            {"json", "application/json"}, {"css", "text/css"}, {"txt", "text/plain"}, {"xml", "text/xml"},
            {"csv", "text/csv"}, {"png", "image/png"}, {"jpg", "image/jpeg"}, {"jpeg", "image/jpeg"},
            {"gif", "image/gif"}, {"webp", "image/webp"}, {"avif", "image/avif"}, {"bmp", "image/bmp"}, {"svg", "image/svg+xml"},
            {"ico", "image/x-icon"}, {"ogg", "audio/ogg"}, {"oga", "audio/ogg"}, {"m4a", "audio/mp4"},
            {"mp3", "audio/mpeg"}, {"wav", "audio/wav"}, {"opus", "audio/ogg"}, {"flac", "audio/flac"}, {"aac", "audio/aac"},
            {"mp4", "video/mp4"}, {"webm", "video/webm"}, {"ogv", "video/ogg"}, {"woff", "font/woff"}, {"woff2", "font/woff2"},
            {"ttf", "font/ttf"}, {"otf", "font/otf"}, {"ttc", "font/collection"},
            {"wasm", "application/wasm"}, {"swf", "application/x-shockwave-flash"}
        };
        for (String[] type : types) MIME_TYPES.put(type[0], type[1]);
    }

    private final Context context;
    private final Html5Game game;
    private final String host;
    private final File rootDir;
    private final Html5Archive archive;
    private final File extractDir;
    private final Consumer<String> logger;
    private final String shimUrl;
    private final long[] projectorSwfRange;
    /** "build/" when the game's own server makes that folder the site root, else "" */
    private final String webRoot;

    Html5GameServer(Context context, Html5Game game, Consumer<String> logger) {
        this.context = context;
        this.game = game;
        this.host = game.id + ".game.winlator";
        this.rootDir = Html5FileBridge.canonical(game.gameDir);
        this.archive = game.getArchive();
        this.extractDir = getExtractDir();
        this.logger = logger;
        if (game.engine == Html5Engine.FLASH && game.entry.toLowerCase(Locale.ENGLISH).endsWith(".exe")) {
            this.projectorSwfRange = Html5GameScanner.findFlashProjectorSwf(new File(rootDir, game.entry));
        }
        else {
            this.projectorSwfRange = null;
        }
        // the shim runs an Electron game's main script (including Electron-packaged TyranoScript);
        // it learns which script from its url
        String main = (game.engine == Html5Engine.ELECTRON || game.engine == Html5Engine.TYRANOSCRIPT) ? readElectronMain() : null;
        // RPG Maker games packaged with Electron: their main script's preload
        // sets things up the game checks for (window.isElectron, mainModule)
        if (main == null && (game.engine == Html5Engine.RPGMAKER_MV || game.engine == Html5Engine.RPGMAKER_MZ)) {
            main = readElectronMain();
            if (main != null && !requiresElectron(main)) main = null;
        }
        this.webRoot = main != null ? findWebRoot(main) : "";
        if (main != null) this.shimUrl = SHIM_PATH + "?electron=" + Uri.encode(main, "/");
        else if (game.engine == Html5Engine.WEB) this.shimUrl = SHIM_PATH + "?node=0";
        else this.shimUrl = SHIM_PATH;
    }

    private String readElectronMain() {
        try {
            byte[] data = null;
            Html5Archive.Entry entry = archive != null ? archive.getEntry("package.json") : null;
            if (entry != null) data = archive.read(entry);
            else {
                File file = new File(game.gameDir, "package.json");
                if (file.isFile()) data = readAll(new FileInputStream(file));
            }
            if (data == null) return null;
            String text = new String(data, StandardCharsets.UTF_8);
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            String main = new org.json.JSONObject(text).optString("main", "index.js").replace('\\', '/');
            while (main.startsWith("./") || main.startsWith("/")) main = main.substring(main.startsWith("./") ? 2 : 1);
            if (main.isEmpty()) main = "index.js";
            // NW.js games point package.json "main" at an .html page, not an Electron JS script
            if (!main.matches("(?i).*\\.[cm]?js")) return null;
            boolean exists = archive != null ? archive.getEntry(main) != null : new File(game.gameDir, main).isFile();
            return exists ? main : null;
        }
        catch (Exception e) {
            logger.accept("package.json: " + e);
            return null;
        }
    }

    private boolean requiresElectron(String main) {
        try {
            byte[] data;
            Html5Archive.Entry entry = archive != null ? archive.getEntry(main) : null;
            if (entry != null) data = archive.read(entry);
            else {
                File file = new File(game.gameDir, main);
                if (!file.isFile()) return false;
                data = readAll(new FileInputStream(file));
            }
            return Html5GameScanner.REQUIRE_ELECTRON.matcher(new String(data, StandardCharsets.UTF_8)).find();
        }
        catch (IOException e) {
            return false;
        }
    }

    private static final Pattern PROTOCOL_HANDLER = Pattern.compile(
        "protocol\\.(handle|register(File|Buffer|Stream|String)Protocol)\\s*\\(");

    /**
     * Electron games that serve their page with electron-serve (app://-/), or
     * with their own handler for a scheme (protocol.handle("app", ...) that
     * serves the app/ folder for app://game/index.html), see the page's folder
     * as the site root: the page asks for /_app/... and its router expects the
     * address "/". Serve that folder at "/" the same way.
     */
    private String findWebRoot(String main) {
        int slash = game.entry.lastIndexOf('/');
        if (slash <= 0) return "";
        // the handler is often in a file the main script requires
        // (services/app-protocol.cjs), so follow its local requires
        java.util.ArrayDeque<String> pending = new java.util.ArrayDeque<>();
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        pending.add(main);
        while (!pending.isEmpty() && seen.size() < 40) {
            String name = pending.poll();
            if (!seen.add(name)) continue;
            String script = readGameText(name);
            if (script == null) continue;
            if (script.contains("electron-serve") || PROTOCOL_HANDLER.matcher(script).find()) {
                return game.entry.substring(0, slash + 1);
            }
            int dir = name.lastIndexOf('/');
            Matcher m = LOCAL_REQUIRE.matcher(script);
            while (m.find()) {
                String target = normalizeGamePath((dir >= 0 ? name.substring(0, dir + 1) : "") + m.group(1));
                if (target == null) continue;
                if (target.matches("(?i).*\\.[cm]?js")) pending.add(target);
                else { pending.add(target + ".js"); pending.add(target + ".cjs"); }
            }
        }
        return "";
    }

    private static final Pattern LOCAL_REQUIRE = Pattern.compile("require\\(\\s*[\"'](\\.{1,2}/[^\"'\\s]+)[\"']\\s*\\)");

    private static String normalizeGamePath(String path) {
        java.util.ArrayList<String> parts = new java.util.ArrayList<>();
        for (String part : path.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                if (parts.isEmpty()) return null;
                parts.remove(parts.size() - 1);
            }
            else parts.add(part);
        }
        return parts.isEmpty() ? null : String.join("/", parts);
    }

    private String readGameText(String name) {
        try {
            byte[] data;
            Html5Archive.Entry entry = archive != null ? archive.getEntry(name) : null;
            if (entry != null) data = archive.read(entry);
            else {
                File file = new File(game.gameDir, name);
                if (!file.isFile() || file.length() > 4 * 1024 * 1024) return null;
                data = readAll(new FileInputStream(file));
            }
            return new String(data, StandardCharsets.UTF_8);
        }
        catch (IOException e) {
            return null;
        }
    }

    private boolean gameFileExists(String path) {
        if (archive != null && findArchiveEntry(path) != null) return true;
        File file = Html5FileBridge.resolve(rootDir, path);
        return file != null && file.isFile();
    }

    String getEntryUrl() {
        if (game.engine == Html5Engine.FLASH) {
            return "https://" + host + RUFFLE_PLAYER_PATH;
        }
        if (!webRoot.isEmpty()) return "https://" + host + "/";
        String url = "https://" + host + "/" + Uri.encode(game.entry, "/");
        if (game.engine == Html5Engine.RPGMAKER_MV) {
            String mode = "canvas".equals(game.renderer) ? "canvas" : "webgl";
            url += (url.contains("?") ? "&" : "?") + mode;
        }
        return url;
    }

    boolean isGameUrl(Uri url) {
        return host.equals(url.getHost());
    }

    WebResourceResponse handle(WebResourceRequest request) {
        Uri url = request.getUrl();
        if (!isGameUrl(url)) return null;

        String path = decodePath(url.getEncodedPath());
        if (path == null || path.isEmpty() || path.equals("/")) path = "/" + game.entry;
        else if (!webRoot.isEmpty() && !path.startsWith("/__winlator") && !path.startsWith("/" + webRoot)) {
            String rooted = "/" + webRoot + path.substring(1);
            if (gameFileExists(rooted)) path = rooted;
        }

        if (path.equals(SHIM_PATH)) return serveAsset("html5/shim.js", "text/javascript");
        if (game.engine == Html5Engine.FLASH) {
            if (path.equals(RUFFLE_PLAYER_PATH)) return serveRufflePlayer();
            if (path.startsWith(RUFFLE_ASSET_PREFIX)) {
                String assetName = path.substring(RUFFLE_ASSET_PREFIX.length());
                if (assetName.isEmpty() || assetName.contains("/") || assetName.contains("\\") || assetName.contains("..")) {
                    return error(404, "Not Found");
                }
                return serveAsset("ruffle/" + assetName, getMimeType(assetName));
            }
            if (path.equals(RUFFLE_PROJECTOR_SWF_PATH) && projectorSwfRange != null) {
                return serveProjectorSwf();
            }
        }

        if (archive != null) {
            Html5Archive.Entry entry = findArchiveEntry(path);
            if (entry != null) {
                try {
                    if (isHtml(path)) return serveHtml(path, archive.read(entry));
                    if (isRpgMakerCore(path)) return serveRpgMakerCore(archive.read(entry));
                    return serveArchiveEntry(entry, request.getRequestHeaders());
                }
                catch (IOException e) {
                    logger.accept("read error: " + path + ": " + e);
                    return error(500, "Internal Error");
                }
            }
        }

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
            if (isHtml(path)) return serveHtml(path, readAll(new FileInputStream(file)));
            if (isRpgMakerCore(path)) return serveRpgMakerCore(readAll(new FileInputStream(file)));
            if (game.engine == Html5Engine.FLASH) {
                WebResourceResponse transcoded = serveFlashShiftJisText(file, request.getRequestHeaders());
                if (transcoded != null) return transcoded;
            }
            return serveFile(file, request.getRequestHeaders());
        }
        catch (IOException e) {
            logger.accept("read error: " + path + ": " + e);
            return error(500, "Internal Error");
        }
    }

    private boolean isRpgMakerCore(String path) {
        String lower = path.toLowerCase(Locale.ENGLISH);
        return lower.endsWith("/js/rpg_core.js") || lower.endsWith("/js/rmmz_core.js");
    }

    /**
     * These games are Windows (NW.js) builds, where Utils.isMobileDevice() is
     * false. In a WebView it turns true, and mobile-only code paths start:
     * plugins such as UCHU_MobileOperation load touch button images the PC
     * build never shipped and stop the game with "Image was Not Found", and
     * MV switches audio to .m4a. Keep the desktop behaviour the game was
     * built and tested with; touch input still works on the canvas.
     */
    private WebResourceResponse serveRpgMakerCore(byte[] data) {
        String patch = "\n;(function(){try{if(typeof Utils!=='undefined'){" +
            "Utils.isMobileDevice=function(){return false;};" +
            "Utils.isMobileSafari=function(){return false;};" +
            "Utils.isAndroidChrome=function(){return false;};}" +
            // RPG Maker MV/MZ's TouchInput._onTouchStart calls event.preventDefault() whenever
            // the touch coordinates fall inside the canvas, even if the touch hit an interactive
            // HTML DOM overlay (e.g. DomMenu, custom HTML title/menu/desktop UIs) sitting above
            // the canvas. That preventDefault() cancels synthetic mouse/click events on touchscreens.
            // Let touches on non-canvas DOM elements pass through so DOM click/drag handlers work.
            "if(typeof TouchInput!=='undefined'&&typeof TouchInput._onTouchStart==='function'){" +
            "var _origTouchStart=TouchInput._onTouchStart;" +
            "TouchInput._onTouchStart=function(event){" +
            "var t=event&&event.target;" +
            "var tag=t&&t.tagName?t.tagName.toUpperCase():'';" +
            "if(tag&&tag!=='CANVAS'&&tag!=='BODY'&&tag!=='HTML'&&tag!=='VIDEO')return;" +
            "return _origTouchStart.call(this,event);};}}catch(e){}})();\n";
        byte[] extra = patch.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[data.length + extra.length];
        System.arraycopy(data, 0, out, 0, data.length);
        System.arraycopy(extra, 0, out, data.length, extra.length);
        return response(200, "OK", "text/javascript", null, new ByteArrayInputStream(out), null);
    }

    /**
     * Japanese Flash (AS2) games often set System.useCodepage = true and load
     * external Shift-JIS (.dat/.txt/.xml) scenario files via LoadVars/XML.
     * Ruffle ignores System.useCodepage and decodes LoadVars/XML strictly as
     * UTF-8, which breaks Shift-JIS text and can leave games on a black screen.
     * Safely transcode non-binary, non-UTF-8 Shift-JIS text files to UTF-8.
     */
    private WebResourceResponse serveFlashShiftJisText(File file, Map<String, String> requestHeaders) throws IOException {
        long length = file.length();
        if (length <= 0 || length > 4 * 1024 * 1024) return null;
        if (parseRange(requestHeaders, length) != null) return null;

        String name = file.getName();
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ENGLISH) : "";
        if (!ext.equals("dat") && !ext.equals("txt") && !ext.equals("xml") &&
            !ext.equals("csv") && !ext.equals("ini") && !ext.equals("cfg") &&
            !ext.equals("tsv") && !ext.equals("log")) {
            return null;
        }

        byte[] raw = readAll(new FileInputStream(file));
        boolean hasHighByte = false;
        for (byte b : raw) {
            int v = b & 0xFF;
            if (v == 0 || (v < 0x20 && v != '\t' && v != '\r' && v != '\n' && v != 0x1A)) {
                return null; // binary file
            }
            if (v >= 0x80) hasHighByte = true;
        }
        if (!hasHighByte) return null; // pure ASCII

        try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw));
            return null; // already valid UTF-8
        }
        catch (Exception ignored) {}

        try {
            Charset sjis = Charset.isSupported("MS932") ? Charset.forName("MS932") : Charset.forName("Shift_JIS");
            CharBuffer decoded = sjis.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw));
            byte[] utf8 = decoded.toString().getBytes(StandardCharsets.UTF_8);
            Map<String, String> headers = new HashMap<>();
            headers.put("Content-Length", String.valueOf(utf8.length));
            return response(200, "OK", getMimeType(name), "UTF-8", new ByteArrayInputStream(utf8), headers);
        }
        catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Decodes %XX escapes in a URL path. Like NW.js file URLs, a '%' that
     * doesn't start a valid escape stays as it is: a game can ask for a file
     * named "a%(9).png" without encoding it, and Uri.getPath() would turn
     * that into a replacement character.
     */
    static String decodePath(String encoded) {
        if (encoded == null || encoded.indexOf('%') < 0) return encoded;
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(encoded.length());
        StringBuilder result = new StringBuilder(encoded.length());
        int length = encoded.length();
        for (int i = 0; i < length; ) {
            char c = encoded.charAt(i);
            if (c == '%' && i + 2 < length
                    && Character.digit(encoded.charAt(i + 1), 16) >= 0 && Character.digit(encoded.charAt(i + 2), 16) >= 0) {
                bytes.write(Integer.parseInt(encoded.substring(i + 1, i + 3), 16));
                i += 3;
                continue;
            }
            if (bytes.size() > 0) {
                result.append(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                bytes.reset();
            }
            result.append(c);
            i++;
        }
        if (bytes.size() > 0) result.append(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        return result.toString();
    }

    private static boolean isHtml(String path) {
        String lower = path.toLowerCase(Locale.ENGLISH);
        return lower.endsWith(".html") || lower.endsWith(".htm");
    }

    private Html5Archive.Entry findArchiveEntry(String path) {
        Html5Archive.Entry entry = archive.getEntry(path);
        if (entry != null) return entry;
        String name = path.substring(path.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        if (dot < 0) return null;
        String other = ALTERNATE_EXTENSIONS.get(name.substring(dot + 1).toLowerCase(Locale.ENGLISH));
        return other != null ? archive.getEntry(path.substring(0, path.length() - name.length() + dot + 1) + other) : null;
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

    /**
     * Pages get the shim: the entry page, and any other full document, such as
     * a game page a loader page opens in an iframe. Html fragments the game
     * loads into its page (no <head>) are left as they are.
     */
    private WebResourceResponse serveHtml(String path, byte[] data) {
        String html = new String(data, StandardCharsets.UTF_8);
        String shimTag = "<script src=\"" + shimUrl + "\"></script>";
        Matcher head = HEAD_RE.matcher(html);
        if (head.find()) {
            html = html.substring(0, head.end()) + shimTag + html.substring(head.end());
        }
        else if (path.equals("/" + game.entry)) html = shimTag + html;
        else return response(200, "OK", "text/html", "UTF-8", new ByteArrayInputStream(data), null);
        return response(200, "OK", "text/html", "UTF-8", new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)), null);
    }

    private WebResourceResponse serveFile(File file, Map<String, String> requestHeaders) throws IOException {
        String mimeType = getMimeType(file.getName());
        long length = file.length();

        long[] range = parseRange(requestHeaders, length);
        if (range != null) {
            // WebView skips to the start of the range itself; give it the
            // file from byte 0, ending where the range ends
            InputStream input = new RangeInputStream(new RandomAccessFile(file, "r"), range[1] + 1);
            long count = range[1] - range[0] + 1;
            Map<String, String> headers = new HashMap<>();
            headers.put("Content-Range", "bytes " + range[0] + "-" + range[1] + "/" + length);
            headers.put("Content-Length", String.valueOf(count));
            return response(206, "Partial Content", mimeType, null, input, headers);
        }

        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Length", String.valueOf(length));
        headers.put("Accept-Ranges", "bytes");
        return response(200, "OK", mimeType, null, new FileInputStream(file), headers);
    }

    /** compressed entries from this size on are unpacked to a file once, so seeking stays fast */
    private static final long EXTRACT_SIZE = 4L * 1024 * 1024;
    private final ConcurrentHashMap<String, Object> extractLocks = new ConcurrentHashMap<>();

    /** the game's unpacked big files; other games' are removed */
    private File getExtractDir() {
        File parent = new File(context.getCacheDir(), "html5_zip");
        File[] others = parent.listFiles();
        if (others != null) {
            for (File other : others) {
                if (!other.getName().equals(game.id)) FileUtils.delete(other);
            }
        }
        return new File(parent, game.id);
    }

    /**
     * A big compressed file (video, music) as a file in the cache: WebView reads
     * ranges from the start, and inflating from the start for each one is slow.
     * Null when it can't be unpacked (then it is served from the zip).
     */
    File extractEntry(Html5Archive.Entry entry) {
        Object lock = extractLocks.computeIfAbsent(entry.name, (key) -> new Object());
        synchronized (lock) {
            File target = new File(extractDir, entry.name);
            if (target.isFile() && target.length() == entry.size && target.lastModified() == entry.time) return target;
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return null;
            File temp = new File(target.getPath() + ".part");
            try (InputStream input = archive.openStream(entry); FileOutputStream output = new FileOutputStream(temp)) {
                byte[] buffer = new byte[256 * 1024];
                int n;
                while ((n = input.read(buffer)) > 0) output.write(buffer, 0, n);
            }
            catch (IOException e) {
                temp.delete();
                logger.accept("unpack error: " + entry.name + ": " + e);
                return null;
            }
            if (temp.length() != entry.size || !temp.renameTo(target)) {
                temp.delete();
                return null;
            }
            target.setLastModified(entry.time);
            return target;
        }
    }

    private WebResourceResponse serveArchiveEntry(Html5Archive.Entry entry, Map<String, String> requestHeaders) throws IOException {
        if (entry.isCompressed() && entry.size >= EXTRACT_SIZE) {
            File file = extractEntry(entry);
            if (file != null) return serveFile(file, requestHeaders);
        }
        String mimeType = getMimeType(entry.name);
        long length = entry.size;
        long[] range = parseRange(requestHeaders, length);
        if (range != null) {
            // as in serveFile: WebView skips to the start of the range itself
            InputStream input = new LimitedInputStream(archive.openStream(entry), range[1] + 1);
            long count = range[1] - range[0] + 1;
            Map<String, String> headers = new HashMap<>();
            headers.put("Content-Range", "bytes " + range[0] + "-" + range[1] + "/" + length);
            headers.put("Content-Length", String.valueOf(count));
            return response(206, "Partial Content", mimeType, null, input, headers);
        }

        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Length", String.valueOf(length));
        headers.put("Accept-Ranges", "bytes");
        return response(200, "OK", mimeType, null, archive.openStream(entry), headers);
    }

    /** the first and last byte a Range header asks for, or null for the whole file */
    private static long[] parseRange(Map<String, String> requestHeaders, long length) {
        String range = null;
        if (requestHeaders != null) {
            for (Map.Entry<String, String> header : requestHeaders.entrySet()) {
                if (header.getKey().equalsIgnoreCase("Range")) range = header.getValue();
            }
        }
        if (range == null || length <= 0) return null;

        Matcher matcher = RANGE_RE.matcher(range.trim());
        if (!matcher.matches()) return null;
        long start, end;
        if (matcher.group(1).isEmpty()) {
            if (matcher.group(2).isEmpty()) return null;
            start = Math.max(0, length - Long.parseLong(matcher.group(2)));
            end = length - 1;
        }
        else {
            start = Long.parseLong(matcher.group(1));
            end = matcher.group(2).isEmpty() ? length - 1 : Math.min(Long.parseLong(matcher.group(2)), length - 1);
        }
        return start <= end && start < length ? new long[]{start, end} : null;
    }

    private WebResourceResponse serveRufflePlayer() {
        String swfUrl = projectorSwfRange != null
            ? RUFFLE_PROJECTOR_SWF_PATH
            : "/" + Uri.encode(game.entry, "/");
        int lastSlash = swfUrl.lastIndexOf('/');
        String baseUrl = lastSlash >= 0 ? swfUrl.substring(0, lastSlash + 1) : "/";
        String renderer = "canvas".equals(game.renderer) ? "canvas" : "wgpu-webgl";
        String scaleMode = game.stretch ? "exactFit" : "showAll";
        String letterbox = game.stretch ? "off" : "on";

        JSONObject config = new JSONObject();
        try {
            config.put("publicPath", RUFFLE_ASSET_PREFIX);
            config.put("autoplay", "on");
            config.put("unmuteOverlay", "hidden");
            config.put("splashScreen", false);
            config.put("contextMenu", "off");
            config.put("preferredRenderer", renderer);
            config.put("scale", scaleMode);
            config.put("forceScale", true);
            config.put("salign", "");
            config.put("forceAlign", true);
            config.put("letterbox", letterbox);
            config.put("quality", "high");
            config.put("allowScriptAccess", true);
            config.put("wmode", "opaque");
            config.put("backgroundColor", "#000000");
            // Render Flash device fonts (_sans, _serif, CJK) via Android WebView's Canvas2D
            // so all system Latin/CJK glyphs render natively without overriding Ruffle's defaults.
            config.put("deviceFontRenderer", "canvas");
        }
        catch (Exception ignored) {}

        StringBuilder html = new StringBuilder();
        html.append("<!DOCTYPE html><html><head><meta charset=\"UTF-8\">");
        html.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no\">");
        html.append("<style>html,body,#stage{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:#000;touch-action:none;}");
        html.append("ruffle-player{display:block;width:100%;height:100%;}</style>");
        html.append("<script>window.RufflePlayer=window.RufflePlayer||{};window.RufflePlayer.config=")
            .append(config.toString()).append(";</script>");
        html.append("<script src=\"").append(RUFFLE_ASSET_PREFIX).append("ruffle.js\"></script>");
        html.append("</head><body><div id=\"stage\"></div><script>");
        html.append("(function(){");
        html.append("var player=null,swfUrl=").append(JSONObject.quote(swfUrl))
            .append(",baseUrl=").append(JSONObject.quote(baseUrl)).append(";");
        html.append("window.__winlatorStretch=function(on){");
        html.append("if(!player)return;");
        html.append("try{player.config=Object.assign({},player.config,{scale:on?'exactFit':'showAll',forceScale:true,salign:'',forceAlign:true,letterbox:on?'off':'on'});window.dispatchEvent(new Event('resize'));}catch(e){}");
        html.append("};");
        html.append("document.addEventListener('contextmenu',function(e){e.preventDefault();});");
        html.append("window.addEventListener('load',function(){");
        html.append("var ruffle=window.RufflePlayer&&window.RufflePlayer.newest();");
        html.append("if(!ruffle){console.error('Ruffle failed to initialize');return;}");
        html.append("player=ruffle.createPlayer();");
        html.append("player.style.width='100%';player.style.height='100%';");
        html.append("document.getElementById('stage').appendChild(player);");
        html.append("player.addEventListener('pointerdown',function(){try{player.focus();}catch(e){}});");
        html.append("player.load({url:swfUrl,base:baseUrl}).then(function(){try{player.focus();}catch(e){}},function(err){console.error('Ruffle load error:',err);});");
        html.append("});})();</script></body></html>");

        byte[] bytes = html.toString().getBytes(StandardCharsets.UTF_8);
        return response(200, "OK", "text/html", "UTF-8", new ByteArrayInputStream(bytes), null);
    }

    private WebResourceResponse serveProjectorSwf() {
        try {
            File exeFile = new File(rootDir, game.entry);
            RandomAccessFile raf = new RandomAccessFile(exeFile, "r");
            raf.seek(projectorSwfRange[0]);
            long length = projectorSwfRange[1];
            Map<String, String> headers = new HashMap<>();
            headers.put("Content-Length", String.valueOf(length));
            return response(200, "OK", "application/x-shockwave-flash", null, new RangeInputStream(raf, length), headers);
        }
        catch (IOException e) {
            logger.accept("projector swf error: " + e);
            return error(500, "Internal Error");
        }
    }

    private WebResourceResponse serveAsset(String assetPath, String mimeType) {
        try {
            String encoding = mimeType != null && (mimeType.startsWith("text/") || mimeType.equals("application/json")) ? "UTF-8" : null;
            return response(200, "OK", mimeType, encoding, context.getAssets().open(assetPath), null);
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

    /** passes on at most count bytes of another stream */
    private static class LimitedInputStream extends InputStream {
        private final InputStream input;
        private long remaining;

        LimitedInputStream(InputStream input, long count) {
            this.input = input;
            this.remaining = count;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = input.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (remaining <= 0) return -1;
            int n = input.read(buffer, offset, (int)Math.min(length, remaining));
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = 0;
            while (skipped < n && remaining > 0) {
                long count = input.skip(Math.min(n - skipped, remaining));
                if (count <= 0) break;
                skipped += count;
                remaining -= count;
            }
            return skipped;
        }

        @Override
        public int available() {
            return (int)Math.min(remaining, Integer.MAX_VALUE);
        }

        @Override
        public void close() throws IOException {
            input.close();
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
        public long skip(long n) throws IOException {
            long count = Math.min(n, remaining);
            if (count <= 0) return 0;
            file.seek(file.getFilePointer() + count);
            remaining -= count;
            return count;
        }

        @Override
        public int available() {
            return (int)Math.min(remaining, Integer.MAX_VALUE);
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }
}
