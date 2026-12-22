package com.winlator.core;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java Enigma Virtual Box (EVB) virtual filesystem reader & unpacker.
 * Supports modern (v7-v11+ external/PE tree) and legacy (v4-v6 inline PE tree)
 * archives as well as chunked aPLib-compressed and stored files.
 */
public class EvbUnpacker {
    private static final int MAX_DEPTH = 2;
    private static final long MIN_EVB_EXE_SIZE = 2 * 1024 * 1024;
    private static final long MIN_EVB_EXT_SIZE = 64 * 1024;
    private static final int NODE_TYPE_MAIN = 0;
    private static final int NODE_TYPE_FILE = 2;
    private static final int NODE_TYPE_FOLDER = 3;
    private static final int OPTIONAL_FILE_SIZE = 53;
    private static final int OPTIONAL_LEGACY_FILE_SIZE = 49;

    public static class Candidate {
        public final File gameDir;
        public final List<File> evbFiles;
        public final String name;
        public final String engineLabel;
        /**
         * The folder also holds a loose copy of the game (often partial, with
         * placeholder files) or the game is already in the list: the packed
         * files replace the loose ones, as they win on Windows.
         */
        public boolean overLooseGame;

        Candidate(File gameDir, List<File> evbFiles, String name, String engineLabel) {
            this.gameDir = gameDir;
            this.evbFiles = evbFiles;
            this.name = name;
            this.engineLabel = engineLabel;
        }
    }

    public interface ProgressListener {
        void onProgress(int extractedFiles, int totalFiles, long bytesDone, long totalBytes);
    }

    public static class FileEntry {
        public final String path;
        public final long offset;
        public final long originalSize;
        public final long storedSize;
        /** An empty folder: games expect folders such as Save to be there. */
        public final boolean directory;

        FileEntry(String path, long offset, long originalSize, long storedSize) {
            this(path, offset, originalSize, storedSize, false);
        }

        FileEntry(String path, long offset, long originalSize, long storedSize, boolean directory) {
            this.path = path;
            this.offset = offset;
            this.originalSize = originalSize;
            this.storedSize = storedSize;
            this.directory = directory;
        }
    }

    private static class RawNode {
        final int type;
        final String name;
        final int objectsCount;
        final long originalSize;
        final long storedSize;
        final long offset;

        RawNode(int type, String name, int objectsCount, long originalSize, long storedSize, long offset) {
            this.type = type;
            this.name = name;
            this.objectsCount = objectsCount;
            this.originalSize = originalSize;
            this.storedSize = storedSize;
            this.offset = offset;
        }
    }

    private static class ParseResult {
        final int rootObjectsCount;
        final List<RawNode> nodes;

        ParseResult(int rootObjectsCount, List<RawNode> nodes) {
            this.rootObjectsCount = rootObjectsCount;
            this.nodes = nodes;
        }
    }

    /**
     * Scans root (up to MAX_DEPTH) for folders containing an Enigma Virtual Box .exe
     * that packs a supported Native Game (RPG Maker XP/VX/Ace/MV/MZ, NW.js, TyranoScript, Electron),
     * skipping any folder in skipDirs (already detected as loose/zip/asar/RGSS).
     */
    public static List<Candidate> scan(File root, Set<String> skipDirs) {
        List<Candidate> results = new ArrayList<>();
        if (root != null && root.isDirectory()) {
            scanDir(root, 0, skipDirs, results);
            results.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        }
        return results;
    }

    private static void scanDir(File dir, int depth, Set<String> skipDirs, List<Candidate> results) {
        String abs = dir.getAbsolutePath();
        if (skipDirs != null && skipDirs.contains(abs)) return;

        Candidate candidate = detect(dir);
        if (candidate != null) {
            results.add(candidate);
            return;
        }
        if (depth >= MAX_DEPTH) return;

        File[] subDirs = dir.listFiles(File::isDirectory);
        if (subDirs == null) return;
        Arrays.sort(subDirs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File subDir : subDirs) {
            if (subDir.getName().startsWith(".") || subDir.getName().equalsIgnoreCase("extracted")) continue;
            scanDir(subDir, depth + 1, skipDirs, results);
        }
    }

    public static Candidate detect(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] children = dir.listFiles(File::isFile);
        if (children == null || children.length == 0) return null;

        Arrays.sort(children, (a, b) -> Long.compare(b.length(), a.length()));
        List<File> evbFiles = new ArrayList<>();
        for (File file : children) {
            String lower = file.getName().toLowerCase(Locale.ENGLISH);
            if (lower.endsWith(".exe")) {
                if (file.length() < MIN_EVB_EXE_SIZE) continue;
                if (lower.startsWith("unins") || lower.startsWith("setup") ||
                    lower.startsWith("crash") || lower.startsWith("nwjc") || lower.startsWith("notification_helper")) {
                    continue;
                }
                if (hasEvbHeader(file)) evbFiles.add(file);
            }
            else if (file.length() >= MIN_EVB_EXT_SIZE && startsWithEvbMagic(file)) {
                evbFiles.add(file);
            }
        }
        if (evbFiles.isEmpty()) return null;

        String engineLabel = peekGameEngine(evbFiles, dir);
        if (engineLabel != null) {
            return new Candidate(dir, evbFiles, dir.getName(), engineLabel + " - Enigma VB");
        }
        return null;
    }

    private static boolean startsWithEvbMagic(File file) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            if (raf.length() < 80) return false;
            return raf.read() == 'E' && raf.read() == 'V' && raf.read() == 'B' && raf.read() == 0;
        }
        catch (Exception e) {
            return false;
        }
    }

    private static boolean hasEvbHeader(File file) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            return findEvbMagicOffset(raf) >= 0;
        }
        catch (Exception e) {
            return false;
        }
    }

    /** Fast metadata-only peek across one or more EVB files (.exe + external .dat packages). */
    public static String peekGameEngine(List<File> evbFiles) {
        return peekGameEngine(evbFiles, null);
    }

    /** gameDir: loose files there count too (the package can hold only js/ and data/ next to a loose index.html) */
    public static String peekGameEngine(List<File> evbFiles, File gameDir) {
        Map<String, File> fileOwners = new HashMap<>();
        Map<String, FileEntry> byLower = new HashMap<>();
        boolean hasRgss3a = false, hasRgss2a = false, hasRgssad = false;

        for (File evbFile : evbFiles) {
            try (RandomAccessFile raf = new RandomAccessFile(evbFile, "r")) {
                List<FileEntry> entries = readEntries(raf);
                if (entries == null || entries.isEmpty()) continue;
                for (FileEntry e : entries) {
                    if (e.directory) continue;
                    String lower = e.path.toLowerCase(Locale.ENGLISH);
                    byLower.put(lower, e);
                    fileOwners.put(lower, evbFile);
                    if (!lower.contains("/")) {
                        if (lower.endsWith(".rgss3a")) hasRgss3a = true;
                        else if (lower.endsWith(".rgss2a")) hasRgss2a = true;
                        else if (lower.endsWith(".rgssad")) hasRgssad = true;
                    }
                }
            }
            catch (Exception ignored) {}
        }
        if (byLower.isEmpty()) return null;
        if (gameDir != null) {
            for (String loose : new String[]{"index.html", "www/index.html"}) {
                if (!byLower.containsKey(loose) && new File(gameDir, loose).isFile()) {
                    byLower.put(loose, new FileEntry(loose, 0, 0, 0));
                }
            }
        }

        if ((byLower.containsKey("www/js/rpg_core.js") && byLower.containsKey("www/index.html")) ||
            (byLower.containsKey("js/rpg_core.js") && byLower.containsKey("index.html"))) {
            return "RPG Maker MV";
        }
        if (byLower.containsKey("js/rmmz_core.js") && byLower.containsKey("index.html")) {
            return "RPG Maker MZ";
        }
        if (byLower.containsKey("tyrano/libs.js") || byLower.containsKey("html/tyrano/libs.js")) {
            return "TyranoScript";
        }
        if (byLower.containsKey("resources/app.asar")) {
            return "Electron";
        }
        if (byLower.containsKey("data/scripts.rvdata2") || hasRgss3a) {
            return "RPG Maker VX Ace";
        }
        if (byLower.containsKey("data/scripts.rvdata") || hasRgss2a) {
            return "RPG Maker VX";
        }
        if (byLower.containsKey("data/scripts.rxdata") || hasRgssad) {
            return "RPG Maker XP";
        }
        FileEntry gameIni = byLower.get("game.ini");
        if (gameIni != null && gameIni.originalSize > 0 && gameIni.originalSize < 128 * 1024) {
            File owner = fileOwners.get("game.ini");
            if (owner != null) {
                try (RandomAccessFile raf = new RandomAccessFile(owner, "r")) {
                    byte[] iniBytes = readEntryBytes(raf, gameIni);
                    if (iniBytes != null) {
                        String ini = new String(iniBytes, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ENGLISH);
                        if (ini.contains("rgss3") || ini.contains(".rvdata2")) return "RPG Maker VX Ace";
                        if (ini.contains("rgss2") || ini.contains(".rvdata")) return "RPG Maker VX";
                        if (ini.contains("rgss1") || ini.contains(".rxdata")) return "RPG Maker XP";
                    }
                }
                catch (Exception ignored) {}
            }
        }
        if (byLower.containsKey("package.json")) {
            return "NW.js";
        }
        return null;
    }

    /**
     * Extracts all virtual filesystem entries across one or more EVB packages into outDir
     * with combined progress. Existing files in outDir are never overwritten.
     */
    public static int extractAll(List<File> evbFiles, File outDir, ProgressListener listener) throws IOException {
        return extractAll(evbFiles, outDir, false, listener);
    }

    /**
     * replaceGameFiles: an existing file that differs in size from the packed one
     * is replaced, save files excepted; otherwise existing files are kept.
     */
    public static int extractAll(List<File> evbFiles, File outDir, boolean replaceGameFiles, ProgressListener listener) throws IOException {
        List<File> validFiles = new ArrayList<>();
        List<List<FileEntry>> allEntries = new ArrayList<>();
        int totalFiles = 0;
        long totalBytes = 0;

        for (File evbFile : evbFiles) {
            try (RandomAccessFile raf = new RandomAccessFile(evbFile, "r")) {
                List<FileEntry> entries = readEntries(raf);
                if (entries == null || entries.isEmpty()) continue;
                validFiles.add(evbFile);
                allEntries.add(entries);
                totalFiles += entries.size();
                for (FileEntry e : entries) totalBytes += e.originalSize;
            }
        }
        if (totalFiles == 0) {
            throw new IOException("No Enigma Virtual Box filesystems found");
        }

        String canonicalRoot = outDir.getCanonicalPath();
        if (!canonicalRoot.endsWith(File.separator)) canonicalRoot += File.separator;

        byte[] ioBuf = new byte[256 * 1024];
        int extracted = 0;
        long bytesDone = 0;

        for (int fIdx = 0; fIdx < validFiles.size(); fIdx++) {
            File evbFile = validFiles.get(fIdx);
            List<FileEntry> entries = allEntries.get(fIdx);
            try (RandomAccessFile raf = new RandomAccessFile(evbFile, "r")) {
                for (FileEntry entry : entries) {
                    File target = new File(outDir, entry.path);
                    String canonicalTarget = target.getCanonicalPath();
                    if (!canonicalTarget.startsWith(canonicalRoot)) {
                        bytesDone += entry.originalSize;
                        continue;
                    }

                    if (entry.directory) {
                        if (!target.isDirectory()) target.mkdirs();
                    }
                    else if (!target.exists()) {
                        File parent = target.getParentFile();
                        if (parent != null && !parent.isDirectory()) parent.mkdirs();
                        extractEntry(raf, entry, target, ioBuf);
                    }
                    else if (replaceGameFiles && target.isFile() && target.length() != entry.originalSize && !isSaveFile(entry.path)) {
                        File tmp = new File(target.getPath() + ".evbtmp");
                        extractEntry(raf, entry, tmp, ioBuf);
                        if (!tmp.renameTo(target)) {
                            tmp.delete();
                            throw new IOException("Cannot replace " + target);
                        }
                    }

                    extracted++;
                    bytesDone += entry.originalSize;
                    if (listener != null) {
                        listener.onProgress(extracted, totalFiles, bytesDone, totalBytes);
                    }
                }
            }
        }
        return extracted;
    }

    private static boolean isSaveFile(String path) {
        String lower = path.replace('\\', '/').toLowerCase(Locale.ENGLISH);
        if (lower.startsWith("save/") || lower.contains("/save/")) return true;
        String name = lower.substring(lower.lastIndexOf('/') + 1);
        return name.startsWith("save") || name.endsWith(".rpgsave") || name.endsWith(".rmmzsave") || name.endsWith(".sav");
    }

    /**
     * Extracts all virtual filesystem entries from a single Enigma Virtual Box file into outDir.
     * Existing files in outDir are never overwritten (preserving existing save files).
     */
    public static int extract(File exeFile, File outDir, ProgressListener listener) throws IOException {
        return extractAll(java.util.Collections.singletonList(exeFile), outDir, listener);
    }

    /**
     * Writes the game's own program, as it was before Enigma Virtual Box packed
     * it, to out. The packed exe is that program followed by two sections,
     * .enigma1 (the files) and .enigma2 (the loader); the packer only changed
     * a few header fields, and .enigma1 starts with the TLS directory it put in
     * place of the program's, followed by the original import, relocation and
     * resource directories. Returns false, writing nothing, when the file
     * doesn't look like that (another packer version or a 64-bit program).
     */
    public static boolean restoreMainExe(File packed, File out) {
        try (RandomAccessFile raf = new RandomAccessFile(packed, "r")) {
            byte[] head = new byte[(int)Math.min(0x1000, raf.length())];
            raf.readFully(head);
            if (head.length < 0x200 || head[0] != 'M' || head[1] != 'Z') return false;
            int pe = readInt(head, 0x3c);
            if (pe <= 0 || pe + 24 > head.length || readInt(head, pe) != 0x4550) return false;
            int sectionCount = readShort(head, pe + 6);
            int optionalSize = readShort(head, pe + 20);
            int optional = pe + 24;
            int magic = readShort(head, optional);
            if (magic != 0x10b && magic != 0x20b) return false;
            boolean pe64 = magic == 0x20b;
            int directories = optional + (pe64 ? 112 : 96);
            // the packer's info block starts with its TLS directory and callback list,
            // both wider in 64-bit programs; the saved directories follow them
            int saved = pe64 ? 0x6c : 0x50;
            int sections = optional + optionalSize;
            if (sections + 40 * sectionCount > head.length) return false;

            int enigma = -1;
            for (int i = 0; i < sectionCount; i++) {
                String name = new String(head, sections + 40 * i, 8, StandardCharsets.ISO_8859_1).replace("\0", "");
                if (name.equals(".enigma1")) {
                    enigma = i;
                    break;
                }
            }
            // the packer's sections come last: .enigma1, .enigma2
            if (enigma <= 0 || enigma + 2 != sectionCount) return false;
            int enigmaRva = readInt(head, sections + 40 * enigma + 12);
            long enigmaOffset = readInt(head, sections + 40 * enigma + 20) & 0xffffffffL;

            byte[] info = new byte[0xa0];
            raf.seek(enigmaOffset);
            raf.readFully(info);
            // the resource directory is left alone: it must read the same in both places
            if (readInt(info, saved + 0x18) != readInt(head, directories + 16) || readInt(info, saved + 0x1c) != readInt(head, directories + 20)) return false;

            int last = sections + 40 * (enigma - 1);
            long end = (readInt(head, last + 20) & 0xffffffffL) + (readInt(head, last + 16) & 0xffffffffL);
            if (end <= head.length || end > enigmaOffset || end > 256L * 1024 * 1024) return false;
            byte[] image = new byte[(int)end];
            raf.seek(0);
            raf.readFully(image);

            int importRva = readInt(info, saved), importSize = readInt(info, saved + 4);
            int relocRva = readInt(info, saved + 8), relocSize = readInt(info, saved + 12);
            if (importRva <= 0 || importRva >= enigmaRva || relocRva < 0 || relocRva >= enigmaRva) return false;
            writeInt(image, directories + 8, importRva);
            writeInt(image, directories + 12, importSize);
            writeInt(image, directories + 40, relocRva);
            writeInt(image, directories + 44, relocSize);

            // TLS: the packer's directory is the start of .enigma1; the program's
            // own, with the same data addresses, is still in its sections
            int tlsRva = readInt(image, directories + 72);
            if (tlsRva >= enigmaRva) {
                int found = indexOf(image, Arrays.copyOf(info, pe64 ? 24 : 12), 0x400);
                int rva = found >= 0 ? offsetToRva(image, sections, enigma, found) : -1;
                writeInt(image, directories + 72, rva > 0 ? rva : 0);
                writeInt(image, directories + 76, rva > 0 ? (pe64 ? 0x28 : 0x18) : 0);
            }

            int headersSize = Integer.MAX_VALUE;
            int pdata = -1;
            for (int i = 0; i < enigma; i++) {
                int raw = readInt(image, sections + 40 * i + 20);
                if (raw > 0) headersSize = Math.min(headersSize, raw);
                String name = new String(image, sections + 40 * i, 8, StandardCharsets.ISO_8859_1).replace("\0", "");
                if (name.equals(".pdata")) pdata = i;
            }
            // 64-bit unwind data: the packer's table lives in its own sections,
            // the program's is the .pdata section
            if (pe64 && readInt(image, directories + 24) >= enigmaRva) {
                writeInt(image, directories + 24, pdata >= 0 ? readInt(image, sections + 40 * pdata + 12) : 0);
                writeInt(image, directories + 28, pdata >= 0 ? readInt(image, sections + 40 * pdata + 8) / 12 * 12 : 0);
            }
            // anything else still pointing into the packer's sections is dropped
            int directoryCount = Math.min(16, (sections - directories) / 8);
            for (int i = 0; i < directoryCount; i++) {
                if ((readInt(image, directories + 8 * i) & 0xffffffffL) >= (enigmaRva & 0xffffffffL)) {
                    writeInt(image, directories + 8 * i, 0);
                    writeInt(image, directories + 8 * i + 4, 0);
                }
            }
            writeShort(image, pe + 6, enigma);
            writeInt(image, optional + 56, enigmaRva); // SizeOfImage: up to where the packer's sections began
            if (headersSize != Integer.MAX_VALUE) writeInt(image, optional + 60, headersSize);
            Arrays.fill(image, sections + 40 * enigma, sections + 40 * sectionCount, (byte)0);

            File temp = new File(out.getPath() + ".part");
            try (FileOutputStream output = new FileOutputStream(temp)) {
                output.write(image);
            }
            if (!temp.renameTo(out)) {
                temp.delete();
                return false;
            }
            return true;
        }
        catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static int readShort(byte[] data, int offset) {
        return (data[offset] & 0xff) | (data[offset + 1] & 0xff) << 8;
    }

    private static int readInt(byte[] data, int offset) {
        return (data[offset] & 0xff) | (data[offset + 1] & 0xff) << 8 | (data[offset + 2] & 0xff) << 16 | (data[offset + 3] & 0xff) << 24;
    }

    private static void writeShort(byte[] data, int offset, int value) {
        data[offset] = (byte)value;
        data[offset + 1] = (byte)(value >> 8);
    }

    private static void writeInt(byte[] data, int offset, int value) {
        for (int i = 0; i < 4; i++) data[offset + i] = (byte)(value >> (8 * i));
    }

    private static int indexOf(byte[] data, byte[] pattern, int from) {
        outer:
        for (int i = from; i <= data.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) if (data[i + j] != pattern[j]) continue outer;
            return i;
        }
        return -1;
    }

    private static int offsetToRva(byte[] image, int sections, int count, int offset) {
        for (int i = 0; i < count; i++) {
            int s = sections + 40 * i;
            int rva = readInt(image, s + 12), rawSize = readInt(image, s + 16), raw = readInt(image, s + 20);
            if (offset >= raw && offset < raw + rawSize) return rva + offset - raw;
        }
        return -1;
    }

    private static void extractEntry(RandomAccessFile raf, FileEntry entry, File target, byte[] ioBuf) throws IOException {
        raf.seek(entry.offset);
        if (entry.storedSize == 0 && entry.originalSize == 0) {
            try (FileOutputStream fos = new FileOutputStream(target)) {
                // empty file
            }
            return;
        }

        if (entry.originalSize == entry.storedSize) {
            try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(target), ioBuf.length)) {
                long remaining = entry.storedSize;
                while (remaining > 0) {
                    int n = raf.read(ioBuf, 0, (int) Math.min(ioBuf.length, remaining));
                    if (n <= 0) throw new IOException("Unexpected EOF extracting " + entry.path);
                    out.write(ioBuf, 0, n);
                    remaining -= n;
                }
            }
        }
        else {
            // Compressed EVB file: EVB_CHUNK_BLOCK header + chunk table (12-byte tuples, uint32 chunkSize first)
            long chunkBlockSize = readUInt32LE(raf);
            raf.skipBytes(4); // padding
            if (chunkBlockSize < 8 || chunkBlockSize > entry.storedSize) {
                throw new IOException("Invalid EVB chunk block in " + entry.path);
            }
            int tableBytes = (int) (chunkBlockSize - 8);
            byte[] table = new byte[tableBytes];
            raf.readFully(table);

            int numInts = tableBytes / 4;
            List<Integer> chunkSizes = new ArrayList<>();
            for (int i = 0; i < numInts; i += 3) {
                int csize = getInt32LE(table, i * 4);
                if (csize > 0) chunkSizes.add(csize);
            }

            long remainingCompressed = entry.storedSize - chunkBlockSize;
            try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(target), 65536)) {
                for (int csize : chunkSizes) {
                    if (remainingCompressed <= 0) break;
                    int toRead = (int) Math.min(csize, remainingCompressed);
                    byte[] compressed = new byte[toRead];
                    raf.readFully(compressed);
                    remainingCompressed -= toRead;
                    byte[] decompressed = aplibDecompress(compressed);
                    out.write(decompressed);
                }
            }
        }
    }

    private static byte[] readEntryBytes(RandomAccessFile raf, FileEntry entry) throws IOException {
        if (entry.originalSize > 4 * 1024 * 1024) return null;
        raf.seek(entry.offset);
        if (entry.originalSize == entry.storedSize) {
            byte[] data = new byte[(int) entry.storedSize];
            raf.readFully(data);
            return data;
        }
        long chunkBlockSize = readUInt32LE(raf);
        raf.skipBytes(4);
        if (chunkBlockSize < 8 || chunkBlockSize > entry.storedSize) return null;
        int tableBytes = (int) (chunkBlockSize - 8);
        byte[] table = new byte[tableBytes];
        raf.readFully(table);
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) entry.originalSize);
        long remaining = entry.storedSize - chunkBlockSize;
        for (int i = 0; i < tableBytes / 4; i += 3) {
            int csize = getInt32LE(table, i * 4);
            if (csize <= 0 || remaining <= 0) break;
            int toRead = (int) Math.min(csize, remaining);
            byte[] compressed = new byte[toRead];
            raf.readFully(compressed);
            remaining -= toRead;
            byte[] dec = aplibDecompress(compressed);
            out.write(dec);
        }
        return out.toByteArray();
    }

    private static List<FileEntry> readEntries(RandomAccessFile raf) throws IOException {
        long magicOffset = findEvbMagicOffset(raf);
        if (magicOffset < 0) return null;

        long fileLength = raf.length();
        ParseResult parsed = parseExternalTree(raf, magicOffset, fileLength);
        if (parsed == null) {
            parsed = parseLegacyTree(raf, magicOffset, fileLength);
        }
        if (parsed == null || parsed.nodes.isEmpty()) return null;

        List<FileEntry> entries = new ArrayList<>();
        int[] cursor = {0};
        for (int i = 0; i < parsed.rootObjectsCount && cursor[0] < parsed.nodes.size(); i++) {
            collectEntries(parsed.nodes, cursor, "", entries, fileLength);
        }
        return entries;
    }

    private static void collectEntries(List<RawNode> nodes, int[] cursor, String prefix, List<FileEntry> out, long fileLength) {
        if (cursor[0] >= nodes.size()) return;
        RawNode node = nodes.get(cursor[0]++);
        String name = node.name;
        if (node.type == NODE_TYPE_FOLDER && "%DEFAULT FOLDER%".equalsIgnoreCase(name)) {
            name = "";
        }
        if (name.contains("\\") || name.contains("/") || ".".equals(name) || "..".equals(name)) {
            if (node.type == NODE_TYPE_FOLDER) {
                for (int i = 0; i < node.objectsCount; i++) skipNode(nodes, cursor);
            }
            return;
        }
        String path = name.isEmpty() ? prefix : (prefix.isEmpty() ? name : prefix + "/" + name);
        if (node.type == NODE_TYPE_FILE) {
            if (!path.isEmpty() && node.offset >= 0 && node.offset + node.storedSize <= fileLength) {
                out.add(new FileEntry(path, node.offset, node.originalSize, node.storedSize));
            }
        }
        else if (node.type == NODE_TYPE_FOLDER) {
            if (node.objectsCount == 0 && !path.isEmpty()) {
                out.add(new FileEntry(path, 0, 0, 0, true));
            }
            for (int i = 0; i < node.objectsCount && cursor[0] < nodes.size(); i++) {
                collectEntries(nodes, cursor, path, out, fileLength);
            }
        }
    }

    private static void skipNode(List<RawNode> nodes, int[] cursor) {
        if (cursor[0] >= nodes.size()) return;
        RawNode node = nodes.get(cursor[0]++);
        if (node.type == NODE_TYPE_FOLDER) {
            for (int i = 0; i < node.objectsCount; i++) skipNode(nodes, cursor);
        }
    }

    private static ParseResult parseExternalTree(RandomAccessFile raf, long magicOffset, long fileLength) {
        try {
            if (magicOffset + 80 > fileLength) return null;
            raf.seek(magicOffset + 64); // skip 64-byte EVB_PACK_HEADER
            long mainSize = readUInt32LE(raf);
            raf.skipBytes(8);
            int rootCount = (int) readUInt32LE(raf);
            if (rootCount <= 0 || rootCount > 100000 || mainSize < 12) return null;

            long absOffset = raf.getFilePointer() + mainSize - 12;
            if (absOffset < magicOffset || absOffset > fileLength) return null;
            raf.seek(raf.getFilePointer() - 1);

            List<RawNode> nodes = new ArrayList<>();
            long maxObjects = 0;
            long currentObjects = 0;
            byte[] optBuf = new byte[OPTIONAL_FILE_SIZE];

            while (raf.getFilePointer() + 19 <= fileLength) {
                long nodeSize = readUInt32LE(raf);
                raf.skipBytes(8);
                int objectsCount = (int) readUInt32LE(raf);
                String name = readUtf16LeNullTerminated(raf);
                if (name == null) break;
                int type = raf.read();
                if (type == NODE_TYPE_FILE) {
                    if (raf.getFilePointer() + OPTIONAL_FILE_SIZE > fileLength) return null;
                    raf.readFully(optBuf);
                    long origSize = getUInt32LE(optBuf, 2);
                    long storedSize = getUInt32LE(optBuf, 49);
                    if (absOffset + storedSize > fileLength) return null;
                    nodes.add(new RawNode(NODE_TYPE_FILE, name, objectsCount, origSize, storedSize, absOffset));
                    absOffset += storedSize;
                    currentObjects++;
                }
                else if (type == NODE_TYPE_FOLDER) {
                    if (raf.getFilePointer() + 25 > fileLength) return null;
                    raf.skipBytes(25);
                    nodes.add(new RawNode(NODE_TYPE_FOLDER, name, objectsCount, 0, 0, 0));
                    maxObjects += objectsCount;
                    currentObjects++;
                }
                else {
                    break;
                }
                if (currentObjects > maxObjects && maxObjects > 0) break;
                if (nodes.size() > 250000) return null;
            }
            return nodes.isEmpty() ? null : new ParseResult(rootCount, nodes);
        }
        catch (Exception e) {
            return null;
        }
    }

    private static ParseResult parseLegacyTree(RandomAccessFile raf, long magicOffset, long fileLength) {
        try {
            if (magicOffset + 80 > fileLength) return null;
            raf.seek(magicOffset + 64);
            List<RawNode> nodes = new ArrayList<>();
            int rootCount = 0;
            long maxObjects = 0;
            long currentObjects = 0;
            byte[] optBuf = new byte[OPTIONAL_LEGACY_FILE_SIZE];

            while (raf.getFilePointer() + 19 <= fileLength) {
                long seekOrigin = raf.getFilePointer();
                long nodeSize = readUInt32LE(raf);
                raf.skipBytes(8);
                int objectsCount = (int) readUInt32LE(raf);
                String name = readUtf16LeNullTerminated(raf);
                if (name == null) break;
                int type = raf.read();
                if (type == NODE_TYPE_MAIN) {
                    rootCount = objectsCount;
                    raf.seek(seekOrigin + nodeSize + 4);
                }
                else if (type == NODE_TYPE_FILE) {
                    long optPos = seekOrigin + nodeSize + 4 - OPTIONAL_LEGACY_FILE_SIZE;
                    if (optPos < 0 || optPos + OPTIONAL_LEGACY_FILE_SIZE > fileLength) return null;
                    raf.seek(optPos);
                    raf.readFully(optBuf);
                    long origSize = getUInt32LE(optBuf, 2);
                    long storedSize = getUInt32LE(optBuf, 41);
                    long dataOffset = raf.getFilePointer();
                    if (dataOffset + storedSize > fileLength) return null;
                    raf.seek(dataOffset + storedSize);
                    nodes.add(new RawNode(NODE_TYPE_FILE, name, objectsCount, origSize, storedSize, dataOffset));
                    currentObjects++;
                }
                else if (type == NODE_TYPE_FOLDER) {
                    raf.seek(seekOrigin + nodeSize + 4);
                    nodes.add(new RawNode(NODE_TYPE_FOLDER, name, objectsCount, 0, 0, 0));
                    maxObjects += objectsCount;
                    currentObjects++;
                }
                else {
                    break;
                }
                if (currentObjects > maxObjects && maxObjects > 0) break;
                if (nodes.size() > 250000) return null;
            }
            if (rootCount <= 0) rootCount = 1;
            return nodes.isEmpty() ? null : new ParseResult(rootCount, nodes);
        }
        catch (Exception e) {
            return null;
        }
    }

    /**
     * Locates the "EVB\0" signature quickly via PE section headers (.enigma1/.enigma2/overlay)
     * without scanning hundreds of megabytes of payload data.
     */
    private static long findEvbMagicOffset(RandomAccessFile raf) throws IOException {
        long fileLen = raf.length();
        if (fileLen < 80) return -1;

        raf.seek(0);
        byte[] dos = new byte[64];
        raf.readFully(dos);
        // Standalone external EVB package (.dat / .evb / .pak) starts with "EVB\0" at byte 0
        if (dos[0] == 'E' && dos[1] == 'V' && dos[2] == 'B' && dos[3] == 0) return 0L;
        if (fileLen < 128) return -1;
        if (dos[0] != 'M' || dos[1] != 'Z') return -1;
        long peOff = getUInt32LE(dos, 60);
        if (peOff <= 0 || peOff + 24 > fileLen) return -1;

        raf.seek(peOff);
        byte[] coff = new byte[24];
        raf.readFully(coff);
        if (coff[0] != 'P' || coff[1] != 'E' || coff[2] != 0 || coff[3] != 0) return -1;
        int numSections = getUInt16LE(coff, 6);
        int optHeaderSize = getUInt16LE(coff, 20);
        long sectionTableOff = peOff + 24 + optHeaderSize;
        if (numSections <= 0 || numSections > 96 || sectionTableOff + numSections * 40L > fileLen) return -1;

        raf.seek(sectionTableOff);
        byte[] secTable = new byte[numSections * 40];
        raf.readFully(secTable);

        long lastSectionEnd = 0;
        List<long[]> enigmaSections = new ArrayList<>();
        List<long[]> otherSections = new ArrayList<>();

        for (int i = 0; i < numSections; i++) {
            int base = i * 40;
            String name = new String(secTable, base, 8, StandardCharsets.ISO_8859_1).replace("\0", "").toLowerCase(Locale.ENGLISH);
            long rawSize = getUInt32LE(secTable, base + 16);
            long rawOffset = getUInt32LE(secTable, base + 20);
            if (rawOffset + rawSize > lastSectionEnd) lastSectionEnd = rawOffset + rawSize;
            if (rawSize > 64 && rawOffset < fileLen) {
                if (name.contains("enigma")) enigmaSections.add(new long[]{rawOffset, rawSize});
                else otherSections.add(new long[]{rawOffset, rawSize});
            }
        }

        // 1. Check .enigma1 / .enigma2 headers first (EVB\0 is typically within first 4 KB)
        for (long[] sec : enigmaSections) {
            long found = searchEvbInRange(raf, sec[0], Math.min(sec[1], 256 * 1024));
            if (found >= 0) return found;
        }
        // 2. Check PE overlay (some EVB versions place the pack after the last section)
        if (lastSectionEnd > 0 && lastSectionEnd + 80 < fileLen) {
            long found = searchEvbInRange(raf, lastSectionEnd, Math.min(fileLen - lastSectionEnd, 256 * 1024));
            if (found >= 0) return found;
        }
        // 3. Check start of large unnamed/renamed sections
        for (long[] sec : otherSections) {
            if (sec[1] >= 1024 * 1024) {
                long found = searchEvbInRange(raf, sec[0], Math.min(sec[1], 64 * 1024));
                if (found >= 0) return found;
            }
        }
        return -1;
    }

    private static long searchEvbInRange(RandomAccessFile raf, long start, long length) throws IOException {
        if (length < 4) return -1;
        int len = (int) Math.min(length, 256 * 1024);
        byte[] buf = new byte[len];
        raf.seek(start);
        int read = raf.read(buf);
        for (int i = 0; i <= read - 4; i++) {
            if (buf[i] == 'E' && buf[i + 1] == 'V' && buf[i + 2] == 'B' && buf[i + 3] == 0) {
                return start + i;
            }
        }
        return -1;
    }

    private static String readUtf16LeNullTerminated(RandomAccessFile raf) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(64);
        for (int i = 0; i < 1024; i++) {
            int b0 = raf.read();
            int b1 = raf.read();
            if (b0 < 0 || b1 < 0) return null;
            if (b0 == 0 && b1 == 0) break;
            bytes.write(b0);
            bytes.write(b1);
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_16LE);
    }

    /** Pure-Java Joergen Ibsen aPLib decompressor (raw aP_depack stream). */
    public static byte[] aplibDecompress(byte[] src) throws IOException {
        if (src == null || src.length == 0) return new byte[0];

        int[] pos = {0};
        int[] tag = {0};
        int[] bitCount = {0};

        byte[] out = new byte[Math.max(256, src.length * 2)];
        int outPos = 0;

        // First byte is always copied verbatim
        out[outPos++] = src[pos[0]++];
        int r0 = 0;
        int lwm = 0;
        boolean done = false;

        while (!done && pos[0] <= src.length) {
            if (readBit(src, pos, tag, bitCount) != 0) {
                if (readBit(src, pos, tag, bitCount) != 0) {
                    if (readBit(src, pos, tag, bitCount) != 0) {
                        // 111: 4-bit short back-reference or literal 0
                        int offs = 0;
                        for (int i = 0; i < 4; i++) {
                            offs = (offs << 1) | readBit(src, pos, tag, bitCount);
                        }
                        if (outPos >= out.length) out = Arrays.copyOf(out, out.length * 2);
                        if (offs != 0) {
                            if (offs > outPos) throw new IOException("Invalid aPLib 4-bit offset");
                            out[outPos] = out[outPos - offs];
                            outPos++;
                        }
                        else {
                            out[outPos++] = 0;
                        }
                        lwm = 0;
                    }
                    else {
                        // 110: 7-bit short match, 0 = end of stream
                        if (pos[0] >= src.length) break;
                        int b = src[pos[0]++] & 0xFF;
                        int len = 2 + (b & 1);
                        int offs = b >>> 1;
                        if (offs == 0) {
                            done = true;
                        }
                        else {
                            if (offs > outPos) throw new IOException("Invalid aPLib short offset");
                            while (outPos + len > out.length) out = Arrays.copyOf(out, out.length * 2);
                            for (int i = 0; i < len; i++) {
                                out[outPos] = out[outPos - offs];
                                outPos++;
                            }
                            r0 = offs;
                            lwm = 1;
                        }
                    }
                }
                else {
                    // 10: gamma-coded match
                    int offs = readGamma(src, pos, tag, bitCount);
                    if (lwm == 0 && offs == 2) {
                        offs = r0;
                        int len = readGamma(src, pos, tag, bitCount);
                        if (offs <= 0 || offs > outPos) throw new IOException("Invalid aPLib repeat offset");
                        while (outPos + len > out.length) out = Arrays.copyOf(out, out.length * 2);
                        for (int i = 0; i < len; i++) {
                            out[outPos] = out[outPos - offs];
                            outPos++;
                        }
                    }
                    else {
                        offs = (lwm == 0) ? (offs - 3) : (offs - 2);
                        if (pos[0] >= src.length) throw new IOException("Truncated aPLib offset byte");
                        offs = (offs << 8) | (src[pos[0]++] & 0xFF);
                        int len = readGamma(src, pos, tag, bitCount);
                        if (offs >= 32000) len++;
                        if (offs >= 1280) len++;
                        if (offs < 128) len += 2;
                        if (offs <= 0 || offs > outPos) throw new IOException("Invalid aPLib match offset");
                        while (outPos + len > out.length) out = Arrays.copyOf(out, out.length * 2);
                        for (int i = 0; i < len; i++) {
                            out[outPos] = out[outPos - offs];
                            outPos++;
                        }
                        r0 = offs;
                    }
                    lwm = 1;
                }
            }
            else {
                // 0: literal byte
                if (pos[0] >= src.length) break;
                if (outPos >= out.length) out = Arrays.copyOf(out, out.length * 2);
                out[outPos++] = src[pos[0]++];
                lwm = 0;
            }
        }
        return Arrays.copyOf(out, outPos);
    }

    private static int readBit(byte[] src, int[] pos, int[] tag, int[] bitCount) throws IOException {
        if (bitCount[0]-- == 0) {
            if (pos[0] >= src.length) throw new IOException("Unexpected EOF in aPLib bitstream");
            tag[0] = src[pos[0]++] & 0xFF;
            bitCount[0] = 7;
        }
        int bit = (tag[0] >>> 7) & 1;
        tag[0] = (tag[0] << 1) & 0xFF;
        return bit;
    }

    private static int readGamma(byte[] src, int[] pos, int[] tag, int[] bitCount) throws IOException {
        int result = 1;
        do {
            result = (result << 1) | readBit(src, pos, tag, bitCount);
        } while (readBit(src, pos, tag, bitCount) != 0);
        return result;
    }

    private static long readUInt32LE(RandomAccessFile raf) throws IOException {
        int b0 = raf.read();
        int b1 = raf.read();
        int b2 = raf.read();
        int b3 = raf.read();
        if ((b0 | b1 | b2 | b3) < 0) throw new IOException("Unexpected EOF");
        return (b0 & 0xFFL) | ((b1 & 0xFFL) << 8) | ((b2 & 0xFFL) << 16) | ((b3 & 0xFFL) << 24);
    }

    private static int getUInt16LE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int getInt32LE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static long getUInt32LE(byte[] b, int off) {
        return getInt32LE(b, off) & 0xFFFFFFFFL;
    }
}
