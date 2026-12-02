package com.winlator.html5;

import com.winlator.core.FileUtils;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds games the HTML5 runtime can run: RPG Maker MV/MZ, TyranoScript and
 * other NW.js games whose package.json points at an html page. The game may
 * be loose in its folder or packed in a zip (package.nw, or a zip appended
 * to the game's .exe).
 */
public class Html5GameScanner {
    private static final int MAX_DEPTH = 2;
    private static final long MIN_PACKED_EXE_SIZE = 1024 * 1024;
    private static final Pattern TYRANO_TITLE = Pattern.compile("^\\s*;?\\s*System\\.title\\s*=\\s*\"?([^\"\\r\\n]*)\"?\\s*;?\\s*$", Pattern.MULTILINE);
    // titles engines put there by default, not the game's name
    private static final String[] PLACEHOLDER_TITLES = {"tyrano system loading", "ティラノスクリプト", "tyranoscript", "now loading ..."};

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
        Candidate candidate = detect(dir, existing);
        if (candidate != null) {
            results.add(candidate);
            return;
        }
        if (depth >= MAX_DEPTH) return;

        File[] subDirs = dir.listFiles(File::isDirectory);
        if (subDirs == null) return;
        Arrays.sort(subDirs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File subDir : subDirs) {
            if (subDir.getName().startsWith(".")) continue;
            scan(subDir, depth + 1, existing, results);
        }
    }

    public static Candidate detect(File dir, Set<String> existing) {
        Candidate candidate = detect(dir, null, new FolderTree(dir), existing);
        if (candidate != null) return candidate;

        for (File file : findPackedCandidates(dir)) {
            Html5Archive archive = Html5Archive.open(file);
            if (archive == null) continue;
            candidate = detect(dir, file.getName(), new ArchiveTree(archive), existing);
            if (candidate != null) return candidate;
        }
        return null;
    }

    /** package.nw / app.nw first, then the .exe files big enough to carry a game */
    private static List<File> findPackedCandidates(File dir) {
        List<File> files = new ArrayList<>();
        for (String name : new String[]{"package.nw", "app.nw"}) {
            File file = new File(dir, name);
            if (file.isFile()) files.add(file);
        }
        File[] exes = dir.listFiles((parent, name) -> {
            String lower = name.toLowerCase(Locale.ENGLISH);
            return lower.endsWith(".exe") && !lower.startsWith("unins") && !lower.startsWith("notification_helper") &&
                   !lower.startsWith("nwjc") && !lower.startsWith("crash") && !lower.startsWith("payload");
        });
        if (exes != null) {
            Arrays.sort(exes, (a, b) -> Long.compare(b.length(), a.length()));
            for (File exe : exes) {
                if (exe.length() >= MIN_PACKED_EXE_SIZE) files.add(exe);
            }
        }
        return files;
    }

    private static Candidate detect(File dir, String archive, Tree tree, Set<String> existing) {
        Html5Engine engine = null;
        String entry = null;
        String dataDir = null;
        String icon = null;

        if (tree.isFile("www/js/rpg_core.js") && tree.isFile("www/index.html")) {
            engine = Html5Engine.RPGMAKER_MV;
            entry = "www/index.html";
            dataDir = "www/data";
            icon = "www/icon/icon.png";
        }
        else if (tree.isFile("js/rpg_core.js") && tree.isFile("index.html")) {
            engine = Html5Engine.RPGMAKER_MV;
            entry = "index.html";
            dataDir = "data";
            icon = "icon/icon.png";
        }
        else if (tree.isFile("js/rmmz_core.js") && tree.isFile("index.html")) {
            engine = Html5Engine.RPGMAKER_MZ;
            entry = "index.html";
            dataDir = "data";
            icon = "icon/icon.png";
        }

        JSONObject packageJson = parseJson(tree.readText("package.json"));
        if (engine == null && packageJson != null) {
            String main = cleanPath(packageJson.optString("main", ""));
            if (main.toLowerCase(Locale.ENGLISH).endsWith(".html") && tree.isFile(main)) {
                engine = Html5Engine.NWJS;
                entry = main;
            }
        }
        if (engine == null) return null;

        String tyranoDir = null;
        if (engine == Html5Engine.NWJS) {
            String entryDir = entry.contains("/") ? entry.substring(0, entry.lastIndexOf('/') + 1) : "";
            // some games open a small loader page that sends the browser on to html/
            for (String candidate : new String[]{entryDir, "html/"}) {
                if (tree.isFile(candidate + "tyrano/libs.js")) {
                    engine = Html5Engine.TYRANOSCRIPT;
                    tyranoDir = candidate;
                    break;
                }
            }
        }

        List<String> names = new ArrayList<>();
        if (dataDir != null) {
            JSONObject system = parseJson(tree.readText(dataDir + "/System.json"));
            if (system != null) names.add(system.optString("gameTitle", ""));
        }
        if (tyranoDir != null) {
            String config = tree.readText(tyranoDir + "data/system/Config.tjs");
            Matcher matcher = config != null ? TYRANO_TITLE.matcher(config) : null;
            if (matcher != null && matcher.find()) names.add(matcher.group(1));
        }
        if (packageJson != null) {
            names.add(packageJson.optString("title", ""));
            JSONObject window = packageJson.optJSONObject("window");
            if (window != null) {
                names.add(window.optString("title", ""));
                String windowIcon = cleanPath(window.optString("icon", ""));
                if (icon == null && !windowIcon.isEmpty()) icon = windowIcon;
            }
            names.add(packageJson.optString("name", ""));
        }
        String name = dir.getName();
        for (String candidate : names) {
            candidate = candidate != null ? candidate.trim() : "";
            if (!candidate.isEmpty() && !isPlaceholderTitle(candidate)) {
                name = candidate;
                break;
            }
        }
        if (icon != null && !tree.isFile(icon)) icon = null;

        boolean alreadyAdded = existing != null && existing.contains(Html5Game.makeKey(dir, archive, entry));
        return new Candidate(dir, archive, entry, engine, name, icon, alreadyAdded);
    }

    private static boolean isPlaceholderTitle(String title) {
        for (String placeholder : PLACEHOLDER_TITLES) {
            if (placeholder.equalsIgnoreCase(title)) return true;
        }
        return false;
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
