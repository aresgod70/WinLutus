package com.winlator.runtime;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scans folders for Ren'Py visual novel games and detects their Ren'Py version
 * (7.x Python 2.7 vs 8.0-8.5 vs 8.6+ SDL3).
 */
public final class RenPyGameScanner {
    private static final int MAX_DEPTH = 4;
    private static final Pattern VERSION_RE = Pattern.compile("(\\d+)\\s*[.,]\\s*(\\d+)(?:\\s*[.,]\\s*(\\d+))?");
    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
        "android", "dcim", "pictures", "movies", "music", "alarms", "notifications",
        "ringtones", "podcasts", "audiobooks", "recordings", "documents", "lost.dir",
        "__macosx", ".git", "node_modules", "saves", "cache", "tmp", "lib", "renpy"
    ));

    public static class Candidate {
        public final File gameDir;
        public final ExternalEngineType engineType;
        public final String name;
        public final String detectedVersion;
        public final boolean alreadyAdded;

        public Candidate(File gameDir, ExternalEngineType engineType, String name, String detectedVersion, boolean alreadyAdded) {
            this.gameDir = gameDir;
            this.engineType = engineType;
            this.name = name;
            this.detectedVersion = detectedVersion;
            this.alreadyAdded = alreadyAdded;
        }
    }

    private RenPyGameScanner() {}

    public static List<Candidate> scan(File root, Set<String> existingKeys) {
        List<Candidate> results = new ArrayList<>();
        if (root == null || !root.isDirectory()) return results;
        scanDir(root, 0, existingKeys, results);
        return results;
    }

    private static void scanDir(File dir, int depth, Set<String> existingKeys, List<Candidate> results) {
        if (dir == null || !dir.isDirectory() || depth > MAX_DEPTH) return;

        Candidate detected = detect(dir, existingKeys);
        if (detected != null) {
            results.add(detected);
            return;
        }

        if (depth == MAX_DEPTH) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (!child.isDirectory()) continue;
            String lower = child.getName().toLowerCase(Locale.ENGLISH);
            if (lower.startsWith(".") || SKIP_DIRS.contains(lower)) continue;
            scanDir(child, depth + 1, existingKeys, results);
        }
    }

    public static Candidate detect(File dir, Set<String> existingKeys) {
        if (dir == null || !dir.isDirectory()) return null;
        File gameSubdir = new File(dir, "game");
        if (!gameSubdir.isDirectory()) return null;
        if (!looksLikeRenPyGameDir(dir, gameSubdir)) return null;

        VersionInfo info = detectVersion(dir, gameSubdir);
        boolean already = existingKeys != null && existingKeys.contains(ExternalRuntimeGame.makeKey(dir, ""));
        return new Candidate(dir, info.engineType, dir.getName(), info.versionString, already);
    }

    private static boolean looksLikeRenPyGameDir(File rootDir, File gameSubdir) {
        File[] files = gameSubdir.listFiles();
        if (files == null || files.length == 0) return false;
        boolean hasRenpyDir = new File(rootDir, "renpy").isDirectory();
        for (File f : files) {
            if (!f.isFile()) continue;
            String lower = f.getName().toLowerCase(Locale.ENGLISH);
            if (lower.endsWith(".rpa") || lower.equals("script.rpy") || lower.equals("script.rpyc") ||
                lower.equals("options.rpy") || lower.equals("options.rpyc") ||
                lower.equals("script_version.txt") || lower.equals("script_version.rpy")) {
                return true;
            }
            if (hasRenpyDir && (lower.endsWith(".rpy") || lower.endsWith(".rpyc"))) {
                return true;
            }
        }
        return false;
    }

    private static final class VersionInfo {
        final ExternalEngineType engineType;
        final String versionString;

        VersionInfo(ExternalEngineType engineType, String versionString) {
            this.engineType = engineType;
            this.versionString = versionString;
        }
    }

    private static VersionInfo detectVersion(File rootDir, File gameSubdir) {
        String txt = readHeadText(new File(gameSubdir, "script_version.txt"));
        VersionInfo parsed = parseVersionInfo(txt);
        if (parsed != null) return parsed;

        String rpy = readHeadText(new File(gameSubdir, "script_version.rpy"));
        if (rpy != null) {
            int idx = rpy.indexOf("script_version");
            if (idx >= 0) {
                parsed = parseVersionInfo(rpy.substring(idx));
                if (parsed != null) return parsed;
            }
        }

        // Fallbacks when script_version.* is missing or packed inside .rpa
        File renpyDir = new File(rootDir, "renpy");
        if (new File(renpyDir, "asynctask.py").isFile() || new File(renpyDir, "asynctask.pyc").isFile()) {
            return new VersionInfo(ExternalEngineType.RENPY_86, "8.6+");
        }
        if (new File(rootDir, "lib/pythonlib2.7").exists() || new File(rootDir, "lib/py2-windows-x86_64").exists()) {
            return new VersionInfo(ExternalEngineType.RENPY_7, "7.x");
        }
        return new VersionInfo(ExternalEngineType.RENPY_85, "8.x");
    }

    private static VersionInfo parseVersionInfo(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        Matcher m = VERSION_RE.matcher(raw);
        if (!m.find()) return null;
        try {
            int major = Integer.parseInt(m.group(1));
            int minor = Integer.parseInt(m.group(2));
            int patch = m.group(3) != null ? Integer.parseInt(m.group(3)) : 0;
            String verStr = m.group(3) != null
                ? (major + "." + minor + "." + patch)
                : (major + "." + minor);
            ExternalEngineType type;
            if (major < 8) {
                type = ExternalEngineType.RENPY_7;
            }
            else if (major > 8 || minor >= 6) {
                type = ExternalEngineType.RENPY_86;
            }
            else {
                type = ExternalEngineType.RENPY_85;
            }
            return new VersionInfo(type, verStr);
        }
        catch (NumberFormatException e) {
            return null;
        }
    }

    private static String readHeadText(File file) {
        if (file == null || !file.isFile() || file.length() <= 0) return null;
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[(int) Math.min(file.length(), 16 * 1024)];
            int n = fis.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : null;
        }
        catch (Exception e) {
            return null;
        }
    }
}
