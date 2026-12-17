package com.winlator.krkr2;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.Adler32;

/**
 * Tells whether the archives of a KiriKiri game are encrypted by the game's own exe. The native
 * engine can't run such games, they need Wine. Nothing is decrypted: some stored files are only
 * compared with the checksums the archive has for them. The "protected archive" label and flag
 * say nothing, the standard archive tool also writes them into archives that aren't encrypted.
 */
public abstract class KrkrProtection {
    private static final int MAX_SAMPLES = 24;
    private static final int MAX_OTHER_ARCHIVES = 3;
    private static final int MIN_FILE_SIZE = 16;
    private static final int MAX_FILE_SIZE = 256 * 1024;
    private static final byte[] CHUNK_FILE = {'F', 'i', 'l', 'e'};
    private static final byte[] CHUNK_INFO = {'i', 'n', 'f', 'o'};
    private static final byte[] CHUNK_SEGM = {'s', 'e', 'g', 'm'};
    private static final byte[] CHUNK_ADLR = {'a', 'd', 'l', 'r'};

    /** entry is the launch target relative to gameDir, as in KrkrGame. */
    public static boolean isEncrypted(File gameDir, String entry) {
        if (gameDir == null) return false;
        File[] files = gameDir.listFiles(File::isFile);
        if (files == null) return false;

        List<File> others = new ArrayList<>();
        for (File file : files) {
            String name = file.getName().toLowerCase(Locale.ENGLISH);
            // set up by the user for the native engine
            if (name.equals("xp3filter.tjs")) return false;
            if (name.endsWith(".xp3") && !name.startsWith("patch") && !file.getName().equals(entry)) others.add(file);
        }

        if (entry != null && !entry.isEmpty() && isArchiveEncrypted(new File(gameDir, entry))) return true;
        others.sort((a, b) -> Long.compare(a.length(), b.length()));
        for (int i = 0; i < Math.min(others.size(), MAX_OTHER_ARCHIVES); i++) {
            if (isArchiveEncrypted(others.get(i))) return true;
        }
        return false;
    }

    static boolean isArchiveEncrypted(File file) {
        if (!file.isFile()) return false;
        int[] counts = new int[2]; // readable, different from the checksum
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            KrkrGameScanner.forEachIndex(raf, (xp3Offset, index) -> {
                checkIndex(raf, xp3Offset, index, counts);
                return counts[0] + counts[1] < MAX_SAMPLES;
            });
        }
        catch (IOException e) {
            return false;
        }
        return counts[1] > counts[0];
    }

    private static void checkIndex(RandomAccessFile raf, long xp3Offset, byte[] index, int[] counts) throws IOException {
        int pos = 0;
        while (pos + 12 <= index.length && counts[0] + counts[1] < MAX_SAMPLES) {
            boolean isFile = KrkrGameScanner.matchesAt(index, pos, CHUNK_FILE);
            long size = KrkrGameScanner.readLE64(index, pos + 4);
            pos += 12;
            if (size < 0 || size > index.length - pos) break;
            if (isFile) checkFile(raf, xp3Offset, index, pos, pos + (int) size, counts);
            pos += (int) size;
        }
    }

    private static void checkFile(RandomAccessFile raf, long xp3Offset, byte[] index, int pos, int end, int[] counts) throws IOException {
        long fileSize = -1;
        int checksum = 0, segments = -1, segmentsSize = 0;
        while (pos + 12 <= end) {
            long size = KrkrGameScanner.readLE64(index, pos + 4);
            int data = pos + 12;
            if (size < 0 || size > end - data) return;
            if (KrkrGameScanner.matchesAt(index, pos, CHUNK_INFO) && size >= 12) fileSize = KrkrGameScanner.readLE64(index, data + 4);
            else if (KrkrGameScanner.matchesAt(index, pos, CHUNK_ADLR) && size >= 4) checksum = KrkrGameScanner.readLE32(index, data);
            else if (KrkrGameScanner.matchesAt(index, pos, CHUNK_SEGM)) {
                segments = data;
                segmentsSize = (int) size;
            }
            pos = data + (int) size;
        }
        // some tools leave the checksum out
        if (checksum == 0 || segments < 0 || fileSize < MIN_FILE_SIZE || fileSize > MAX_FILE_SIZE) return;

        byte[] content = readFile(raf, xp3Offset, index, segments, segmentsSize, (int) fileSize);
        if (content == null) return;
        Adler32 adler = new Adler32();
        adler.update(content);
        if ((int) adler.getValue() == checksum || isKnownContent(content)) counts[0]++;
        else counts[1]++;
    }

    private static byte[] readFile(RandomAccessFile raf, long xp3Offset, byte[] index, int segments, int segmentsSize, int fileSize) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(fileSize);
        for (int pos = segments; pos + 28 <= segments + segmentsSize; pos += 28) {
            boolean compressed = (KrkrGameScanner.readLE32(index, pos) & 0x07) == 1;
            long offset = xp3Offset + KrkrGameScanner.readLE64(index, pos + 4);
            long size = KrkrGameScanner.readLE64(index, pos + 12);
            long storedSize = compressed ? KrkrGameScanner.readLE64(index, pos + 20) : size;
            if (size < 0 || size > fileSize - out.size() || storedSize < 0 || storedSize > 2 * MAX_FILE_SIZE ||
                offset < 0 || offset + storedSize > raf.length()) {
                return null;
            }
            byte[] data = new byte[(int) storedSize];
            raf.seek(offset);
            raf.readFully(data);
            if (compressed) data = KrkrGameScanner.inflate(data, (int) size);
            if (data == null) return null;
            out.write(data);
        }
        return out.size() == fileSize ? out.toByteArray() : null;
    }

    /** For archives whose tool stored wrong checksums. */
    private static boolean isKnownContent(byte[] data) {
        if (KrkrGameScanner.hasValidImageMagic(data)) return true;
        for (String magic : new String[]{"OggS", "RIFF", "TLG", "TJS2", "PSB", "\u00FF\u00FE", "\u00EF\u00BB\u00BF", "\u00FE\u00FE"}) {
            boolean equal = true;
            for (int i = 0; i < magic.length() && equal; i++) equal = (data[i] & 0xFF) == magic.charAt(i);
            if (equal) return true;
        }
        // plain text: what comes before the first other character must be long enough
        for (int i = 0; i < MIN_FILE_SIZE; i++) {
            int c = data[i] & 0xFF;
            if ((c < 0x20 || c > 0x7E) && c != '\t' && c != '\r' && c != '\n') return false;
        }
        return true;
    }
}
