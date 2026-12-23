package com.winlator.html5;

import com.winlator.core.FileUtils;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds games the HTML5 runtime can run: RPG Maker MV/MZ, TyranoScript and
 * other NW.js games whose package.json points at an html page, Electron
 * games (resources/app.asar), and Adobe Flash (.swf / Flash Projector .exe)
 * games run via Ruffle. The game may be loose in its folder or packed
 * in a zip (package.nw, or a zip appended to the game's .exe).
 */
public class Html5GameScanner {
    private static final int MAX_DEPTH = 2;
    private static final long MIN_PACKED_EXE_SIZE = 1024 * 1024;
    /** "x://" for any scheme but app (cleanPath), file and http(s) */
    private static final Pattern CUSTOM_SCHEME = Pattern.compile("^(?!(?:app|file|https?):)[a-z][a-z0-9+.-]*://", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTML_LITERAL = Pattern.compile("['\"`]([^'\"`\\r\\n]+\\.html?)['\"`]", Pattern.CASE_INSENSITIVE);
    static final Pattern REQUIRE_ELECTRON = Pattern.compile("require\\(\\s*['\"]electron['\"]\\s*\\)|from\\s+['\"]electron['\"]");
    private static final Set<String> FLASH_ENTRY_NAMES = new HashSet<>(Arrays.asList(
        "index.swf", "main.swf", "game.swf", "start.swf", "loader.swf", "preloader.swf", "play.swf", "title.swf"
    ));
    private static final Set<String> SKIP_SCAN_DIRS = new HashSet<>(Arrays.asList(
        "docs", "doc", "manual", "help", "readme", "licenses", "license",
        "extracted", "node_modules", "__macosx", "locales", "swiftshader", "save", "saves"
    ));
    private static final String[] DOC_HTML_PREFIXES = {
        "readme", "credits", "credit", "license", "manual", "changelog", "changes",
        "history", "help", "notice", "about", "eula", "faq", "guide", "instruction", "howto"
    };
    private static final String[] PLAIN_HTML_SUBDIRS = {
        "", "www/", "html/", "web/", "game/", "app/", "dist/", "public/", "build/"
    };

    public static class Candidate {
        public final File gameDir;
        /** zip holding the game, relative to gameDir; null when the files are loose */
        public final String archive;
        public final String entry;
        public final Html5Engine engine;
        public final String name;
        public final String icon;
        public final boolean alreadyAdded;

        Candidate(File gameDir, String archive, String entry, Html5Engine engine, String name, String icon, boolean alreadyAdded) {
            this.gameDir = gameDir;
            this.archive = archive;
            this.entry = entry;
            this.engine = engine;
            this.name = name;
            this.icon = icon;
            this.alreadyAdded = alreadyAdded;
        }
    }

    /** the files of a game: its folder, or the zip it is packed in */
    private interface Tree {
        boolean isFile(String path);
        String readText(String path);
    }

    private static class FolderTree implements Tree {
        private final File dir;

        FolderTree(File dir) {
            this.dir = dir;
        }

        @Override
        public boolean isFile(String path) {
            return new File(dir, path).isFile();
        }

        @Override
        public String readText(String path) {
            File file = new File(dir, path);
            if (!file.isFile() || file.length() > 4 * 1024 * 1024) return null;
            return FileUtils.readString(file);
        }
    }

    private static class ArchiveTree implements Tree {
        private final Html5Archive archive;

        ArchiveTree(Html5Archive archive) {
            this.archive = archive;
        }

        @Override
        public boolean isFile(String path) {
            return archive.getEntry(path) != null;
        }

        @Override
        public String readText(String path) {
            Html5Archive.Entry entry = archive.getEntry(path);
            if (entry == null || entry.size > 4 * 1024 * 1024) return null;
            try {
                return new String(archive.read(entry), StandardCharsets.UTF_8);
            }
            catch (Exception e) {
                return null;
            }
        }
    }

    /** @param existing keys of games already added (see Html5Game.getKey), to flag duplicates */
    public static List<Candidate> scan(File root, Set<String> existing) {
        List<Candidate> results = new ArrayList<>();
        scan(root, 0, existing, results);
        results.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        return results;
    }

    private static void scan(File dir, int depth, Set<String> existing, List<Candidate> results) {
        // Leave RPG Maker XP/VX/Ace and KiriKiri2 folders to their dedicated native scanners.
        if (looksLikeRgssFolder(dir) || looksLikeKrkrFolder(dir)) return;

        // Check structured HTML5/NW.js/Electron/RPG Maker MV & MZ engines first.
        Candidate candidate = detectWebOrPacked(dir, existing);
        if (candidate != null) {
            results.add(candidate);
            return;
        }

        // Games packed in plain .zip files in this folder.
        results.addAll(detectZips(dir, existing));

        // Check Flash (.swf / Flash Projector .exe).
        List<Candidate> flashCandidates = detectFlash(dir, depth, existing);
        if (!flashCandidates.isEmpty()) {
            results.addAll(flashCandidates);
            // If this folder holds loose standalone .swf files at scan root, still recurse into subfolders
            if (!(depth == 0 && flashCandidates.size() > 1)) return;
        }

        // Check plain local HTML5 games (index.html + folder/files, or standalone playable .html).
        List<Candidate> plainHtml = detectPlainHtml(dir, depth, existing);
        if (!plainHtml.isEmpty()) {
            results.addAll(plainHtml);
            if (!(depth == 0 && plainHtml.size() > 1)) return;
        }

        if (depth >= MAX_DEPTH) return;

        File[] subDirs = dir.listFiles(File::isDirectory);
        if (subDirs == null) return;
        Arrays.sort(subDirs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File subDir : subDirs) {
            String name = subDir.getName();
            if (name.startsWith(".") || SKIP_SCAN_DIRS.contains(name.toLowerCase(Locale.ENGLISH))) continue;
            scan(subDir, depth + 1, existing, results);
        }
    }

    public static Candidate detect(File dir, Set<String> existing) {
        if (looksLikeRgssFolder(dir)) return null;
        Candidate candidate = detectWebOrPacked(dir, existing);
        if (candidate != null) return candidate;
        List<Candidate> flash = detectFlash(dir, 1, existing);
        if (!flash.isEmpty()) return flash.get(0);
        List<Candidate> plainHtml = detectPlainHtml(dir, 1, existing);
        return plainHtml.isEmpty() ? null : plainHtml.get(0);
    }

    private static Candidate detectWebOrPacked(File dir, Set<String> existing) {
        Candidate candidate = detect(dir, null, new FolderTree(dir), existing);
        if (candidate != null) return candidate;

        // NW.js with its app unpacked: a package.nw (or app.nw) folder next to the exe
        for (String name : new String[]{"package.nw", "app.nw"}) {
            File unpacked = new File(dir, name);
            if (!unpacked.isDirectory() || !new File(unpacked, "package.json").isFile()) continue;
            candidate = detect(unpacked, null, new FolderTree(unpacked), existing, dir.getName());
            if (candidate != null) return candidate;
        }

        // Electron with its app unpacked: resources/app instead of resources/app.asar
        File app = new File(dir, "resources/app");
        if (new File(app, "package.json").isFile()) {
            candidate = detect(app, null, new FolderTree(app), existing, dir.getName());
            if (candidate != null) return candidate;
            // an Electron shell whose page is in another folder of resources/
            // (resources/content/index.html served through its own scheme)
            File[] others = new File(dir, "resources").listFiles(File::isDirectory);
            if (others != null) {
                Arrays.sort(others, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
                for (File other : others) {
                    if (other.getName().equalsIgnoreCase("app")) continue;
                    if (!new File(other, "index.html").isFile() && !new File(other, "index.htm").isFile()) continue;
                    candidate = detectPlainPage(other, null, new FolderTree(other), existing, dir.getName());
                    if (candidate != null) return candidate;
                }
            }
        }

        for (String name : findPackedCandidates(dir)) {
            Html5Archive archive = Html5Archive.open(new File(dir, name));
            if (archive == null) continue;
            candidate = detect(dir, name, new ArchiveTree(archive), existing);
            if (candidate != null) return candidate;
        }
        return null;
    }

    /**
     * Detects Adobe Flash games in a folder:
     * 1) Loose .swf files (valid FWS/CWS/ZWS header)
     * 2) Standalone Flash Projector .exe files (56 34 12 FA trailer + valid SWF payload)
     */
    private static List<Candidate> detectFlash(File dir, int depth, Set<String> existing) {
        List<Candidate> results = new ArrayList<>();
        if (dir == null || !dir.isDirectory() || looksLikeRgssFolder(dir)) return results;

        File[] swfFiles = dir.listFiles((parent, name) -> name.toLowerCase(Locale.ENGLISH).endsWith(".swf"));
        List<File> validSwfs = new ArrayList<>();
        if (swfFiles != null) {
            for (File f : swfFiles) {
                if (f.isFile() && isValidSwfFile(f)) validSwfs.add(f);
            }
        }

        if (!validSwfs.isEmpty()) {
            String folderLower = dir.getName().toLowerCase(Locale.ENGLISH) + ".swf";
            File preferred = null;
            for (File f : validSwfs) {
                String lower = f.getName().toLowerCase(Locale.ENGLISH);
                if (lower.equals(folderLower) || FLASH_ENTRY_NAMES.contains(lower)) {
                    preferred = f;
                    break;
                }
            }

            // A flat folder containing multiple standalone .swf games (no known entry loader name)
            if (preferred == null && validSwfs.size() > 1 && depth == 0) {
                validSwfs.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
                for (File f : validSwfs) {
                    String entry = f.getName();
                    String title = entry.substring(0, entry.length() - 4);
                    boolean already = existing != null && existing.contains(Html5Game.makeKey(dir, null, entry));
                    results.add(new Candidate(dir, null, entry, Html5Engine.FLASH, title, null, already));
                }
                return results;
            }

            if (preferred == null) {
                preferred = validSwfs.get(0);
                for (File f : validSwfs) {
                    if (f.length() > preferred.length()) preferred = f;
                }
            }
            String entry = preferred.getName();
            String icon = findFlashIcon(dir);
            boolean already = existing != null && existing.contains(Html5Game.makeKey(dir, null, entry));
            results.add(new Candidate(dir, null, entry, Html5Engine.FLASH, dir.getName(), icon, already));
            return results;
        }

        // Check for Adobe Flash Projector .exe files
        File[] exes = dir.listFiles((parent, name) -> {
            String lower = name.toLowerCase(Locale.ENGLISH);
            return lower.endsWith(".exe") && !lower.startsWith("unins") && !lower.startsWith("crash");
        });
        if (exes != null && exes.length > 0) {
            Arrays.sort(exes, (a, b) -> Long.compare(b.length(), a.length()));
            for (File exe : exes) {
                if (findFlashProjectorSwf(exe) != null) {
                    String entry = exe.getName();
                    String icon = findFlashIcon(dir);
                    boolean already = existing != null && existing.contains(Html5Game.makeKey(dir, null, entry));
                    results.add(new Candidate(dir, null, entry, Html5Engine.FLASH, dir.getName(), icon, already));
                    return results;
                }
            }
        }
        return results;
    }

    private static String findFlashIcon(File dir) {
        return findGenericIcon(dir, "");
    }

    private static String findGenericIcon(File dir, String entryPrefix) {
        for (String prefix : new String[]{entryPrefix, ""}) {
            for (String name : new String[]{"icon.png", "Icon.png", "favicon.png", "favicon.ico", "game.png"}) {
                String rel = prefix + name;
                if (new File(dir, rel).isFile()) return rel;
            }
        }
        return null;
    }

    /**
     * Detects plain local HTML5 games without package.json or a desktop wrapper:
     * 1) index.html / index.htm in the game folder (or common web subdir like www/ or html/)
     * 2) Standalone playable .html files (e.g. Twine/SugarCube/Canvas single-file games) when no .exe is present
     */
    private static List<Candidate> detectPlainHtml(File dir, int depth, Set<String> existing) {
        List<Candidate> results = new ArrayList<>();
        if (dir == null || !dir.isDirectory() || looksLikeRgssFolder(dir)) return results;

        // 1) Check index.html / index.htm in dir, or in a standard web subdir (www/, html/, etc.)
        //    when not scanning a multi-folder collection root at depth 0.
        boolean allowSubdirIndex = depth > 0 || countNonHiddenSubdirs(dir) <= 1;
        for (String sub : PLAIN_HTML_SUBDIRS) {
            if (!sub.isEmpty() && !allowSubdirIndex) continue;
            File targetDir = sub.isEmpty() ? dir : new File(dir, sub);
            if (!targetDir.isDirectory()) continue;
            String indexName = findIndexHtmlName(targetDir);
            if (indexName != null) {
                String entry = sub + indexName;
                Html5Engine engine = new File(targetDir, "tyrano/libs.js").isFile()
                    ? Html5Engine.TYRANOSCRIPT : Html5Engine.WEB;
                String icon = findGenericIcon(dir, sub);
                boolean already = existing != null && existing.contains(Html5Game.makeKey(dir, null, entry));
                results.add(new Candidate(dir, null, entry, engine, dir.getName(), icon, already));
                return results;
            }
        }

        // 2) Check standalone playable .html/.htm files (skip folders with Windows .exe so we don't grab docs/guides)
        File[] exes = dir.listFiles((parent, name) -> name.toLowerCase(Locale.ENGLISH).endsWith(".exe"));
        if (exes != null && exes.length > 0) return results;

        File[] htmlFiles = dir.listFiles((parent, name) -> {
            String lower = name.toLowerCase(Locale.ENGLISH);
            if (!(lower.endsWith(".html") || lower.endsWith(".htm"))) return false;
            return !isDocHtmlName(lower);
        });
        List<File> playable = new ArrayList<>();
        if (htmlFiles != null) {
            for (File f : htmlFiles) {
                if (f.isFile() && looksLikePlayableHtml(f)) playable.add(f);
            }
        }
        if (playable.isEmpty()) return results;

        if (playable.size() > 1 && depth == 0) {
            playable.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File f : playable) {
                String entry = f.getName();
                String title = entry.replaceAll("(?i)\\.html?$", "");
                boolean already = existing != null && existing.contains(Html5Game.makeKey(dir, null, entry));
                results.add(new Candidate(dir, null, entry, Html5Engine.WEB, title, null, already));
            }
            return results;
        }

        File chosen = playable.get(0);
        String folderLower = dir.getName().toLowerCase(Locale.ENGLISH);
        for (File f : playable) {
            String base = f.getName().toLowerCase(Locale.ENGLISH).replaceAll("\\.html?$", "");
            if (base.equals(folderLower) || base.equals("game") || base.equals("start") || base.equals("play")) {
                chosen = f;
                break;
            }
            if (f.length() > chosen.length()) chosen = f;
        }
        String entry = chosen.getName();
        String icon = findGenericIcon(dir, "");
        boolean already = existing != null && existing.contains(Html5Game.makeKey(dir, null, entry));
        results.add(new Candidate(dir, null, entry, Html5Engine.WEB, dir.getName(), icon, already));
        return results;
    }

    private static int countNonHiddenSubdirs(File dir) {
        File[] subs = dir.listFiles(File::isDirectory);
        if (subs == null) return 0;
        int count = 0;
        for (File sub : subs) {
            String name = sub.getName();
            if (!name.startsWith(".") && !SKIP_SCAN_DIRS.contains(name.toLowerCase(Locale.ENGLISH))) count++;
        }
        return count;
    }

    private static String findIndexHtmlName(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return null;
        String fallbackHtm = null;
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (name.equalsIgnoreCase("index.html")) return name;
            if (name.equalsIgnoreCase("index.htm")) fallbackHtm = name;
        }
        return fallbackHtm;
    }

    private static boolean isDocHtmlName(String lowerName) {
        for (String prefix : DOC_HTML_PREFIXES) {
            if (lowerName.startsWith(prefix)) return true;
        }
        return false;
    }

    /** Checks the beginning of an .html file for script/canvas/Twine markers to filter out plain text docs. */
    private static boolean looksLikePlayableHtml(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            int max = (int) Math.min(file.length(), 64 * 1024);
            byte[] buf = new byte[max];
            int read = 0;
            while (read < max) {
                int n = in.read(buf, read, max - read);
                if (n <= 0) break;
                read += n;
            }
            String head = new String(buf, 0, read, StandardCharsets.UTF_8).toLowerCase(Locale.ENGLISH);
            return head.contains("<script") || head.contains("<canvas") || head.contains("tw-storydata") || head.contains("sugarcube");
        }
        catch (IOException e) {
            return false;
        }
    }

    private static boolean looksLikeKrkrFolder(File dir) {
        if (new File(dir, "startup.tjs").isFile() || new File(dir, "data/startup.tjs").isFile() ||
            new File(dir, "data.xp3").isFile() || new File(dir, "Data.xp3").isFile()) {
            return true;
        }
        File[] xp3 = dir.listFiles((p, n) -> n.toLowerCase(Locale.ENGLISH).endsWith(".xp3"));
        if (xp3 == null || xp3.length == 0) return false;
        // some Electron and NW.js games keep an .xp3 file of their own (e.g. a patch marker)
        return !(new File(dir, "resources/app/package.json").isFile() || new File(dir, "resources/app.asar").isFile() ||
                 new File(dir, "package.json").isFile() || new File(dir, "package.nw").isFile());
    }

    private static boolean looksLikeRgssFolder(File dir) {
        if (new File(dir, "Game.rgssad").isFile() || new File(dir, "Game.rgss2a").isFile() || new File(dir, "Game.rgss3a").isFile()) {
            return true;
        }
        File dataDir = new File(dir, "Data");
        return dataDir.isDirectory() && (
            new File(dataDir, "Scripts.rxdata").isFile() ||
            new File(dataDir, "Scripts.rvdata").isFile() ||
            new File(dataDir, "Scripts.rvdata2").isFile()
        );
    }

    /** Returns true if the file starts with an Adobe SWF signature (FWS, CWS, or ZWS). */
    public static boolean isValidSwfFile(File file) {
        if (file == null || !file.isFile() || file.length() < 16) return false;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] header = new byte[3];
            return in.read(header) == 3 && isSwfSignature(header[0], header[1], header[2]);
        }
        catch (IOException e) {
            return false;
        }
    }

    private static boolean isSwfSignature(byte b0, byte b1, byte b2) {
        return (b0 == 'F' || b0 == 'C' || b0 == 'Z') && b1 == 'W' && b2 == 'S';
    }

    /**
     * Checks whether an .exe is an Adobe Flash Projector (SWF appended before the 8-byte
     * 0x56 0x34 0x12 0xFA + uint32 LE size trailer). Returns {offset, length} or null.
     */
    public static long[] findFlashProjectorSwf(File exeFile) {
        if (exeFile == null || !exeFile.isFile() || exeFile.length() < 64 * 1024) return null;
        try (RandomAccessFile raf = new RandomAccessFile(exeFile, "r")) {
            long fileLen = raf.length();
            raf.seek(fileLen - 8);
            byte[] trailer = new byte[8];
            raf.readFully(trailer);
            if ((trailer[0] & 0xFF) != 0x56 || (trailer[1] & 0xFF) != 0x34 ||
                (trailer[2] & 0xFF) != 0x12 || (trailer[3] & 0xFF) != 0xFA) {
                return null;
            }
            long swfSize = (trailer[4] & 0xFFL) |
                           ((trailer[5] & 0xFFL) << 8) |
                           ((trailer[6] & 0xFFL) << 16) |
                           ((trailer[7] & 0xFFL) << 24);
            long swfOffset = fileLen - 8 - swfSize;
            if (swfSize < 16 || swfOffset <= 0) return null;

            raf.seek(swfOffset);
            byte[] sig = new byte[3];
            raf.readFully(sig);
            if (!isSwfSignature(sig[0], sig[1], sig[2])) return null;
            return new long[]{swfOffset, swfSize};
        }
        catch (IOException e) {
            return null;
        }
    }

    /**
     * Games packed in plain .zip files (a game folder zipped up): RPG Maker MV/MZ,
     * TyranoScript, NW.js, Electron with its app unpacked (resources/app) and
     * plain web pages. The game is read from the zip; what it writes goes to a
     * folder named like the zip, next to it.
     */
    private static List<Candidate> detectZips(File dir, Set<String> existing) {
        List<Candidate> results = new ArrayList<>();
        File[] zips = dir.listFiles((parent, name) -> name.toLowerCase(Locale.ENGLISH).endsWith(".zip") && !name.startsWith("."));
        if (zips == null) return results;
        Arrays.sort(zips, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File zip : zips) {
            if (!zip.isFile()) continue;
            Candidate candidate = detectZip(zip, existing);
            if (candidate != null) results.add(candidate);
        }
        return results;
    }

    public static Candidate detectZip(File zip, Set<String> existing) {
        Html5Archive whole = Html5Archive.open(zip);
        if (whole == null) return null;
        String root = zipGameRoot(whole);
        String name = zip.getName().replaceAll("(?i)\\.zip$", "");
        File dataDir = new File(zip.getParentFile(), name);
        for (String sub : new String[]{"", "package.nw", "app.nw", "resources/app"}) {
            String path = root.isEmpty() ? sub : sub.isEmpty() ? root : root + "/" + sub;
            Html5Archive archive = Html5Archive.open(zip, path);
            if (archive == null) continue;
            String archiveName = "../" + zip.getName() + (path.isEmpty() ? "" : "!/" + path + "/");
            Tree tree = new ArchiveTree(archive);
            Candidate candidate = detect(dataDir, archiveName, tree, existing, name);
            if (candidate == null && sub.isEmpty()) candidate = detectPlainPage(dataDir, archiveName, tree, existing, name);
            if (candidate != null) return candidate;
        }
        // an Electron shell whose page is in another folder of resources/
        String resources = root.isEmpty() ? "resources" : root + "/resources";
        if (whole.getEntry(resources + "/app/package.json") != null) {
            List<String> others = whole.list(resources);
            if (others != null) {
                Collections.sort(others, String.CASE_INSENSITIVE_ORDER);
                for (String other : others) {
                    String path = resources + "/" + other;
                    if (other.equalsIgnoreCase("app") || !whole.isDirectory(path)) continue;
                    if (whole.getEntry(path + "/index.html") == null && whole.getEntry(path + "/index.htm") == null) continue;
                    Html5Archive archive = Html5Archive.open(zip, path);
                    if (archive == null) continue;
                    String archiveName = "../" + zip.getName() + "!/" + path + "/";
                    Candidate candidate = detectPlainPage(dataDir, archiveName, new ArchiveTree(archive), existing, name);
                    if (candidate != null) return candidate;
                }
            }
        }
        return null;
    }

    /**
     * The folder the game is in: down through a folder that is alone at its
     * level, as long as the level has no page or package.json of its own
     * (a readme next to the game folder doesn't count).
     */
    private static String zipGameRoot(Html5Archive archive) {
        String root = "";
        for (int depth = 0; depth < 3; depth++) {
            List<String> names = archive.list(root);
            if (names == null) break;
            String only = null;
            int folders = 0;
            for (String entry : names) {
                if (entry.equalsIgnoreCase("__MACOSX") || entry.startsWith(".")) continue;
                String path = root.isEmpty() ? entry : root + "/" + entry;
                if (archive.isDirectory(path)) {
                    only = path;
                    folders++;
                }
                else {
                    String lower = entry.toLowerCase(Locale.ENGLISH);
                    if (lower.equals("package.json") || lower.endsWith(".html") || lower.endsWith(".htm")) return root;
                }
            }
            if (folders != 1) break;
            root = only;
        }
        return root;
    }

    /** an index page in a packed game without package.json: TyranoScript or a plain web game */
    private static Candidate detectPlainPage(File dir, String archive, Tree tree, Set<String> existing, String name) {
        for (String sub : PLAIN_HTML_SUBDIRS) {
            for (String index : new String[]{"index.html", "index.htm"}) {
                String entry = sub + index;
                if (!tree.isFile(entry)) continue;
                Html5Engine engine = tree.isFile(sub + "tyrano/libs.js") ? Html5Engine.TYRANOSCRIPT : Html5Engine.WEB;
                String icon = null;
                for (String candidate : new String[]{sub + "icon.png", sub + "favicon.png", "icon.png", "favicon.png"}) {
                    if (tree.isFile(candidate)) {
                        icon = candidate;
                        break;
                    }
                }
                boolean alreadyAdded = existing != null && existing.contains(Html5Game.makeKey(dir, archive, entry));
                return new Candidate(dir, archive, entry, engine, name, icon, alreadyAdded);
            }
        }
        return null;
    }

    /** package.nw / app.nw / Electron's app.asar first, then the .exe files big enough to carry a game; paths relative to dir */
    private static List<String> findPackedCandidates(File dir) {
        List<String> files = new ArrayList<>();
        for (String name : new String[]{"package.nw", "app.nw", "resources/app.asar"}) {
            if (new File(dir, name).isFile()) files.add(name);
        }
        File[] exes = dir.listFiles((parent, name) -> {
            String lower = name.toLowerCase(Locale.ENGLISH);
            return lower.endsWith(".exe") && !lower.startsWith("unins") && !lower.startsWith("notification_helper") &&
                   !lower.startsWith("nwjc") && !lower.startsWith("crash") && !lower.startsWith("payload");
        });
        if (exes != null) {
            Arrays.sort(exes, (a, b) -> Long.compare(b.length(), a.length()));
            for (File exe : exes) {
                if (exe.length() >= MIN_PACKED_EXE_SIZE) files.add(exe.getName());
            }
        }
        return files;
    }

    private static Candidate detect(File dir, String archive, Tree tree, Set<String> existing) {
        return detect(dir, archive, tree, existing, null);
    }

    /** name: the game's name, or null for the folder's */
    private static Candidate detect(File dir, String archive, Tree tree, Set<String> existing, String name) {
        Html5Engine engine = null;
        String entry = null;
        String icon = null;

        if (tree.isFile("www/js/rpg_core.js") && tree.isFile("www/index.html")) {
            engine = Html5Engine.RPGMAKER_MV;
            entry = "www/index.html";
            icon = "www/icon/icon.png";
        }
        else if (tree.isFile("js/rpg_core.js") && tree.isFile("index.html")) {
            engine = Html5Engine.RPGMAKER_MV;
            entry = "index.html";
            icon = "icon/icon.png";
        }
        else if (tree.isFile("www/js/rmmz_core.js") && tree.isFile("www/index.html")) {
            engine = Html5Engine.RPGMAKER_MZ;
            entry = "www/index.html";
            icon = "www/icon/icon.png";
        }
        else if (tree.isFile("js/rmmz_core.js") && tree.isFile("index.html")) {
            engine = Html5Engine.RPGMAKER_MZ;
            entry = "index.html";
            icon = "icon/icon.png";
        }

        JSONObject packageJson = parseJson(tree.readText("package.json"));
        if (engine == null && packageJson != null) {
            String main = cleanPath(packageJson.optString("main", ""));
            if (main.toLowerCase(Locale.ENGLISH).endsWith(".html") && tree.isFile(main)) {
                engine = Html5Engine.NWJS;
                entry = main;
            }
            else if (main.isEmpty() || !main.contains(".")) {
                if (main.isEmpty()) main = "index.js";
                else if (!tree.isFile(main)) main = main + ".js";
            }
            if (engine == null && tree.isFile(main) && main.matches("(?i).*\\.[cm]?js")) {
                // Electron: the main script opens a page in a window
                String script = tree.readText(main);
                if (script != null && REQUIRE_ELECTRON.matcher(script).find()) {
                    entry = findElectronPage(tree, main, script);
                    if (entry != null) engine = Html5Engine.ELECTRON;
                    else if (archive != null && archive.toLowerCase(Locale.ENGLISH).endsWith(".exe")) {
                        // a launcher that serves a page from a folder next to the exe
                        FolderTree folder = new FolderTree(dir);
                        entry = findLoosePage(folder);
                        if (entry != null) {
                            engine = Html5Engine.WEB;
                            archive = null;
                            tree = folder;
                        }
                    }
                }
            }
        }
        if (engine == null) return null;

        if (engine == Html5Engine.NWJS || engine == Html5Engine.ELECTRON) {
            String entryDir = entry.contains("/") ? entry.substring(0, entry.lastIndexOf('/') + 1) : "";
            // some games open a small loader page that sends the browser on to html/
            for (String candidate : new String[]{entryDir, "html/"}) {
                if (tree.isFile(candidate + "tyrano/libs.js")) {
                    engine = Html5Engine.TYRANOSCRIPT;
                    break;
                }
            }
        }

        if (packageJson != null) {
            JSONObject window = packageJson.optJSONObject("window");
            if (window != null) {
                String windowIcon = cleanPath(window.optString("icon", ""));
                if (icon == null && !windowIcon.isEmpty()) icon = windowIcon;
            }
        }
        if (name == null) name = dir.getName();
        if (icon != null && !tree.isFile(icon)) icon = null;

        boolean alreadyAdded = existing != null && existing.contains(Html5Game.makeKey(dir, archive, entry));
        return new Candidate(dir, archive, entry, engine, name, icon, alreadyAdded);
    }

    /** the page an Electron main script loads: the first .html it names that exists */
    private static String findElectronPage(Tree tree, String main, String script) {
        String mainDir = main.contains("/") ? main.substring(0, main.lastIndexOf('/') + 1) : "";
        Matcher matcher = HTML_LITERAL.matcher(script);
        while (matcher.find()) {
            String literal = matcher.group(1).trim();
            Matcher scheme = CUSTOM_SCHEME.matcher(literal);
            if (scheme.find()) {
                // a page served through the game's own protocol (protocol.handle("x", ...)), e.g.
                // "x://game/index.html": the host is often the folder, or only names the app
                String rest = cleanPath(literal.substring(scheme.end()));
                String path = rest.contains("/") ? rest.substring(rest.indexOf('/') + 1) : rest;
                for (String name : new String[]{rest, path}) {
                    for (String dir : new String[]{mainDir, ""}) {
                        if (!name.isEmpty() && tree.isFile(dir + name)) return dir + name;
                    }
                }
                continue;
            }
            String name = cleanPath(literal);
            if (name.startsWith("http:") || name.startsWith("https:")) continue;
            if (name.startsWith("file:")) name = cleanPath(name.substring(5));
            for (String dir : new String[]{mainDir, "", "dist/", "build/", "app/", "src/", "renderer/", "game/"}) {
                if (tree.isFile(dir + name)) return dir + name;
            }
        }
        for (String name : new String[]{mainDir + "index.html", "index.html", "dist/index.html", "build/index.html", "game/index.html"}) {
            if (tree.isFile(name)) return name;
        }
        return null;
    }

    private static String findLoosePage(Tree tree) {
        for (String name : new String[]{"app/index.html", "www/index.html", "html/index.html", "game/index.html", "dist/index.html", "public/index.html", "index.html"}) {
            if (tree.isFile(name)) return name;
        }
        return null;
    }

    /** "app://./index.html", "./index.html" and "/index.html" all mean "index.html" */
    private static String cleanPath(String path) {
        if (path == null) return "";
        path = path.trim().replace('\\', '/');
        if (path.startsWith("app://")) {
            path = path.substring(6);
            int slash = path.indexOf('/');
            // app://./index.html or app://<id>/index.html
            path = slash >= 0 ? path.substring(slash + 1) : path;
        }
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        while (path.startsWith("./") || path.startsWith("/")) path = path.substring(path.startsWith("./") ? 2 : 1);
        return path;
    }

    private static JSONObject parseJson(String text) {
        if (text == null) return null;
        try {
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            return new JSONObject(text);
        }
        catch (Exception e) {
            return null;
        }
    }
}
