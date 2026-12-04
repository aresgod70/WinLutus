package com.winlator.krkr2;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Scans folders for KiriKiri2 / KiriKiriZ games:
 *   1) Loose startup.tjs directory
 *   2) data.xp3 (or another valid XP3 archive)
 *   3) Standalone KiriKiri .exe with an appended XP3 archive
 */
public class KrkrGameScanner {
    private static final int MAX_DEPTH = 2;
    private static final byte[] XP3_MAGIC = {
        0x58, 0x50, 0x33, 0x0D, 0x0A, 0x20, 0x0A, 0x1A, (byte) 0x8B, 0x67, 0x01
    };
    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
        "extracted", "docs", "doc", "manual", "savedata", "save", "saves", "plugin", "plugins", "system"
    ));

    public static class Candidate {
        public final File gameDir;
        /** Relative archive/exe filename, or "" when launching directory with startup.tjs. */
        public final String entry;
        public final String name;
        public final boolean alreadyAdded;

        Candidate(File gameDir, String entry, String name, boolean alreadyAdded) {
            this.gameDir = gameDir;
            this.entry = entry;
            this.name = name;
            this.alreadyAdded = alreadyAdded;
        }
    }

    public static List<Candidate> scan(File root, Set<String> existing) {
        List<Candidate> results = new ArrayList<>();
        if (root == null || !root.isDirectory()) return results;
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
            String name = subDir.getName();
            if (name.startsWith(".") || SKIP_DIRS.contains(name.toLowerCase(Locale.ENGLISH))) continue;
            scan(subDir, depth + 1, existing, results);
        }
    }

    public static Candidate detect(File dir, Set<String> existing) {
        if (dir == null || !dir.isDirectory()) return null;

        // 1) Loose startup.tjs directly in dir
        if (hasStartupTjs(dir)) {
            String key = KrkrGame.makeKey(dir, "");
            return new Candidate(dir, "", dir.getName(), existing != null && existing.contains(key));
        }

        // 2) Valid .xp3 archives (prefer data.xp3, then folder-named / game.xp3, then largest non-patch .xp3)
        File[] xp3Files = dir.listFiles((parent, name) -> name.toLowerCase(Locale.ENGLISH).endsWith(".xp3"));
        if (xp3Files != null && xp3Files.length > 0) {
            File chosen = pickEntryXp3(dir, xp3Files);
            if (chosen != null) {
                String entry = chosen.getName();
                String key = KrkrGame.makeKey(dir, entry);
                return new Candidate(dir, entry, dir.getName(), existing != null && existing.contains(key));
            }
        }

        // 3) Self-contained KiriKiri .exe with embedded XP3 archive
        File[] exes = dir.listFiles((parent, name) -> {
            String lower = name.toLowerCase(Locale.ENGLISH);
            return lower.endsWith(".exe") && !lower.startsWith("unins") && !lower.startsWith("setup") &&
                   !lower.startsWith("crash") && !lower.startsWith("config") && !lower.startsWith("krkrconf");
        });
        if (exes != null && exes.length > 0) {
            Arrays.sort(exes, (a, b) -> Long.compare(b.length(), a.length()));
            for (File exe : exes) {
                if (exe.length() >= 512 * 1024 && hasEmbeddedXp3(exe)) {
                    String entry = exe.getName();
                    String key = KrkrGame.makeKey(dir, entry);
                    return new Candidate(dir, entry, dir.getName(), existing != null && existing.contains(key));
                }
            }
        }
        return null;
    }

    public static boolean hasStartupTjs(File dir) {
        if (dir == null || !dir.isDirectory()) return false;
        File exact = new File(dir, "startup.tjs");
        if (exact.isFile()) return true;
        File[] files = dir.listFiles();
        if (files == null) return false;
        for (File f : files) {
            if (f.isFile() && f.getName().equalsIgnoreCase("startup.tjs")) return true;
        }
        return false;
    }

    private static File pickEntryXp3(File dir, File[] xp3Files) {
        List<File> valid = new ArrayList<>();
        for (File f : xp3Files) {
            if (f.isFile() && isValidXp3File(f)) valid.add(f);
        }
        if (valid.isEmpty()) return null;

        String folderLower = dir.getName().toLowerCase(Locale.ENGLISH) + ".xp3";
        for (File f : valid) {
            if (f.getName().equalsIgnoreCase("data.xp3")) return f;
        }
        for (File f : valid) {
            String lower = f.getName().toLowerCase(Locale.ENGLISH);
            if (lower.equals(folderLower) || lower.equals("game.xp3")) return f;
        }
        File largestNonPatch = null;
        File largestAny = null;
        for (File f : valid) {
            if (largestAny == null || f.length() > largestAny.length()) largestAny = f;
            String lower = f.getName().toLowerCase(Locale.ENGLISH);
            if (!lower.startsWith("patch") && (largestNonPatch == null || f.length() > largestNonPatch.length())) {
                largestNonPatch = f;
            }
        }
        return largestNonPatch != null ? largestNonPatch : largestAny;
    }

    public static boolean isValidXp3File(File file) {
        if (file == null || !file.isFile() || file.length() < XP3_MAGIC.length + 12) return false;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] header = new byte[XP3_MAGIC.length];
            if (in.read(header) != XP3_MAGIC.length) return false;
            return Arrays.equals(header, XP3_MAGIC);
        }
        catch (IOException e) {
            return false;
        }
    }

    /** Scans up to the first 8 MB of an .exe for an appended XP3 archive header. */
    private static boolean hasEmbeddedXp3(File exe) {
        final int maxScan = 8 * 1024 * 1024;
        final byte[] buf = new byte[64 * 1024];
        try (FileInputStream in = new FileInputStream(exe)) {
            int total = 0;
            int carry = 0;
            while (total < maxScan) {
                int n = in.read(buf, carry, buf.length - carry);
                if (n <= 0) break;
                int len = carry + n;
                int limit = len - XP3_MAGIC.length;
                for (int i = 0; i <= limit; i++) {
                    if (buf[i] == XP3_MAGIC[0] && buf[i + 1] == XP3_MAGIC[1] && buf[i + 2] == XP3_MAGIC[2]) {
                        boolean match = true;
                        for (int j = 3; j < XP3_MAGIC.length; j++) {
                            if (buf[i + j] != XP3_MAGIC[j]) {
                                match = false;
                                break;
                            }
                        }
                        if (match) return true;
                    }
                }
                total += n;
                carry = Math.min(XP3_MAGIC.length - 1, len);
                System.arraycopy(buf, len - carry, buf, 0, carry);
            }
        }
        catch (IOException ignored) {}
        return false;
    }
}
