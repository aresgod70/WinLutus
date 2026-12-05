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
 * Scans folders for Godot 3 / Godot 4 games (.pck pack files with GDPC header,
 * plus optional detection of GDPC packs embedded at the end of a Windows .exe).
 */
public final class GodotGameScanner {
    private static final int MAX_DEPTH = 4;
    private static final int HEADER_SIZE = 20;
    private static final int GDPC_MAGIC = 0x43504447; // "GDPC" little-endian
    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
        "android", "dcim", "pictures", "movies", "music", "alarms", "notifications",
        "ringtones", "podcasts", "audiobooks", "recordings", "documents", "lost.dir",
        "__macosx", ".git", "node_modules", "saves", "cache", "tmp", "www", "data"
    ));

    public static class Candidate {
        public final File gameDir;
        public final String entry;
        public final ExternalEngineType engineType;
        public final String name;
        public final String detectedVersion;
        public final boolean alreadyAdded;

        public Candidate(File gameDir, String entry, ExternalEngineType engineType, String name, String detectedVersion, boolean alreadyAdded) {
            this.gameDir = gameDir;
            this.entry = entry;
            this.engineType = engineType;
            this.name = name;
            this.detectedVersion = detectedVersion;
            this.alreadyAdded = alreadyAdded;
        }
    }

    public static final class PackHeader {
        public final ExternalEngineType engineType;
        public final int major;
        public final int minor;
        public final int patch;
        public final String versionString;

        PackHeader(ExternalEngineType engineType, int major, int minor, int patch) {
            this.engineType = engineType;
            this.major = major;
            this.minor = minor;
            this.patch = patch;
            this.versionString = major + "." + minor + "." + patch;
        }
    }

    private GodotGameScanner() {}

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
        File[] children = dir.listFiles();
        if (children == null || children.length == 0) return null;

        // 1. Prefer standalone .pck file (pick largest valid GDPC .pck if multiple exist).
        File bestPck = null;
        PackHeader bestHeader = null;
        for (File f : children) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (name.startsWith(".") || !name.toLowerCase(Locale.ENGLISH).endsWith(".pck")) continue;
            PackHeader header = readPackHeader(f);
            if (header == null) continue;
            if (bestPck == null || f.length() > bestPck.length()) {
                bestPck = f;
                bestHeader = header;
            }
        }
        if (bestPck != null && bestHeader != null) {
            String entry = bestPck.getName();
            boolean already = existingKeys != null && existingKeys.contains(ExternalRuntimeGame.makeKey(dir, entry));
            return new Candidate(dir, entry, bestHeader.engineType, dir.getName(), bestHeader.versionString, already);
        }

        // 2. Fallback: check Windows .exe with embedded GDPC pack trailer.
        File bestExe = null;
        PackHeader bestExeHeader = null;
        for (File f : children) {
            if (!f.isFile() || f.length() < 1024 * 1024) continue;
            String lower = f.getName().toLowerCase(Locale.ENGLISH);
            if (!lower.endsWith(".exe") || lower.startsWith("unins")) continue;
            PackHeader header = readEmbeddedExePackHeader(f);
            if (header == null) continue;
            if (bestExe == null || f.length() > bestExe.length()) {
                bestExe = f;
                bestExeHeader = header;
            }
        }
        if (bestExe != null && bestExeHeader != null) {
            String entry = bestExe.getName();
            boolean already = existingKeys != null && existingKeys.contains(ExternalRuntimeGame.makeKey(dir, entry));
            return new Candidate(dir, entry, bestExeHeader.engineType, dir.getName(), bestExeHeader.versionString, already);
        }

        return null;
    }

    public static PackHeader readPackHeader(File pckFile) {
        if (pckFile == null || !pckFile.isFile() || pckFile.length() < HEADER_SIZE) return null;
        try (RandomAccessFile raf = new RandomAccessFile(pckFile, "r")) {
            byte[] header = new byte[HEADER_SIZE];
            raf.readFully(header);
            return parseHeader(header);
        }
        catch (IOException e) {
            return null;
        }
    }

    public static PackHeader readEmbeddedExePackHeader(File exeFile) {
        if (exeFile == null || !exeFile.isFile() || exeFile.length() < 64 * 1024) return null;
        try (RandomAccessFile raf = new RandomAccessFile(exeFile, "r")) {
            long fileLen = raf.length();
            raf.seek(fileLen - 12);
            byte[] trailer = new byte[12];
            raf.readFully(trailer);
            ByteBuffer tb = ByteBuffer.wrap(trailer).order(ByteOrder.LITTLE_ENDIAN);
            long packSize = tb.getLong(0);
            int trailerMagic = tb.getInt(8);
            if (trailerMagic != GDPC_MAGIC) return null;
            long packOffset = fileLen - 12 - packSize;
            if (packSize < HEADER_SIZE || packOffset <= 0) return null;

            raf.seek(packOffset);
            byte[] header = new byte[HEADER_SIZE];
            raf.readFully(header);
            return parseHeader(header);
        }
        catch (IOException e) {
            return null;
        }
    }

    private static PackHeader parseHeader(byte[] bytes) {
        if (bytes == null || bytes.length < HEADER_SIZE) return null;
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (bb.getInt(0) != GDPC_MAGIC) return null;
        int major = bb.getInt(8);
        int minor = bb.getInt(12);
        int patch = bb.getInt(16);
        if (major == 3) {
            return new PackHeader(ExternalEngineType.GODOT_3, major, minor, patch);
        }
        if (major == 4) {
            return new PackHeader(ExternalEngineType.GODOT_4, major, minor, patch);
        }
        return null;
    }
}
