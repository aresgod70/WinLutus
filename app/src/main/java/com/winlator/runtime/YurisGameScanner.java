package com.winlator.runtime;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Scans folders for YU-RIS games: .ypf packs (in the game folder or in pac/) or
 * the unpacked layout with ysbin/ysc.ybn (in the game folder or under data/).
 */
public final class YurisGameScanner {
    private static final int MAX_DEPTH = 4;
    private static final int YPF_MAGIC = 0x00465059; // "YPF\0" little-endian
    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
        "android", "dcim", "pictures", "movies", "music", "alarms", "notifications",
        "ringtones", "podcasts", "audiobooks", "recordings", "documents", "lost.dir",
        "__macosx", ".git", "node_modules", "save", "saves", "cache", "tmp", "www", "data", "pac"
    ));

    public static final class Candidate extends GodotGameScanner.Candidate {
        public Candidate(File gameDir, String name, String detectedVersion, boolean alreadyAdded) {
            super(gameDir, "", ExternalEngineType.YURIS, name, detectedVersion, alreadyAdded);
        }
    }

    private YurisGameScanner() {}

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

        int version = findPackVersion(dir);
        if (version < 0) version = findPackVersion(findChild(dir, "pac"));
        boolean unpacked = version < 0 && (hasScriptTable(dir) || hasScriptTable(findChild(dir, "data")));
        if (version < 0 && !unpacked) return null;

        String detectedVersion = version >= 100 && version <= 999 ? String.format(Locale.ENGLISH, "0.%03d", version) : "";
        boolean already = existingKeys != null && existingKeys.contains(ExternalRuntimeGame.makeKey(dir, ""));
        return new Candidate(dir, dir.getName(), detectedVersion, already);
    }

    /** Returns the format version of the first YU-RIS pack in dir (0 if unknown), or -1 when there is none. */
    private static int findPackVersion(File dir) {
        if (dir == null || !dir.isDirectory()) return -1;
        File[] children = dir.listFiles();
        if (children == null) return -1;
        int found = -1;
        for (File f : children) {
            if (!f.isFile() || !f.getName().toLowerCase(Locale.ENGLISH).endsWith(".ypf")) continue;
            int version = readPackVersion(f);
            if (version < 0) continue;
            // the script pack carries the engine version; others may come from update layers
            if (f.getName().equalsIgnoreCase("ysbin.ypf")) return version;
            if (found < 0) found = version;
        }
        return found;
    }

    private static int readPackVersion(File ypf) {
        if (ypf.length() < 16) return -1;
        try (RandomAccessFile raf = new RandomAccessFile(ypf, "r")) {
            byte[] header = new byte[8];
            raf.readFully(header);
            ByteBuffer bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            if (bb.getInt(0) != YPF_MAGIC) return -1;
            int version = bb.getInt(4);
            return version > 0 ? version : 0;
        }
        catch (IOException e) {
            return -1;
        }
    }

    private static boolean hasScriptTable(File dir) {
        File ysbin = findChild(dir, "ysbin");
        if (ysbin == null || !ysbin.isDirectory()) return false;
        File ysc = findChild(ysbin, "ysc.ybn");
        return ysc != null && ysc.isFile();
    }

    /** Case-insensitive lookup: game folders copied from Windows keep any case. */
    private static File findChild(File dir, String name) {
        if (dir == null || !dir.isDirectory()) return null;
        File exact = new File(dir, name);
        if (exact.exists()) return exact;
        File[] children = dir.listFiles();
        if (children == null) return null;
        for (File f : children) {
            if (f.getName().equalsIgnoreCase(name)) return f;
        }
        return null;
    }
}
