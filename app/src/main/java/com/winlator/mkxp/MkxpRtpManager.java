package com.winlator.mkxp;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontStyle;
import android.graphics.fonts.SystemFonts;
import android.os.Build;
import android.os.Environment;
import android.os.LocaleList;
import android.system.Os;

import androidx.preference.PreferenceManager;

import com.winlator.core.DefaultVersion;
import com.winlator.core.FileUtils;
import com.winlator.core.GeneralComponents;
import com.winlator.core.TarCompressorUtils;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Manages shared RTP folders (RPG Maker XP / VX / VX Ace), Ruby 3.1 stdlib
 * extraction, compat.rb installation, system CJK font symlinks, and Winlator's
 * SoundFont resolution for mkxp-z.
 */
public class MkxpRtpManager {
    public static final String PREF_RTP_XP = "mkxp_rtp_xp";
    public static final String PREF_RTP_VX = "mkxp_rtp_vx";
    public static final String PREF_RTP_VX_ACE = "mkxp_rtp_vxace";

    private static final String RUBY_VERSION = "3.1.0";
    private static final String RUBY_MARKER = ".extracted_v1";

    public static String getPrefKey(MkxpEngine engine) {
        switch (engine) {
            case RPG_MAKER_XP: return PREF_RTP_XP;
            case RPG_MAKER_VX: return PREF_RTP_VX;
            case RPG_MAKER_VX_ACE:
            default:
                return PREF_RTP_VX_ACE;
        }
    }

    public static String getPrefKey(int rgssVersion) {
        return getPrefKey(MkxpEngine.fromRgssVersion(rgssVersion));
    }

    public static String getRtpPath(Context context, MkxpEngine engine) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        String saved = prefs.getString(getPrefKey(engine), "");
        return saved != null ? saved.trim() : "";
    }

    public static void setRtpPath(Context context, MkxpEngine engine, String path) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        prefs.edit().putString(getPrefKey(engine), path != null ? path.trim() : "").apply();
    }

    public static File getExternalRtpRootDir() {
        File ext = Environment.getExternalStorageDirectory();
        File preferred = new File(ext, "Winlutus/RTP");
        if (preferred.isDirectory()) return preferred;
        File alt = new File(ext, "WinLutus/RTP");
        if (alt.isDirectory()) return alt;
        return preferred;
    }

    /** Creates <ExternalStorage>/Winlutus/RTP if storage is writable so users can drop RPG Maker RTP folders there. */
    public static File ensureExternalRtpDir() {
        File dir = getExternalRtpRootDir();
        try {
            if (!dir.isDirectory()) dir.mkdirs();
        }
        catch (Exception ignored) {}
        return dir;
    }

    private static String[] getAutoDetectFolderNames(MkxpEngine engine) {
        switch (engine) {
            case RPG_MAKER_XP:
                return new String[]{"RPGXP", "XP", "RPG Maker XP", "RPGXP_RTP", "Standard"};
            case RPG_MAKER_VX:
                return new String[]{"RPGVX", "VX", "RPG Maker VX", "RPGVX_RTP"};
            case RPG_MAKER_VX_ACE:
            default:
                return new String[]{"RPGVXACE", "RPGVXAce", "VXAce", "VX Ace", "RPG Maker VX Ace", "RPGVXAce_RTP"};
        }
    }

    private static boolean hasRtpAssetSubdir(File dir) {
        if (dir == null || !dir.isDirectory()) return false;
        File[] children = dir.listFiles();
        if (children == null) return false;
        for (File child : children) {
            if (child.isDirectory()) {
                String name = child.getName();
                if (name.equalsIgnoreCase("Graphics") || name.equalsIgnoreCase("Audio")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Resolves an RTP folder to the directory directly containing Graphics/ or Audio/.
     * Handles both direct layouts (RPGXP/Graphics) and nested layouts (RPGXP/app/Graphics).
     */
    public static File resolveRtpContentDir(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        if (hasRtpAssetSubdir(dir)) return dir;

        File[] children = dir.listFiles();
        if (children == null) return null;
        for (File child : children) {
            if (child.isDirectory() && child.getName().equalsIgnoreCase("app") && hasRtpAssetSubdir(child)) {
                return child;
            }
        }
        for (File child : children) {
            if (child.isDirectory() && hasRtpAssetSubdir(child)) {
                return child;
            }
        }
        return null;
    }

    /** Auto-detects an RTP content directory under <ExternalStorage>/Winlutus/RTP for the given RPG Maker version. */
    public static File findAutoDetectedRtpDir(MkxpEngine engine) {
        if (engine == null) return null;
        File rtpRoot = getExternalRtpRootDir();
        if (!rtpRoot.isDirectory()) return null;

        File[] entries = rtpRoot.listFiles();
        if (entries == null) return null;

        for (String candidateName : getAutoDetectFolderNames(engine)) {
            for (File entry : entries) {
                if (entry.isDirectory() && entry.getName().equalsIgnoreCase(candidateName)) {
                    File resolved = resolveRtpContentDir(entry);
                    if (resolved != null) return resolved;
                }
            }
        }
        return null;
    }

    public static List<String> getRtpDirsForVersion(Context context, int rgssVersion) {
        List<String> dirs = new ArrayList<>();
        MkxpEngine engine = MkxpEngine.fromRgssVersion(rgssVersion);
        String configured = getRtpPath(context, engine);
        if (!configured.isEmpty()) {
            File dir = new File(configured);
            if (dir.isDirectory()) {
                File resolved = resolveRtpContentDir(dir);
                dirs.add((resolved != null ? resolved : dir).getAbsolutePath());
            }
        }

        File autoDetected = findAutoDetectedRtpDir(engine);
        if (autoDetected != null) {
            String path = autoDetected.getAbsolutePath();
            if (!dirs.contains(path)) dirs.add(path);
        }

        String sub;
        if (rgssVersion == 1) sub = "xp";
        else if (rgssVersion == 2) sub = "vx";
        else sub = "vxace";

        File defaultDir = new File(new File(context.getFilesDir(), "mkxp_rtp"), sub);
        if (defaultDir.isDirectory()) {
            File resolved = resolveRtpContentDir(defaultDir);
            String path = (resolved != null ? resolved : defaultDir).getAbsolutePath();
            if (!dirs.contains(path)) dirs.add(path);
        }
        return dirs;
    }

    public static File getMkxpRootDir(Context context) {
        File dir = new File(context.getFilesDir(), "mkxp");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    public static File getRubyStdlibDir(Context context) {
        return new File(new File(getMkxpRootDir(context), "ruby"), RUBY_VERSION);
    }

    public static File getCompatScriptFile(Context context) {
        return new File(getMkxpRootDir(context), "compat.rb");
    }

    public static File getSysFontsRtpDir(Context context) {
        return new File(getMkxpRootDir(context), "sysfonts");
    }

    /** Ensures Ruby 3.1 stdlib, compat.rb, and system font links are ready on disk. */
    public static void ensureRuntimeAssets(Context context) {
        ensureRubyStdlib(context);
        ensureCompatScript(context);
        ensureSysFonts(context);
    }

    private static void ensureRubyStdlib(Context context) {
        File rubyBase = new File(getMkxpRootDir(context), "ruby");
        File stdlibDir = new File(rubyBase, RUBY_VERSION);
        File marker = new File(stdlibDir, RUBY_MARKER);
        if (marker.isFile()) return;

        if (stdlibDir.isDirectory()) FileUtils.delete(stdlibDir);
        rubyBase.mkdirs();
        if (TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, context, "mkxp_ruby.tzst", rubyBase)) {
            if (stdlibDir.isDirectory()) {
                FileUtils.writeString(marker, "ok\n");
            }
        }
    }

    private static void ensureCompatScript(Context context) {
        File target = getCompatScriptFile(context);
        FileUtils.copy(context, "mkxp/compat.rb", target);
    }

    /**
     * Symlinks Android's CJK and fallback system fonts into <filesDir>/mkxp/sysfonts/Fonts/
     * so mkxp-z's PhysFS font scanner discovers them and fontSub can map Windows font names.
     *
     * Note: mkxp-z's FileSystem::initFontSets only enumerates .ttf and .otf files, ignoring .ttc.
     * FreeType/SDL_ttf opens .ttc collections regardless of filename, so .ttc fonts are symlinked
     * with a .ttf extension.
     */
    private static void ensureSysFonts(Context context) {
        File fontsDir = new File(getSysFontsRtpDir(context), "Fonts");
        if (!fontsDir.isDirectory()) fontsDir.mkdirs();

        // Remove stale .ttc symlinks created by earlier versions (ignored by mkxp-z).
        File[] existing = fontsDir.listFiles();
        if (existing != null) {
            for (File f : existing) {
                if (f.getName().toLowerCase(Locale.ENGLISH).endsWith(".ttc")) {
                    f.delete();
                }
            }
        }

        List<File> cjkFonts = discoverSystemCjkFonts();
        List<File> toLink = new ArrayList<>(cjkFonts);

        // Also link secondary serif/Latin system fonts when available.
        for (String extra : new String[]{
            "/system/fonts/NotoSerifCJK-Regular.ttc",
            "/system/fonts/Roboto-Regular.ttf"
        }) {
            File f = new File(extra);
            if (f.isFile() && !toLink.contains(f)) {
                toLink.add(f);
            }
        }

        // If no system CJK font was found on this ROM, borrow fonts (only font files, not assets)
        // from configured VX Ace / VX RTP folders so RPG Maker XP games still have CJK glyphs.
        if (cjkFonts.isEmpty()) {
            for (int rtpVer : new int[]{3, 2}) {
                for (String rtpDir : getRtpDirsForVersion(context, rtpVer)) {
                    for (File fontFile : findFontFiles(new File(rtpDir))) {
                        if (!toLink.contains(fontFile)) {
                            toLink.add(fontFile);
                        }
                    }
                }
            }
        }

        for (File src : toLink) {
            if (!src.isFile()) continue;
            String linkName = src.getName();
            if (linkName.toLowerCase(Locale.ENGLISH).endsWith(".ttc")) {
                linkName = linkName.substring(0, linkName.length() - 4) + ".ttf";
            }
            File link = new File(fontsDir, linkName);
            if (link.exists()) continue;
            try {
                Os.symlink(src.getAbsolutePath(), link.getAbsolutePath());
            }
            catch (Exception e) {
                FileUtils.symlink(src.getAbsolutePath(), link.getAbsolutePath());
            }
        }
    }

    /** Returns the primary readable system CJK font file on this device, or null. */
    public static File findPrimarySystemCjkFontFile() {
        List<File> fonts = discoverSystemCjkFonts();
        return fonts.isEmpty() ? null : fonts.get(0);
    }

    /**
     * Discovers readable system CJK font files across standard AOSP paths and Android 10+'s
     * SystemFonts API (covering OEM ROMs like Samsung, Xiaomi, Huawei, Oppo/Vivo, etc.).
     */
    private static List<File> discoverSystemCjkFonts() {
        Map<String, File> found = new LinkedHashMap<>();
        String[] staticCandidates = {
            "/system/fonts/NotoSansCJK-Regular.ttc",
            "/product/fonts/NotoSansCJK-Regular.ttc",
            "/system_ext/fonts/NotoSansCJK-Regular.ttc",
            "/system/fonts/NotoSansJP-Regular.otf",
            "/system/fonts/NotoSansSC-Regular.otf",
            "/system/fonts/DroidSansFallback.ttf"
        };
        for (String path : staticCandidates) {
            File f = new File(path);
            if (f.isFile() && f.canRead()) {
                found.put(f.getAbsolutePath(), f);
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                List<Map.Entry<Integer, File>> scored = new ArrayList<>();
                for (Font font : SystemFonts.getAvailableFonts()) {
                    File f = font.getFile();
                    if (f == null || !f.isFile() || !f.canRead()) continue;
                    if (found.containsKey(f.getAbsolutePath())) continue;

                    String name = f.getName().toLowerCase(Locale.ENGLISH);
                    if (!(name.endsWith(".ttf") || name.endsWith(".otf") || name.endsWith(".ttc"))) continue;
                    if (name.contains("emoji") || name.contains("symbol") || name.contains("color")) continue;

                    FontStyle style = font.getStyle();
                    if (style.getSlant() != FontStyle.FONT_SLANT_UPRIGHT) continue;
                    int weight = style.getWeight();
                    if (weight < 300 || weight > 500) continue;

                    int score = scoreSystemCjkFont(name, font.getLocaleList(), weight);
                    if (score > 0) {
                        scored.add(new AbstractMap.SimpleEntry<>(score, f));
                    }
                }
                Collections.sort(scored, (a, b) -> Integer.compare(b.getKey(), a.getKey()));
                int added = 0;
                for (Map.Entry<Integer, File> entry : scored) {
                    File f = entry.getValue();
                    if (!found.containsKey(f.getAbsolutePath())) {
                        found.put(f.getAbsolutePath(), f);
                        if (++added >= 2) break;
                    }
                }
            }
            catch (Throwable ignored) {}
        }

        return new ArrayList<>(found.values());
    }

    private static int scoreSystemCjkFont(String lowerFileName, LocaleList locales, int weight) {
        int score = 0;
        if (locales != null && !locales.isEmpty()) {
            for (int i = 0; i < locales.size(); i++) {
                String lang = locales.get(i).getLanguage();
                if ("ja".equalsIgnoreCase(lang)) {
                    score = Math.max(score, 100);
                }
                else if ("zh".equalsIgnoreCase(lang)) {
                    score = Math.max(score, 90);
                }
                else if ("ko".equalsIgnoreCase(lang)) {
                    score = Math.max(score, 80);
                }
            }
        }
        if (score == 0) {
            if (lowerFileName.contains("cjk") || lowerFileName.contains("hans") || lowerFileName.contains("hant")
                    || lowerFileName.contains("fallback") || lowerFileName.contains("misans")
                    || lowerFileName.contains("harmonyos") || lowerFileName.contains("gothic")) {
                score = 60;
            }
        }
        if (score == 0) return 0;

        if (lowerFileName.contains("cjk")) score += 20;
        if (lowerFileName.contains("regular")) score += 10;
        if (weight == 400) score += 10;
        if (lowerFileName.contains("serif")) score -= 25;
        if (lowerFileName.contains("bold") || lowerFileName.contains("thin") || lowerFileName.contains("light")) score -= 20;
        return score;
    }

    /**
     * Returns the real face-0 font family name of the primary CJK font available to mkxp-z:
     * 1) system CJK font (discovered across AOSP + OEM paths via SystemFonts),
     * 2) CJK font from the game's configured RTP dirs,
     * 3) any CJK/RTP font already linked into sysfonts/Fonts/ (e.g. borrowed from VX Ace/VX RTP).
     */
    public static String getPrimaryCjkFontFamily(Context context, List<String> rtpDirs) {
        for (File f : discoverSystemCjkFonts()) {
            String family = readFontFamilyName(f);
            if (family != null && !family.isEmpty()) {
                return family;
            }
        }

        String rtpFamily = findPreferredFontFamily(rtpDirs);
        if (rtpFamily != null) return rtpFamily;

        if (context != null) {
            Set<String> sysFamilies = collectFontFamilies(getSysFontsRtpDir(context));
            for (String preferred : new String[]{"VL Gothic", "VL PGothic", "UmePlus Gothic"}) {
                for (String fam : sysFamilies) {
                    if (fam.equalsIgnoreCase(preferred)) return fam;
                }
            }
            for (String fam : sysFamilies) {
                if (!fam.equalsIgnoreCase("Roboto")) return fam;
            }
        }
        return null;
    }

    private static String findPreferredFontFamily(List<String> dirs) {
        if (dirs == null) return null;
        for (String dir : dirs) {
            Set<String> families = collectFontFamilies(new File(dir));
            for (String preferred : new String[]{"VL Gothic", "VL PGothic", "UmePlus Gothic"}) {
                for (String fam : families) {
                    if (fam.equalsIgnoreCase(preferred)) return fam;
                }
            }
            if (!families.isEmpty()) {
                return families.iterator().next();
            }
        }
        return null;
    }

    private static List<File> findFontFiles(File rootDir) {
        List<File> result = new ArrayList<>();
        if (rootDir == null || !rootDir.isDirectory()) return result;
        File[] children = rootDir.listFiles();
        if (children == null) return result;
        for (File child : children) {
            if (child.isDirectory() && child.getName().equalsIgnoreCase("Fonts")) {
                File[] fonts = child.listFiles();
                if (fonts == null) continue;
                for (File f : fonts) {
                    if (!f.isFile()) continue;
                    String low = f.getName().toLowerCase(Locale.ENGLISH);
                    if (low.endsWith(".ttf") || low.endsWith(".otf")) {
                        result.add(f);
                    }
                }
            }
        }
        return result;
    }

    /** Scans a game or RTP root directory's Fonts/ folder for TTF/OTF family names. */
    public static Set<String> collectFontFamilies(File rootDir) {
        Set<String> families = new LinkedHashSet<>();
        for (File f : findFontFiles(rootDir)) {
            String fam = readFontFamilyName(f);
            if (fam != null && !fam.isEmpty()) {
                families.add(fam);
            }
        }
        return families;
    }

    /**
     * Reads the face-0 OpenType/TrueType/TTC Font Family Name (nameID 1) matching FreeType's
     * TTF_FontFaceFamilyName().
     */
    public static String readFontFamilyName(File fontFile) {
        if (fontFile == null || !fontFile.isFile()) return null;
        try (RandomAccessFile raf = new RandomAccessFile(fontFile, "r")) {
            long fileLen = raf.length();
            if (fileLen < 12) return null;

            int tag = raf.readInt();
            if (tag == 0x74746366) { // "ttcf" TrueType/OpenType Collection
                raf.skipBytes(4); // majorVersion, minorVersion
                int numFonts = raf.readInt();
                if (numFonts <= 0) return null;
                long face0Offset = raf.readInt() & 0xFFFFFFFFL;
                if (face0Offset + 12 > fileLen) return null;
                raf.seek(face0Offset);
                tag = raf.readInt();
            }

            if (tag != 0x00010000 && tag != 0x4F54544F && tag != 0x74727565) {
                return null;
            }

            int numTables = raf.readUnsignedShort();
            raf.skipBytes(6); // searchRange, entrySelector, rangeShift

            long nameOffset = -1;
            long nameLength = 0;
            for (int i = 0; i < numTables; i++) {
                if (raf.getFilePointer() + 16 > fileLen) break;
                int tableTag = raf.readInt();
                raf.skipBytes(4); // checkSum
                long offset = raf.readInt() & 0xFFFFFFFFL;
                long length = raf.readInt() & 0xFFFFFFFFL;
                if (tableTag == 0x6E616D65) { // "name"
                    nameOffset = offset;
                    nameLength = length;
                    break;
                }
            }
            if (nameOffset < 0 || nameOffset + 6 > fileLen) return null;

            raf.seek(nameOffset);
            raf.readUnsignedShort(); // format
            int count = raf.readUnsignedShort();
            int stringStorageOffset = raf.readUnsignedShort();

            int bestPriority = -1;
            int bestPlatform = -1;
            int bestLength = 0;
            int bestStrOffset = 0;

            for (int i = 0; i < count; i++) {
                if (raf.getFilePointer() + 12 > fileLen) break;
                int platformId = raf.readUnsignedShort();
                int encodingId = raf.readUnsignedShort();
                int languageId = raf.readUnsignedShort();
                int nameId = raf.readUnsignedShort();
                int length = raf.readUnsignedShort();
                int offset = raf.readUnsignedShort();

                if ((nameId != 1 && nameId != 16) || length <= 0 || length > 512) continue;

                int priority = -1;
                if (platformId == 3 && (encodingId == 1 || encodingId == 10)) {
                    priority = (languageId == 0x0409) ? 4 : 3;
                }
                else if (platformId == 1 && encodingId == 0) {
                    priority = (languageId == 0) ? 2 : 1;
                }
                else if (platformId == 0) {
                    priority = 2;
                }
                if (priority > 0 && nameId == 16) {
                    priority += 10;
                }

                if (priority > bestPriority) {
                    bestPriority = priority;
                    bestPlatform = platformId;
                    bestLength = length;
                    bestStrOffset = offset;
                }
            }

            if (bestPriority < 0) return null;
            long pos = nameOffset + stringStorageOffset + bestStrOffset;
            if (pos + bestLength > fileLen || pos > nameOffset + nameLength) return null;

            raf.seek(pos);
            byte[] buf = new byte[bestLength];
            raf.readFully(buf);
            String family = (bestPlatform == 3 || bestPlatform == 0)
                    ? new String(buf, StandardCharsets.UTF_16BE)
                    : new String(buf, StandardCharsets.ISO_8859_1);
            family = family.trim();
            return family.isEmpty() ? null : family;
        }
        catch (Exception e) {
            return null;
        }
    }

    /**
     * Resolves Winlator's selected MIDI SoundFont (.sf2) to an accessible file path
     * for mkxp-z's FluidSynth loader, caching built-in asset soundfonts under
     * <filesDir>/mkxp/soundfont/winlator.sf2.
     */
    public static File resolveSoundFont(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        String soundfont = prefs.getString("soundfont", DefaultVersion.SOUNDFONT);
        if (soundfont == null || soundfont.isEmpty()) return null;

        if (!GeneralComponents.isBuiltinComponent(GeneralComponents.Type.SOUNDFONT, soundfont)) {
            File userSf2 = new File(GeneralComponents.getComponentDir(GeneralComponents.Type.SOUNDFONT, context), soundfont + ".sf2");
            if (userSf2.isFile() && userSf2.length() > 0) return userSf2;
        }

        File sfDir = new File(getMkxpRootDir(context), "soundfont");
        File destination = new File(sfDir, "winlator.sf2");
        File nameFile = new File(sfDir, "winlator.sf2.name");
        String installed = nameFile.isFile() ? FileUtils.readString(nameFile) : null;

        if (!destination.isFile() || destination.length() == 0 || installed == null || !soundfont.equals(installed.trim())) {
            if (!sfDir.isDirectory()) sfDir.mkdirs();
            File tmp = new File(sfDir, "winlator.sf2.tmp");
            tmp.delete();

            if (GeneralComponents.isBuiltinComponent(GeneralComponents.Type.SOUNDFONT, soundfont)) {
                FileUtils.copy(context, "soundfont/" + soundfont + ".sf2", tmp);
            }
            else {
                File source = new File(GeneralComponents.getComponentDir(GeneralComponents.Type.SOUNDFONT, context), soundfont + ".sf2");
                if (source.isFile()) FileUtils.copy(source, tmp);
            }

            if (!tmp.isFile() || tmp.length() == 0 || !tmp.renameTo(destination)) {
                tmp.delete();
                return destination.isFile() ? destination : null;
            }
            FileUtils.writeString(nameFile, soundfont);
        }
        return destination.isFile() ? destination : null;
    }
}
