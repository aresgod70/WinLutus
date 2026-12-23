package com.winlator.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import androidx.preference.PreferenceManager;

import com.winlator.container.Shortcut;
import com.winlator.html5.Html5Game;
import com.winlator.krkr2.KrkrGame;
import com.winlator.mkxp.MkxpGame;
import com.winlator.runtime.ExternalRuntimeGame;
import com.winlator.win32.MSLink;
import com.winlator.win32.PEParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Loads card artwork for Native Games and Wine Shortcuts in strict priority order:
 *   1. User-selected custom cover ("Change Cover" in 3-dot menu)
 *   2. Cover.* image file in the game folder (Cover.png / Cover.jpg / Cover.jpeg / Cover.webp / Cover.bmp)
 *   3. 32-bit EXE icon
 *   4. Default icon_gamepad.png (handled by caller when null is returned)
 */
public final class NativeCoverArt {
    public static final String PREF_COVER_SCRAPER_URL = "cover_scraper_url";
    public static final String PREF_COVER_SCRAPER_API_KEY = "cover_scraper_api_key";
    private static final String KEYSTORE_ALIAS = "winlutus_cover_auth_key";
    private static final String ENC_PREFIX = "enc1:";
    private static final int MAX_COVER_DIM = 512;
    private static final int MAX_CUSTOM_COVER_DIM = 640;
    private static final int MAX_SCRAPED_BYTES = 10 * 1024 * 1024;
    private static final int SCRAPE_CONNECT_TIMEOUT_MS = 3000;
    private static final int SCRAPE_READ_TIMEOUT_MS = 5000;
    private static final Pattern TRAILING_GAME_ID =
        Pattern.compile("(?:^|[^A-Za-z0-9])((?:IG|RG|RJ|RA|VO|ST|IT|VJ|D_|d_|v|r|G|D)\\d+)$", Pattern.CASE_INSENSITIVE);

    public static final class Result {
        public final Bitmap bitmap;
        public final boolean isCover;

        public Result(Bitmap bitmap, boolean isCover) {
            this.bitmap = bitmap;
            this.isCover = isCover;
        }
    }

    private NativeCoverArt() {}

    private static File customCoverFile(File gamesDir, String id) {
        return new File(gamesDir, id + "_custom_cover.jpg");
    }

    private static File legacyAutoCoverFile(File gamesDir, String id) {
        return new File(gamesDir, id + "_cover.jpg");
    }

    private static File legacyNoCoverMarker(File gamesDir, String id) {
        return new File(gamesDir, id + "_nocover");
    }

    private static File scrapedCoverFile(File gamesDir, String id) {
        return new File(gamesDir, id + "_scraped_cover.jpg");
    }

    private static File scrapedMetaFile(File gamesDir, String id) {
        return new File(gamesDir, id + "_scraped_meta.txt");
    }

    public static boolean hasCustomCover(File gamesDir, String id) {
        return gamesDir != null && id != null && customCoverFile(gamesDir, id).isFile();
    }

    public static boolean saveCustomCover(Context context, File gamesDir, String id, Uri imageUri) {
        if (context == null || gamesDir == null || id == null || imageUri == null) return false;
        try {
            byte[] raw = readAllBytes(context, imageUri, 20 * 1024 * 1024);
            if (raw == null || raw.length == 0) return false;
            Bitmap bmp = decodeScaled(raw, MAX_CUSTOM_COVER_DIM);
            if (bmp == null) return false;
            File out = customCoverFile(gamesDir, id);
            boolean ok = writeJpeg(out, bmp, 90);
            bmp.recycle();
            return ok;
        }
        catch (Exception e) {
            return false;
        }
    }

    public static void clearCustomCover(File gamesDir, String id) {
        if (gamesDir == null || id == null) return;
        customCoverFile(gamesDir, id).delete();
    }

    public static void deleteCovers(File gamesDir, String id) {
        if (gamesDir == null || id == null) return;
        customCoverFile(gamesDir, id).delete();
        legacyAutoCoverFile(gamesDir, id).delete();
        legacyNoCoverMarker(gamesDir, id).delete();
        scrapedCoverFile(gamesDir, id).delete();
        scrapedMetaFile(gamesDir, id).delete();
    }

    public static Result loadForKrkr(Context context, KrkrGame game) {
        if (context == null || game == null) return null;
        File gamesDir = KrkrGame.getGamesDir(context);
        Result cover = loadCustomFolderOrScrapedCover(context, gamesDir, game.id, game.gameDir, game.name);
        if (cover != null) return cover;

        Bitmap icon = game.getIcon(context);
        return icon != null ? new Result(icon, false) : null;
    }

    public static Result loadForMkxp(Context context, MkxpGame game) {
        if (context == null || game == null) return null;
        File gamesDir = MkxpGame.getGamesDir(context);
        Result cover = loadCustomFolderOrScrapedCover(context, gamesDir, game.id, game.gameDir, game.name);
        if (cover != null) return cover;

        Bitmap icon = game.getIcon(context);
        return icon != null ? new Result(icon, false) : null;
    }

    public static Result loadForHtml5(Context context, Html5Game game) {
        if (context == null || game == null) return null;
        File gamesDir = Html5Game.getGamesDir(context);
        Result cover = loadCustomFolderOrScrapedCover(context, gamesDir, game.id, game.gameDir, game.name);
        if (cover != null) return cover;

        Bitmap icon = game.getIcon(context);
        return icon != null ? new Result(icon, false) : null;
    }

    public static Result loadForExternal(Context context, ExternalRuntimeGame game) {
        if (context == null || game == null) return null;
        File gamesDir = ExternalRuntimeGame.getGamesDir(context);
        Result cover = loadCustomFolderOrScrapedCover(context, gamesDir, game.id, game.gameDir, game.name);
        if (cover != null) return cover;

        Bitmap icon = game.getIcon(context);
        return icon != null ? new Result(icon, false) : null;
    }

    public static File getShortcutCoversDir(Context context) {
        File dir = new File(context.getFilesDir(), "shortcut_covers");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    public static String getShortcutCoverId(Shortcut shortcut) {
        String key = shortcut != null && shortcut.file != null ? shortcut.file.getAbsolutePath() : "";
        return String.format(Locale.ENGLISH, "sc_%08x_%d", key.hashCode(), key.length());
    }

    public static Result loadForShortcut(Context context, Shortcut shortcut) {
        if (context == null || shortcut == null || shortcut.file == null || shortcut.file.isDirectory()) return null;
        File coversDir = getShortcutCoversDir(context);
        String id = getShortcutCoverId(shortcut);
        File exeFile = resolveShortcutExe(shortcut);
        File gameDir = exeFile != null ? exeFile.getParentFile() : null;

        Result cover = loadCustomFolderOrScrapedCover(context, coversDir, id, gameDir, shortcut.name);
        if (cover != null) return cover;

        Bitmap exeIcon = extractExeIconFromFolder(gameDir, exeFile);
        if (exeIcon != null) return new Result(exeIcon, false);

        Bitmap icon = shortcut.getIcon();
        return icon != null ? new Result(icon, false) : null;
    }

    /**
     * Extracts an icon from preferredExe first, then falls back to other candidate .exe files
     * in gameDir (and parent folder if gameDir is www/data/bin).
     */
    public static Bitmap extractExeIconFromFolder(File gameDir, File preferredExe) {
        HashSet<String> tried = new HashSet<>();
        Bitmap bmp = tryExtractFromExe(preferredExe, tried);
        if (bmp != null) return bmp;

        bmp = tryExtractFromDir(gameDir, tried);
        if (bmp != null) return bmp;

        if (gameDir != null) {
            String dirLower = gameDir.getName().toLowerCase(Locale.ENGLISH);
            if (dirLower.equals("www") || dirLower.equals("data") || dirLower.equals("bin")) {
                bmp = tryExtractFromDir(gameDir.getParentFile(), tried);
                if (bmp != null) return bmp;
            }
        }
        return null;
    }

    private static Bitmap tryExtractFromExe(File exe, HashSet<String> tried) {
        if (exe == null || !exe.isFile()) return null;
        if (!exe.getName().toLowerCase(Locale.ENGLISH).endsWith(".exe")) return null;
        String key;
        try { key = exe.getCanonicalPath(); }
        catch (Exception e) { key = exe.getAbsolutePath(); }
        if (!tried.add(key)) return null;
        try {
            return PEParser.extractIcon(exe);
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    private static Bitmap tryExtractFromDir(File dir, HashSet<String> tried) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] files = dir.listFiles((d, name) -> {
            String lower = name.toLowerCase(Locale.ENGLISH);
            return lower.endsWith(".exe")
                && !lower.startsWith("unins")
                && !lower.startsWith("setup")
                && !lower.startsWith("crash")
                && !lower.startsWith("config")
                && !lower.startsWith("krkrconf")
                && !lower.startsWith("notification_helper")
                && !lower.startsWith("nwjc")
                && !lower.startsWith("payload")
                && !lower.startsWith("unitycrashhandler")
                && !lower.startsWith("vc_redist")
                && !lower.startsWith("dxsetup");
        });
        if (files == null || files.length == 0) return null;

        final String folderLower = dir.getName().toLowerCase(Locale.ENGLISH);
        ArrayList<File> sorted = new ArrayList<>(files.length);
        for (File f : files) if (f.isFile()) sorted.add(f);
        sorted.sort((a, b) -> {
            int pa = exePriority(a, folderLower);
            int pb = exePriority(b, folderLower);
            if (pa != pb) return Integer.compare(pb, pa);
            return Long.compare(b.length(), a.length());
        });

        for (File exe : sorted) {
            Bitmap bmp = tryExtractFromExe(exe, tried);
            if (bmp != null) return bmp;
        }
        return null;
    }

    private static int exePriority(File exe, String folderLower) {
        String base = exe.getName().toLowerCase(Locale.ENGLISH);
        if (base.endsWith(".exe")) base = base.substring(0, base.length() - 4);
        if (base.equals("game")) return 2;
        if (base.equals(folderLower)) return 1;
        return 0;
    }

    public enum ScrapeStatus {
        DOWNLOADED,
        SKIPPED,
        NOT_FOUND,
        ERROR
    }

    public static String getConfiguredScraperUrl(Context context) {
        if (context == null) return "";
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        String url = prefs.getString(PREF_COVER_SCRAPER_URL, "");
        return url != null ? url.trim() : "";
    }

    public static boolean hasConfiguredScraperApiKey(Context context) {
        return !getConfiguredScraperApiKey(context).isEmpty();
    }

    public static String getConfiguredScraperApiKey(Context context) {
        if (context == null) return "";
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        String stored = prefs.getString(PREF_COVER_SCRAPER_API_KEY, "");
        if (stored == null || stored.isEmpty()) return "";
        if (!stored.startsWith(ENC_PREFIX)) return stored.trim();
        try {
            SecretKey key = getOrCreateKeystoreKey(false);
            if (key == null) return "";
            byte[] combined = Base64.decode(stored.substring(ENC_PREFIX.length()), Base64.NO_WRAP);
            if (combined.length <= 12) return "";
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, combined, 0, 12));
            byte[] plain = cipher.doFinal(combined, 12, combined.length - 12);
            return new String(plain, StandardCharsets.UTF_8).trim();
        }
        catch (Exception ignored) {
            return "";
        }
    }

    public static String encryptScraperApiKey(String plain) {
        if (plain == null || plain.trim().isEmpty()) return "";
        try {
            SecretKey key = getOrCreateKeystoreKey(true);
            if (key == null) return "";
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(plain.trim().getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ct, 0, combined, iv.length, ct.length);
            return ENC_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP);
        }
        catch (Exception ignored) {
            return "";
        }
    }

    private static SecretKey getOrCreateKeystoreKey(boolean createIfMissing) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        SecretKey existing = (SecretKey) ks.getKey(KEYSTORE_ALIAS, null);
        if (existing != null || !createIfMissing) return existing;
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());
        return kg.generateKey();
    }

    public static ScrapeStatus scrapeForKrkr(Context context, KrkrGame game) {
        if (context == null || game == null) return ScrapeStatus.SKIPPED;
        return scrapeRemoteCover(context, KrkrGame.getGamesDir(context), game.id, game.gameDir, game.name);
    }

    public static ScrapeStatus scrapeForMkxp(Context context, MkxpGame game) {
        if (context == null || game == null) return ScrapeStatus.SKIPPED;
        return scrapeRemoteCover(context, MkxpGame.getGamesDir(context), game.id, game.gameDir, game.name);
    }

    public static ScrapeStatus scrapeForHtml5(Context context, Html5Game game) {
        if (context == null || game == null) return ScrapeStatus.SKIPPED;
        return scrapeRemoteCover(context, Html5Game.getGamesDir(context), game.id, game.gameDir, game.name);
    }

    public static ScrapeStatus scrapeForExternal(Context context, ExternalRuntimeGame game) {
        if (context == null || game == null) return ScrapeStatus.SKIPPED;
        return scrapeRemoteCover(context, ExternalRuntimeGame.getGamesDir(context), game.id, game.gameDir, game.name);
    }

    public static ScrapeStatus scrapeForShortcut(Context context, Shortcut shortcut) {
        if (context == null || shortcut == null || shortcut.file == null || shortcut.file.isDirectory()) {
            return ScrapeStatus.SKIPPED;
        }
        File coversDir = getShortcutCoversDir(context);
        String id = getShortcutCoverId(shortcut);
        File exeFile = resolveShortcutExe(shortcut);
        File gameDir = exeFile != null ? exeFile.getParentFile() : null;
        return scrapeRemoteCover(context, coversDir, id, gameDir, shortcut.name);
    }

    private static Result loadCustomFolderOrScrapedCover(Context context, File cacheDir, String id, File gameDir, String fallbackName) {
        File custom = customCoverFile(cacheDir, id);
        if (custom.isFile()) {
            Bitmap bmp = BitmapFactory.decodeFile(custom.getPath());
            if (bmp != null) return new Result(bmp, true);
        }

        File folderCover = findFolderCoverFile(gameDir);
        if (folderCover != null) {
            Bitmap bmp = decodeCoverFile(folderCover);
            if (bmp != null) return new Result(bmp, true);
        }

        // Only read already-synced covers from local cache; network scraping runs only on "Sync Covers".
        File cachedImg = scrapedCoverFile(cacheDir, id);
        if (cachedImg.isFile()) {
            Bitmap bmp = BitmapFactory.decodeFile(cachedImg.getPath());
            if (bmp != null) return new Result(bmp, true);
        }
        return null;
    }

    private static ScrapeStatus scrapeRemoteCover(Context context, File cacheDir, String id, File gameDir, String fallbackName) {
        if (context == null || cacheDir == null || id == null) return ScrapeStatus.SKIPPED;
        if (customCoverFile(cacheDir, id).isFile() || findFolderCoverFile(gameDir) != null) {
            return ScrapeStatus.SKIPPED;
        }

        String baseUrl = getConfiguredScraperUrl(context);
        if (baseUrl.isEmpty()) return ScrapeStatus.SKIPPED;

        String gameId = extractGameId(gameDir, fallbackName);
        if (gameId == null) return ScrapeStatus.SKIPPED;

        String fullUrl = buildScraperUrl(baseUrl, gameId);
        if (fullUrl == null) return ScrapeStatus.SKIPPED;

        ArrayList<String> candidateUrls = new ArrayList<>(2);
        candidateUrls.add(fullUrl);
        String altId = alternateCaseGameId(gameId);
        if (altId != null) {
            String altUrl = buildScraperUrl(baseUrl, altId);
            if (altUrl != null && !altUrl.equals(fullUrl)) candidateUrls.add(altUrl);
        }

        File cachedImg = scrapedCoverFile(cacheDir, id);
        File metaFile = scrapedMetaFile(cacheDir, id);
        String meta = metaFile.isFile() ? FileUtils.readString(metaFile) : null;
        if (meta != null && cachedImg.isFile()) {
            String trimmedMeta = meta.trim();
            for (String candidate : candidateUrls) {
                if (trimmedMeta.equals("OK\n" + candidate)) return ScrapeStatus.SKIPPED;
            }
        }

        String apiKey = getConfiguredScraperApiKey(context);
        boolean hasAuth = !apiKey.isEmpty();

        ScrapeStatus lastStatus = ScrapeStatus.NOT_FOUND;
        for (String targetUrl : candidateUrls) {
            lastStatus = downloadRemoteCover(targetUrl, apiKey, hasAuth, cachedImg, metaFile);
            if (lastStatus == ScrapeStatus.DOWNLOADED || lastStatus == ScrapeStatus.ERROR) {
                return lastStatus;
            }
        }
        return lastStatus;
    }

    private static String alternateCaseGameId(String gameId) {
        if (gameId == null || gameId.isEmpty()) return null;
        String upper = gameId.toUpperCase(Locale.ENGLISH);
        if (!upper.equals(gameId)) return upper;
        String lower = gameId.toLowerCase(Locale.ENGLISH);
        return !lower.equals(gameId) ? lower : null;
    }

    private static ScrapeStatus downloadRemoteCover(String fullUrl, String apiKey, boolean hasAuth, File cachedImg, File metaFile) {
        if (hasAuth) {
            // Never transmit API keys over plaintext HTTP.
            if (!fullUrl.toLowerCase(Locale.ENGLISH).startsWith("https://")) {
                return ScrapeStatus.ERROR;
            }
        }

        HttpURLConnection conn = null;
        try {
            URL currentUrl = new URL(fullUrl);
            int code = -1;
            for (int redirects = 0; redirects < 4; redirects++) {
                conn = (HttpURLConnection) currentUrl.openConnection();
                conn.setInstanceFollowRedirects(!hasAuth);
                conn.setConnectTimeout(SCRAPE_CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(SCRAPE_READ_TIMEOUT_MS);
                conn.setRequestProperty("User-Agent", "WinLutus/1.0");
                if (hasAuth) {
                    conn.setRequestProperty("X-API-Key", apiKey);
                }
                code = conn.getResponseCode();
                if (hasAuth && (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == 307 || code == 308)) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (location == null || location.isEmpty()) return ScrapeStatus.ERROR;
                    URL nextUrl = new URL(currentUrl, location);
                    // Only follow same-host HTTPS redirects when sending credentials.
                    if (!"https".equalsIgnoreCase(nextUrl.getProtocol())
                            || !currentUrl.getHost().equalsIgnoreCase(nextUrl.getHost())) {
                        return ScrapeStatus.ERROR;
                    }
                    currentUrl = nextUrl;
                    continue;
                }
                break;
            }
            if (code == HttpURLConnection.HTTP_OK && conn != null) {
                byte[] raw = readStreamBytes(conn.getInputStream(), MAX_SCRAPED_BYTES);
                if (raw != null && raw.length > 0) {
                    Bitmap bmp = decodeScaled(raw, MAX_COVER_DIM);
                    if (bmp != null) {
                        boolean saved = writeJpeg(cachedImg, bmp, 90);
                        bmp.recycle();
                        if (saved) {
                            FileUtils.writeString(metaFile, "OK\n" + fullUrl);
                            return ScrapeStatus.DOWNLOADED;
                        }
                    }
                }
                return ScrapeStatus.ERROR;
            }
            else if (code == HttpURLConnection.HTTP_NOT_FOUND || code == HttpURLConnection.HTTP_GONE) {
                return ScrapeStatus.NOT_FOUND;
            }
            return ScrapeStatus.ERROR;
        }
        catch (Exception ignored) {
            return ScrapeStatus.ERROR;
        }
        finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static String extractGameId(File gameDir, String fallbackName) {
        if (gameDir != null) {
            String matched = matchTrailingGameId(gameDir.getName());
            if (matched != null) return matched;

            File parent = gameDir.getParentFile();
            if (parent != null) {
                matched = matchTrailingGameId(parent.getName());
                if (matched != null) return matched;
            }
        }
        return matchTrailingGameId(fallbackName);
    }

    private static String matchTrailingGameId(String rawName) {
        if (rawName == null) return null;
        String s = rawName.trim();
        if (s.isEmpty()) return null;
        String lower = s.toLowerCase(Locale.ENGLISH);
        if (lower.endsWith(".zip") || lower.endsWith(".exe") || lower.endsWith(".lnk")) {
            s = s.substring(0, s.length() - 4).trim();
        }
        while (!s.isEmpty() && (s.endsWith("]") || s.endsWith(")") || s.endsWith("】") || s.endsWith("）"))) {
            s = s.substring(0, s.length() - 1).trim();
        }
        Matcher m = TRAILING_GAME_ID.matcher(s);
        return m.find() ? m.group(1) : null;
    }

    private static String buildScraperUrl(String baseUrl, String gameId) {
        String lower = baseUrl.toLowerCase(Locale.ENGLISH);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null;
        String encodedId = Uri.encode(gameId);
        if (baseUrl.contains("{id}")) {
            return baseUrl.replace("{id}", encodedId);
        }
        String normalized = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        return normalized + encodedId + ".jpg";
    }

    private static byte[] readStreamBytes(InputStream is, int maxBytes) throws IOException {
        if (is == null) return null;
        try (InputStream in = is) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) return null;
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** Looks for Cover.png / Cover.jpg / Cover.jpeg / Cover.webp / Cover.bmp (case-insensitive) in gameDir. */
    private static File findFolderCoverFile(File gameDir) {
        if (gameDir == null || !gameDir.isDirectory()) return null;
        File[] files = gameDir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            if (!f.isFile()) continue;
            String lower = f.getName().toLowerCase(Locale.ENGLISH);
            if (lower.equals("cover.png") || lower.equals("cover.jpg") ||
                lower.equals("cover.jpeg") || lower.equals("cover.webp") ||
                lower.equals("cover.bmp")) {
                return f;
            }
        }
        return null;
    }

    private static File resolveShortcutExe(Shortcut shortcut) {
        if (shortcut == null || shortcut.path == null || shortcut.path.isEmpty() || shortcut.container == null) return null;
        try {
            String unixPath = WineUtils.dosToUnixPath(shortcut.path, shortcut.container);
            if ((unixPath == null || unixPath.isEmpty()) && shortcut.path.startsWith("/")) {
                unixPath = shortcut.path;
            }
            if (unixPath != null && !unixPath.isEmpty()) {
                File f = new File(unixPath);
                if (unixPath.toLowerCase(Locale.ENGLISH).endsWith(".lnk") && f.isFile()) {
                    MSLink.LinkInfo linkInfo = MSLink.extractLinkInfo(f);
                    if (linkInfo != null && linkInfo.targetPath != null && !linkInfo.targetPath.isEmpty()) {
                        String targetUnix = WineUtils.dosToUnixPath(linkInfo.getProgramPath(), shortcut.container);
                        if (targetUnix != null && !targetUnix.isEmpty()) {
                            File target = new File(targetUnix);
                            if (target.exists()) return target;
                        }
                    }
                }
                if (f.exists()) return f;
            }
        }
        catch (Exception ignored) {}
        return null;
    }

    private static Bitmap decodeCoverFile(File file) {
        if (file == null || !file.isFile()) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_COVER_DIM);
        Bitmap raw = BitmapFactory.decodeFile(file.getPath(), opts);
        return downscaleIfNeeded(raw, MAX_COVER_DIM);
    }

    private static Bitmap decodeScaled(byte[] data, int maxDim) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, maxDim);
        Bitmap raw = BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        return downscaleIfNeeded(raw, maxDim);
    }

    private static int computeSampleSize(int w, int h, int maxDim) {
        int sample = 1;
        while ((w / (sample * 2)) >= maxDim && (h / (sample * 2)) >= maxDim) {
            sample *= 2;
        }
        return sample;
    }

    private static Bitmap downscaleIfNeeded(Bitmap src, int maxDim) {
        if (src == null) return null;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= maxDim && h <= maxDim) return src;
        float scale = Math.min((float) maxDim / w, (float) maxDim / h);
        int nw = Math.max(1, Math.round(w * scale));
        int nh = Math.max(1, Math.round(h * scale));
        Bitmap scaled = Bitmap.createScaledBitmap(src, nw, nh, true);
        if (scaled != src) src.recycle();
        return scaled;
    }

    private static boolean writeJpeg(File file, Bitmap bmp, int quality) {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            return bmp.compress(Bitmap.CompressFormat.JPEG, quality, fos);
        }
        catch (IOException e) {
            return false;
        }
    }

    private static byte[] readAllBytes(Context context, Uri uri, int maxBytes) throws IOException {
        try (InputStream is = context.getContentResolver().openInputStream(uri)) {
            if (is == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int total = 0;
            int n;
            while ((n = is.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) return null;
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
}
