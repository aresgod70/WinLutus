package com.winlator.html5;

import com.winlator.core.FileUtils;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Finds games the HTML5 runtime can run: RPG Maker MV/MZ and NW.js games
 * whose package.json points at an html page.
 */
public class Html5GameScanner {
    private static final int MAX_DEPTH = 2;

    public static class Candidate {
        public final File gameDir;
        public final String entry;
        public final Html5Engine engine;
        public final String name;
        public final String icon;
        public final boolean alreadyAdded;

        Candidate(File gameDir, String entry, Html5Engine engine, String name, String icon, boolean alreadyAdded) {
            this.gameDir = gameDir;
            this.entry = entry;
            this.engine = engine;
            this.name = name;
            this.icon = icon;
            this.alreadyAdded = alreadyAdded;
        }
    }

    /** @param existing entry files already added (absolute paths), to flag duplicates */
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
        Html5Engine engine = null;
        String entry = null;
        String dataDir = null;
        String icon = null;

        if (isFile(dir, "www/js/rpg_core.js") && isFile(dir, "www/index.html")) {
            engine = Html5Engine.RPGMAKER_MV;
            entry = "www/index.html";
            dataDir = "www/data";
            icon = "www/icon/icon.png";
        }
        else if (isFile(dir, "js/rpg_core.js") && isFile(dir, "index.html")) {
            engine = Html5Engine.RPGMAKER_MV;
            entry = "index.html";
            dataDir = "data";
            icon = "icon/icon.png";
        }
        else if (isFile(dir, "js/rmmz_core.js") && isFile(dir, "index.html")) {
            engine = Html5Engine.RPGMAKER_MZ;
            entry = "index.html";
            dataDir = "data";
            icon = "icon/icon.png";
        }

        JSONObject packageJson = readJson(new File(dir, "package.json"));
        if (engine == null && packageJson != null) {
            String main = packageJson.optString("main", "");
            if (main.startsWith("./")) main = main.substring(2);
            if (main.toLowerCase().endsWith(".html") && isFile(dir, main)) {
                engine = Html5Engine.NWJS;
                entry = main;
            }
        }
        if (engine == null) return null;

        String name = null;
        if (dataDir != null) {
            JSONObject system = readJson(new File(dir, dataDir + "/System.json"));
            if (system != null) name = system.optString("gameTitle", "").trim();
        }
        if ((name == null || name.isEmpty()) && packageJson != null) {
            JSONObject window = packageJson.optJSONObject("window");
            if (window != null) name = window.optString("title", "").trim();
            if (name == null || name.isEmpty()) name = packageJson.optString("name", "").trim();
            if (window != null && window.has("icon")) {
                String windowIcon = window.optString("icon", "");
                if (windowIcon.startsWith("./")) windowIcon = windowIcon.substring(2);
                if (!windowIcon.isEmpty() && isFile(dir, windowIcon)) icon = windowIcon;
            }
        }
        if (name == null || name.isEmpty()) name = dir.getName();
        if (icon != null && !isFile(dir, icon)) icon = null;

        String entryPath = new File(dir, entry).getAbsolutePath();
        boolean alreadyAdded = existing != null && existing.contains(entryPath);
        return new Candidate(dir, entry, engine, name, icon, alreadyAdded);
    }

    private static boolean isFile(File dir, String relativePath) {
        return new File(dir, relativePath).isFile();
    }

    private static JSONObject readJson(File file) {
        if (!file.isFile() || file.length() > 4 * 1024 * 1024) return null;
        try {
            String text = FileUtils.readString(file);
            if (text == null) return null;
            if (text.startsWith("﻿")) text = text.substring(1);
            return new JSONObject(text);
        }
        catch (Exception e) {
            return null;
        }
    }
}
