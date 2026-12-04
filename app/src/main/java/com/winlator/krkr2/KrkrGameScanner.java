package com.winlator.krkr2;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Scans folders for KiriKiri2 / KiriKiriZ games and locates the exact launch target
 * containing startup.tjs:
 *   1) Loose startup.tjs in the game folder or its data/ subfolder
 *   2) A .xp3 archive whose XP3 index contains startup.tjs (preferring data.xp3 / non-patch)
 *   3) A standalone KiriKiri .exe with an embedded XP3 archive containing startup.tjs
 */
public class KrkrGameScanner {
    private static final int MAX_DEPTH = 2;
    private static final byte[] XP3_MAGIC = {
        0x58, 0x50, 0x33, 0x0D, 0x0A, 0x20, 0x0A, 0x1A, (byte) 0x8B, 0x67, 0x01
    };
    private static final byte[] CHUNK_FILE = {'F', 'i', 'l', 'e'};
    private static final byte[] CHUNK_INFO = {'i', 'n', 'f', 'o'};
    private static final byte[] CHUNK_SEGM = {'s', 'e', 'g', 'm'};
    private static final int XP3_INDEX_ENCODE_MASK = 0x07;
    private static final int XP3_INDEX_ENCODE_RAW = 0;
    private static final int XP3_INDEX_ENCODE_ZLIB = 1;
    private static final int XP3_INDEX_CONTINUE = 0x80;
    private static final int MAX_INDEX_BYTES = 32 * 1024 * 1024;
    private static final long MAX_EXE_SCAN_BYTES = 64L * 1024 * 1024;

    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
        "extracted", "docs", "doc", "manual", "savedata", "save", "saves", "plugin", "plugins", "system"
    ));

    public static class Candidate {
        public final File gameDir;
        /** Relative archive/exe/subdir name (e.g. "data.xp3", "data", "game.exe"), or "" for gameDir itself. */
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

        File[] xp3Files = dir.listFiles((parent, name) -> name.toLowerCase(Locale.ENGLISH).endsWith(".xp3"));

        // 1) Primary (non-patch) .xp3 archive containing startup.tjs (e.g. data.xp3).
        // Prefer this over a data/ subfolder because many games ship a partial data/
        // directory (overrides/config) alongside the main data.xp3 archive.
        File primaryXp3 = pickEntryXp3(dir, xp3Files, false);
        if (primaryXp3 != null) {
            String entry = primaryXp3.getName();
            String key = KrkrGame.makeKey(dir, entry);
            return new Candidate(dir, entry, dir.getName(), existing != null && existing.contains(key));
        }

        // 2) Loose startup.tjs directly in dir
        if (hasStartupTjs(dir)) {
            String key = KrkrGame.makeKey(dir, "");
            return new Candidate(dir, "", dir.getName(), existing != null && existing.contains(key));
        }

        // 3) Loose startup.tjs in data/ subfolder (unpacked KiriKiri layout next to sound.xp3 etc.)
        File dataSubdir = findStartupSubdir(dir);
        if (dataSubdir != null) {
            String entry = dataSubdir.getName();
            String key = KrkrGame.makeKey(dir, entry);
            return new Candidate(dir, entry, dir.getName(), existing != null && existing.contains(key));
        }

        // 4) Patch .xp3 archive containing startup.tjs (fallback if no primary archive or loose startup.tjs)
        File patchXp3 = pickEntryXp3(dir, xp3Files, true);
        if (patchXp3 != null) {
            String entry = patchXp3.getName();
            String key = KrkrGame.makeKey(dir, entry);
            return new Candidate(dir, entry, dir.getName(), existing != null && existing.contains(key));
        }

        // 5) Self-contained KiriKiri .exe with embedded XP3 archive containing startup.tjs
        File[] exes = dir.listFiles((parent, name) -> {
            String lower = name.toLowerCase(Locale.ENGLISH);
            return lower.endsWith(".exe") && !lower.startsWith("unins") && !lower.startsWith("setup") &&
                   !lower.startsWith("crash") && !lower.startsWith("config") && !lower.startsWith("krkrconf");
        });
        if (exes != null && exes.length > 0) {
            Arrays.sort(exes, (a, b) -> Long.compare(b.length(), a.length()));
            for (File exe : exes) {
                if (exe.length() >= 256 * 1024 && xp3ContainsStartupTjs(exe)) {
                    String entry = exe.getName();
                    String key = KrkrGame.makeKey(dir, entry);
                    return new Candidate(dir, entry, dir.getName(), existing != null && existing.contains(key));
                }
            }
        }
        return null;
    }

    /** Returns the primary (non-patch) .xp3 archive containing startup.tjs in dir, or null. */
    public static File pickPrimaryXp3(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] xp3Files = dir.listFiles((parent, name) -> name.toLowerCase(Locale.ENGLISH).endsWith(".xp3"));
        return pickEntryXp3(dir, xp3Files, false);
    }

    /** Lists selectable relative launch entries in dir ("" represents dir itself). */
    public static List<String> listLaunchEntries(File dir) {
        List<String> entries = new ArrayList<>();
        if (dir == null || !dir.isDirectory()) return entries;

        Set<String> seen = new HashSet<>();
        String folderLower = dir.getName().toLowerCase(Locale.ENGLISH) + ".xp3";
        File[] xp3Files = dir.listFiles((parent, name) -> name.toLowerCase(Locale.ENGLISH).endsWith(".xp3"));
        List<File> orderedXp3 = new ArrayList<>();
        if (xp3Files != null) {
            for (File f : xp3Files) {
                if (f.isFile()) orderedXp3.add(f);
            }
            orderedXp3.sort((a, b) -> Integer.compare(archivePriority(a.getName(), folderLower),
                                                      archivePriority(b.getName(), folderLower)));
        }

        // Verified XP3 archives containing startup.tjs first.
        for (File f : orderedXp3) {
            if (xp3ContainsStartupTjs(f) && seen.add(f.getName())) {
                entries.add(f.getName());
            }
        }

        // Loose startup.tjs in root folder and data/ subfolder.
        if (hasStartupTjs(dir) && seen.add("")) {
            entries.add("");
        }
        File dataSubdir = findStartupSubdir(dir);
        if (dataSubdir != null && seen.add(dataSubdir.getName())) {
            entries.add(dataSubdir.getName());
        }

        // Embedded XP3 executables.
        File[] exes = dir.listFiles((parent, name) -> {
            String lower = name.toLowerCase(Locale.ENGLISH);
            return lower.endsWith(".exe") && !lower.startsWith("unins") && !lower.startsWith("setup") &&
                   !lower.startsWith("crash") && !lower.startsWith("config") && !lower.startsWith("krkrconf");
        });
        if (exes != null) {
            Arrays.sort(exes, (a, b) -> Long.compare(b.length(), a.length()));
            for (File exe : exes) {
                if (exe.length() >= 256 * 1024 && xp3ContainsStartupTjs(exe) && seen.add(exe.getName())) {
                    entries.add(exe.getName());
                }
            }
        }

        // Any remaining .xp3 archives (useful for encrypted-index archives).
        for (File f : orderedXp3) {
            if (seen.add(f.getName())) {
                entries.add(f.getName());
            }
        }
        return entries;
    }

    /** Returns true if target is a directory with startup.tjs or an XP3/EXE containing startup.tjs. */
    public static boolean isValidLaunchTarget(File target) {
        if (target == null) return false;
        if (target.isDirectory()) return hasStartupTjs(target);
        if (target.isFile()) return xp3ContainsStartupTjs(target);
        return false;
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

    private static File findStartupSubdir(File dir) {
        File data = new File(dir, "data");
        if (data.isDirectory() && hasStartupTjs(data)) return data;
        File[] subDirs = dir.listFiles(File::isDirectory);
        if (subDirs == null) return null;
        for (File sub : subDirs) {
            if (sub.getName().equalsIgnoreCase("data") && hasStartupTjs(sub)) return sub;
        }
        return null;
    }

    private static File pickEntryXp3(File dir, File[] xp3Files, boolean allowPatch) {
        if (xp3Files == null || xp3Files.length == 0) return null;
        List<File> ordered = new ArrayList<>();
        String folderLower = dir.getName().toLowerCase(Locale.ENGLISH) + ".xp3";
        for (File f : xp3Files) {
            if (f.isFile()) ordered.add(f);
        }
        if (ordered.isEmpty()) return null;

        // Sort so likely primary archives (data.xp3, <folder>.xp3, game.xp3, non-patch) are inspected first.
        ordered.sort((a, b) -> Integer.compare(archivePriority(a.getName(), folderLower),
                                               archivePriority(b.getName(), folderLower)));

        File patchMatch = null;
        for (File f : ordered) {
            if (xp3ContainsStartupTjs(f)) {
                String lower = f.getName().toLowerCase(Locale.ENGLISH);
                if (!lower.startsWith("patch")) return f;
                if (patchMatch == null) patchMatch = f;
            }
        }
        return allowPatch ? patchMatch : null;
    }

    private static int archivePriority(String fileName, String folderXp3Lower) {
        String lower = fileName.toLowerCase(Locale.ENGLISH);
        if (lower.equals("data.xp3")) return 0;
        if (lower.equals(folderXp3Lower) || lower.equals("game.xp3")) return 1;
        if (lower.equals("system.xp3") || lower.equals("script.xp3") || lower.equals("scenario.xp3")) return 2;
        if (lower.startsWith("patch")) return 5;
        if (lower.contains("sound") || lower.contains("voice") || lower.contains("bgm") ||
            lower.contains("se") || lower.contains("movie") || lower.contains("video")) return 4;
        return 3;
    }

    /**
     * Parses a standalone .xp3 or an .exe with an appended XP3 archive and returns true
     * iff its XP3 index contains a root-level startup.tjs entry (matching TVPCheckArchive).
     */
    public static boolean xp3ContainsStartupTjs(File file) {
        if (file == null || !file.isFile() || file.length() < XP3_MAGIC.length + 12) return false;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long fileLen = raf.length();
            long xp3Offset = findXp3Offset(raf, fileLen);
            if (xp3Offset < 0 || xp3Offset + 19 > fileLen) return false;

            raf.seek(xp3Offset + 11);
            for (int iter = 0; iter < 8; iter++) {
                if (raf.getFilePointer() + 8 > fileLen) return false;
                long indexRelOfs = readLE64(raf);
                long indexPos = xp3Offset + indexRelOfs;
                if (indexRelOfs < 0 || indexPos < 0 || indexPos + 9 > fileLen) return false;

                raf.seek(indexPos);
                int indexFlag = raf.readUnsignedByte();
                int encode = indexFlag & XP3_INDEX_ENCODE_MASK;
                byte[] indexData;

                if (encode == XP3_INDEX_ENCODE_ZLIB) {
                    if (raf.getFilePointer() + 16 > fileLen) return false;
                    long compSize = readLE64(raf);
                    long rawSize = readLE64(raf);
                    if (compSize < 0 || rawSize < 0 || compSize > MAX_INDEX_BYTES || rawSize > MAX_INDEX_BYTES ||
                        raf.getFilePointer() + compSize > fileLen) {
                        return false;
                    }
                    byte[] compressed = new byte[(int) compSize];
                    raf.readFully(compressed);
                    indexData = inflate(compressed, (int) rawSize);
                    if (indexData == null) return false;
                }
                else if (encode == XP3_INDEX_ENCODE_RAW) {
                    if (raf.getFilePointer() + 8 > fileLen) return false;
                    long rawSize = readLE64(raf);
                    if (rawSize < 0 || rawSize > MAX_INDEX_BYTES || raf.getFilePointer() + rawSize > fileLen) {
                        return false;
                    }
                    indexData = new byte[(int) rawSize];
                    if (rawSize > 0) raf.readFully(indexData);
                }
                else {
                    return false;
                }

                if (indexData.length > 0 && indexContainsStartupTjs(indexData)) {
                    return true;
                }
                if ((indexFlag & XP3_INDEX_CONTINUE) == 0) {
                    break;
                }
            }
        }
        catch (IOException ignored) {}
        return false;
    }

    private static long findXp3Offset(RandomAccessFile raf, long fileLen) throws IOException {
        byte[] head = new byte[XP3_MAGIC.length];
        raf.seek(0);
        raf.readFully(head);
        if (Arrays.equals(head, XP3_MAGIC)) return 0L;

        // Win32 PE executable ("MZ"): TVP scans 16-byte-aligned offsets starting at 16.
        if (head[0] != 0x4D || head[1] != 0x5A) return -1L;

        long scanLimit = Math.min(fileLen, MAX_EXE_SCAN_BYTES);
        byte[] buf = new byte[256 * 1024];
        long pos = 16L;
        raf.seek(pos);
        while (pos < scanLimit) {
            int toRead = (int) Math.min(buf.length, scanLimit - pos);
            int n = raf.read(buf, 0, toRead);
            if (n < XP3_MAGIC.length) break;
            for (int p = 0; p + XP3_MAGIC.length <= n; p += 16) {
                if (matchesAt(buf, p, XP3_MAGIC)) {
                    return pos + p;
                }
            }
            pos += n;
        }
        return -1L;
    }

    private static boolean indexContainsStartupTjs(byte[] data) {
        int pos = 0;
        int end = data.length;
        while (pos + 12 <= end) {
            boolean isFile = matchesAt(data, pos, CHUNK_FILE);
            long chunkSize = readLE64(data, pos + 4);
            pos += 12;
            if (chunkSize < 0 || chunkSize > end - pos) break;
            int chunkEnd = pos + (int) chunkSize;
            if (isFile && fileChunkIsStartupTjs(data, pos, chunkEnd)) {
                return true;
            }
            pos = chunkEnd;
        }
        return false;
    }

    private static boolean fileChunkIsStartupTjs(byte[] data, int start, int end) {
        int pos = start;
        while (pos + 12 <= end) {
            boolean isInfo = matchesAt(data, pos, CHUNK_INFO);
            long subSize = readLE64(data, pos + 4);
            pos += 12;
            if (subSize < 0 || subSize > end - pos) break;
            int subEnd = pos + (int) subSize;
            if (isInfo) {
                if (subSize < 22) return false;
                int nameLen = (data[pos + 20] & 0xFF) | ((data[pos + 21] & 0xFF) << 8);
                int byteLen = nameLen * 2;
                if (nameLen <= 0 || pos + 22 + byteLen > subEnd) return false;
                String name = new String(data, pos + 22, byteLen, StandardCharsets.UTF_16LE);
                name = name.replace('\\', '/').toLowerCase(Locale.ENGLISH);
                while (name.startsWith("./")) name = name.substring(2);
                while (name.startsWith("/")) name = name.substring(1);
                return name.equals("startup.tjs");
            }
            pos = subEnd;
        }
        return false;
    }

    private static byte[] inflate(byte[] compressed, int rawSize) {
        if (rawSize == 0) return new byte[0];
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            byte[] out = new byte[rawSize];
            int total = 0;
            while (total < rawSize && !inflater.finished()) {
                int n = inflater.inflate(out, total, rawSize - total);
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break;
                }
                total += n;
            }
            return total == rawSize ? out : null;
        }
        catch (DataFormatException e) {
            return null;
        }
        finally {
            inflater.end();
        }
    }

    private static boolean matchesAt(byte[] buf, int offset, byte[] pattern) {
        for (int i = 0; i < pattern.length; i++) {
            if (buf[offset + i] != pattern[i]) return false;
        }
        return true;
    }

    private static long readLE64(RandomAccessFile raf) throws IOException {
        byte[] b = new byte[8];
        raf.readFully(b);
        return readLE64(b, 0);
    }

    private static long readLE64(byte[] b, int o) {
        return (b[o] & 0xFFL)
            | ((b[o + 1] & 0xFFL) << 8)
            | ((b[o + 2] & 0xFFL) << 16)
            | ((b[o + 3] & 0xFFL) << 24)
            | ((b[o + 4] & 0xFFL) << 32)
            | ((b[o + 5] & 0xFFL) << 40)
            | ((b[o + 6] & 0xFFL) << 48)
            | ((b[o + 7] & 0xFFL) << 56);
    }

    private static int readLE32(byte[] b, int o) {
        return (b[o] & 0xFF)
            | ((b[o + 1] & 0xFF) << 8)
            | ((b[o + 2] & 0xFF) << 16)
            | ((b[o + 3] & 0xFF) << 24);
    }

    private static final class Xp3ImageCandidate {
        final File archive;
        final long xp3Offset;
        final int score;
        final long origSize;
        final long[] segOffsets;
        final long[] segOrigSizes;
        final long[] segCompSizes;
        final int[] segFlags;

        Xp3ImageCandidate(File archive, long xp3Offset, int score, long origSize,
                          long[] segOffsets, long[] segOrigSizes, long[] segCompSizes, int[] segFlags) {
            this.archive = archive;
            this.xp3Offset = xp3Offset;
            this.score = score;
            this.origSize = origSize;
            this.segOffsets = segOffsets;
            this.segOrigSizes = segOrigSizes;
            this.segCompSizes = segCompSizes;
            this.segFlags = segFlags;
        }
    }

    /**
     * Scans standard .xp3 archives (or an appended-XP3 .exe) in gameDir and extracts the
     * best-matching title/cover PNG/JPEG/WebP/BMP image bytes, or null if none is readable.
     */
    public static byte[] extractCoverFromXp3(File gameDir) {
        if (gameDir == null || !gameDir.isDirectory()) return null;

        List<File> archives = new ArrayList<>();
        File[] xp3s = gameDir.listFiles((d, name) -> name.toLowerCase(Locale.ENGLISH).endsWith(".xp3"));
        if (xp3s != null) {
            for (File f : xp3s) {
                if (!f.isFile()) continue;
                String lower = f.getName().toLowerCase(Locale.ENGLISH);
                if (lower.contains("sound") || lower.contains("voice") || lower.contains("bgm") ||
                    lower.contains("se.") || lower.contains("movie") || lower.contains("video")) {
                    continue;
                }
                archives.add(f);
            }
            archives.sort((a, b) -> Integer.compare(coverArchivePriority(a.getName()), coverArchivePriority(b.getName())));
        }

        if (archives.isEmpty()) {
            File[] exes = gameDir.listFiles((d, name) -> {
                String lower = name.toLowerCase(Locale.ENGLISH);
                return lower.endsWith(".exe") && !lower.startsWith("unins") && !lower.startsWith("setup") &&
                       !lower.startsWith("crash") && !lower.startsWith("config") && !lower.startsWith("krkrconf");
            });
            if (exes != null && exes.length > 0) {
                Arrays.sort(exes, (a, b) -> Long.compare(b.length(), a.length()));
                if (exes[0].length() >= 256 * 1024) archives.add(exes[0]);
            }
        }

        List<Xp3ImageCandidate> candidates = new ArrayList<>();
        int maxArchives = Math.min(archives.size(), 6);
        for (int i = 0; i < maxArchives; i++) {
            collectXp3ImageCandidates(archives.get(i), candidates);
            // If we already found a strong title/cover hit in a primary archive, stop scanning others.
            for (Xp3ImageCandidate c : candidates) {
                if (c.score >= 120) {
                    maxArchives = 0;
                    break;
                }
            }
        }

        if (candidates.isEmpty()) return null;
        candidates.sort((a, b) -> {
            int cmp = Integer.compare(b.score, a.score);
            return cmp != 0 ? cmp : Long.compare(b.origSize, a.origSize);
        });

        int limit = Math.min(candidates.size(), 6);
        for (int i = 0; i < limit; i++) {
            byte[] data = readXp3Candidate(candidates.get(i));
            if (data != null && hasValidImageMagic(data)) {
                return data;
            }
        }
        return null;
    }

    private static int coverArchivePriority(String fileName) {
        String lower = fileName.toLowerCase(Locale.ENGLISH);
        if (lower.equals("image.xp3") || lower.equals("bgimage.xp3") || lower.equals("cg.xp3")) return 0;
        if (lower.equals("data.xp3") || lower.equals("game.xp3")) return 1;
        if (lower.equals("system.xp3") || lower.equals("fgimage.xp3") || lower.equals("evimage.xp3")) return 2;
        if (lower.startsWith("patch")) return 4;
        return 3;
    }

    private static void collectXp3ImageCandidates(File file, List<Xp3ImageCandidate> out) {
        if (file == null || !file.isFile() || file.length() < XP3_MAGIC.length + 12) return;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long fileLen = raf.length();
            long xp3Offset = findXp3Offset(raf, fileLen);
            if (xp3Offset < 0 || xp3Offset + 19 > fileLen) return;

            raf.seek(xp3Offset + 11);
            for (int iter = 0; iter < 8; iter++) {
                if (raf.getFilePointer() + 8 > fileLen) return;
                long indexRelOfs = readLE64(raf);
                long indexPos = xp3Offset + indexRelOfs;
                if (indexRelOfs < 0 || indexPos < 0 || indexPos + 9 > fileLen) return;

                raf.seek(indexPos);
                int indexFlag = raf.readUnsignedByte();
                int encode = indexFlag & XP3_INDEX_ENCODE_MASK;
                byte[] indexData;

                if (encode == XP3_INDEX_ENCODE_ZLIB) {
                    if (raf.getFilePointer() + 16 > fileLen) return;
                    long compSize = readLE64(raf);
                    long rawSize = readLE64(raf);
                    if (compSize < 0 || rawSize < 0 || compSize > MAX_INDEX_BYTES || rawSize > MAX_INDEX_BYTES ||
                        raf.getFilePointer() + compSize > fileLen) {
                        return;
                    }
                    byte[] compressed = new byte[(int) compSize];
                    raf.readFully(compressed);
                    indexData = inflate(compressed, (int) rawSize);
                    if (indexData == null) return;
                }
                else if (encode == XP3_INDEX_ENCODE_RAW) {
                    if (raf.getFilePointer() + 8 > fileLen) return;
                    long rawSize = readLE64(raf);
                    if (rawSize < 0 || rawSize > MAX_INDEX_BYTES || raf.getFilePointer() + rawSize > fileLen) {
                        return;
                    }
                    indexData = new byte[(int) rawSize];
                    if (rawSize > 0) raf.readFully(indexData);
                }
                else {
                    return;
                }

                if (indexData.length > 0) {
                    scanIndexForImages(file, xp3Offset, indexData, out);
                }
                if ((indexFlag & XP3_INDEX_CONTINUE) == 0) break;
            }
        }
        catch (IOException ignored) {}
    }

    private static void scanIndexForImages(File archive, long xp3Offset, byte[] data, List<Xp3ImageCandidate> out) {
        int pos = 0;
        int end = data.length;
        while (pos + 12 <= end) {
            boolean isFile = matchesAt(data, pos, CHUNK_FILE);
            long chunkSize = readLE64(data, pos + 4);
            pos += 12;
            if (chunkSize < 0 || chunkSize > end - pos) break;
            int chunkEnd = pos + (int) chunkSize;
            if (isFile) {
                parseFileChunkForImage(archive, xp3Offset, data, pos, chunkEnd, out);
            }
            pos = chunkEnd;
        }
    }

    private static void parseFileChunkForImage(File archive, long xp3Offset, byte[] data, int start, int end,
                                               List<Xp3ImageCandidate> out) {
        String name = null;
        long origSize = -1;
        int segStart = -1;
        int segSize = 0;

        int pos = start;
        while (pos + 12 <= end) {
            boolean isInfo = matchesAt(data, pos, CHUNK_INFO);
            boolean isSegm = !isInfo && matchesAt(data, pos, CHUNK_SEGM);
            long subSize = readLE64(data, pos + 4);
            pos += 12;
            if (subSize < 0 || subSize > end - pos) break;
            int subEnd = pos + (int) subSize;
            if (isInfo && subSize >= 22) {
                origSize = readLE64(data, pos + 4);
                int nameLen = (data[pos + 20] & 0xFF) | ((data[pos + 21] & 0xFF) << 8);
                int byteLen = nameLen * 2;
                if (nameLen > 0 && pos + 22 + byteLen <= subEnd) {
                    name = new String(data, pos + 22, byteLen, StandardCharsets.UTF_16LE);
                }
            }
            else if (isSegm && subSize >= 28 && subSize <= 28 * 16) {
                segStart = pos;
                segSize = (int) subSize;
            }
            pos = subEnd;
        }

        if (name == null || segStart < 0 || origSize < 12 * 1024 || origSize > 8 * 1024 * 1024) return;
        int score = scoreCoverImagePath(name, origSize);
        if (score <= 0) return;

        int segCount = segSize / 28;
        if (segCount <= 0) return;
        long[] offsets = new long[segCount];
        long[] origSizes = new long[segCount];
        long[] compSizes = new long[segCount];
        int[] flags = new int[segCount];
        for (int i = 0; i < segCount; i++) {
            int p = segStart + i * 28;
            flags[i] = readLE32(data, p);
            offsets[i] = readLE64(data, p + 4);
            origSizes[i] = readLE64(data, p + 12);
            compSizes[i] = readLE64(data, p + 20);
        }
        out.add(new Xp3ImageCandidate(archive, xp3Offset, score, origSize, offsets, origSizes, compSizes, flags));
    }

    public static int scoreCoverImagePath(String rawPath, long sizeBytes) {
        String path = rawPath.replace('\\', '/').toLowerCase(Locale.ENGLISH);
        while (path.startsWith("./")) path = path.substring(2);
        while (path.startsWith("/")) path = path.substring(1);

        if (!(path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
              path.endsWith(".webp") || path.endsWith(".bmp"))) {
            return 0;
        }

        int slash = path.lastIndexOf('/');
        String base = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = base.lastIndexOf('.');
        String stem = dot >= 0 ? base.substring(0, dot) : base;

        // Skip UI widgets, masks, cursors, font sheets, rules, and tiny sprites
        if (stem.contains("mask") || stem.contains("cursor") || stem.contains("font") ||
            stem.contains("btn") || stem.contains("button") || stem.contains("slider") ||
            stem.contains("scroll") || stem.contains("gauge") || stem.contains("arrow") ||
            stem.contains("check") || stem.contains("radio") || stem.contains("frame") ||
            stem.contains("window") || stem.contains("msg") || stem.contains("message") ||
            stem.contains("dialog") || stem.contains("shadow") || stem.contains("rule") ||
            stem.contains("trans") || stem.contains("icon") || stem.contains("part") ||
            stem.contains("thumb") || stem.contains("white") || stem.contains("black") ||
            path.startsWith("rule/") || path.contains("/rule/")) {
            return 0;
        }

        int score = 0;
        if (stem.equals("title") || stem.equals("title_bg") || stem.equals("titlebg") ||
            stem.equals("bg_title") || stem.equals("title01") || stem.equals("title1") ||
            stem.equals("title0") || stem.equals("title_base") || stem.equals("cover") ||
            stem.equals("jacket") || stem.equals("package") || stem.equals("top_bg") ||
            stem.equals("op_bg")) {
            score = 130;
        }
        else if (stem.startsWith("title") || stem.contains("_title") || stem.contains("title_") ||
                 stem.contains("cover") || stem.contains("package") || stem.contains("opening") ||
                 stem.contains("mainmenu")) {
            score = 100;
        }
        else if (path.contains("title") || path.contains("cover")) {
            score = 80;
        }
        else if (path.contains("bgimage/") || path.contains("evimage/") || path.contains("cg/") ||
                 path.contains("event/") || path.contains("still/")) {
            score = 50;
        }
        else if (sizeBytes >= 60 * 1024) {
            score = 25;
        }

        if (score > 0 && sizeBytes >= 80 * 1024 && sizeBytes <= 2 * 1024 * 1024) {
            score += 15;
        }
        return score;
    }

    private static byte[] readXp3Candidate(Xp3ImageCandidate c) {
        try (RandomAccessFile raf = new RandomAccessFile(c.archive, "r")) {
            long fileLen = raf.length();
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(c.origSize, 2 * 1024 * 1024));
            for (int i = 0; i < c.segOffsets.length; i++) {
                long pos = c.xp3Offset + c.segOffsets[i];
                int encode = c.segFlags[i] & XP3_INDEX_ENCODE_MASK;
                long readLen = encode == XP3_INDEX_ENCODE_ZLIB ? c.segCompSizes[i] : c.segOrigSizes[i];
                if (pos < 0 || readLen <= 0 || readLen > 8 * 1024 * 1024 || pos + readLen > fileLen) {
                    return null;
                }
                byte[] buf = new byte[(int) readLen];
                raf.seek(pos);
                raf.readFully(buf);
                if (encode == XP3_INDEX_ENCODE_ZLIB) {
                    if (c.segOrigSizes[i] <= 0 || c.segOrigSizes[i] > 8 * 1024 * 1024) return null;
                    byte[] inflated = inflate(buf, (int) c.segOrigSizes[i]);
                    if (inflated == null) return null;
                    out.write(inflated);
                }
                else if (encode == XP3_INDEX_ENCODE_RAW) {
                    out.write(buf);
                }
                else {
                    return null;
                }
            }
            return out.toByteArray();
        }
        catch (IOException e) {
            return null;
        }
    }

    public static boolean hasValidImageMagic(byte[] data) {
        if (data == null || data.length < 12) return false;
        // PNG
        if ((data[0] & 0xFF) == 0x89 && data[1] == 0x50 && data[2] == 0x4E && data[3] == 0x47) return true;
        // JPEG
        if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF) return true;
        // WebP (RIFF....WEBP)
        if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F' &&
            data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') return true;
        // BMP
        if (data[0] == 'B' && data[1] == 'M') return true;
        return false;
    }
}
