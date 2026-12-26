package com.winlator.core;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;

/**
 * Raw CD images (MDF): every sector keeps its sync pattern, address and error correction data
 * (2352 bytes, 2448 with subchannel), which 7-Zip can't open. Turns their data tracks into a
 * plain 2048-byte-per-sector ISO. DVD images already are plain and go to 7-Zip as they are.
 */
public final class RawDiscImage {
    public interface ProgressListener {
        /** Returns false to stop. */
        boolean onProgress(int percent);
    }

    private static final int ISO_SECTOR = 2048;
    private static final int MAX_LBA = 100 * 60 * 75;
    /** Sessions are at least a lead-out and a lead-in (over 11000 sectors) apart. */
    private static final int SESSION_GAP = 4500;

    private RawDiscImage() {}

    /** Whether 7-Zip can read the image itself: a file system at its plain ISO/UDF position. */
    public static boolean isPlain(File image) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(image, "r")) {
            byte[] id = new byte[6];
            if (file.length() < 17L * ISO_SECTOR) return false;
            file.seek(16L * ISO_SECTOR);
            file.readFully(id);
            String s = new String(id, 1, 5, "ISO-8859-1");
            return s.equals("CD001") || s.equals("BEA01") || s.startsWith("NSR0");
        }
    }

    /**
     * Writes the data tracks to iso, each sector at its disc address (gaps stay holes).
     * Returns false when there is no data track (audio CD) or the listener stopped it.
     */
    public static boolean convert(File image, File iso, ProgressListener listener) throws IOException {
        long start = 0;
        int stride, dataOffset = -1;
        try (RandomAccessFile in = new RandomAccessFile(image, "r")) {
            if (hasVolumeId(in, 16L * 2336 + 8)) {
                stride = 2336; // mode 2 without sync and address
                dataOffset = 8;
            }
            else {
                start = findSync(image, listener);
                if (start < 0) return false;
                stride = isSyncAt(in, start + 2448) && !isSyncAt(in, start + 2352) ? 2448 : 2352;
            }
        }

        final long total = image.length();
        final int batch = 512;
        byte[] buffer = new byte[stride * (batch + 1)];
        byte[] out = new byte[ISO_SECTOR * batch];
        int outCount = 0;
        long outLba = 0;
        int lba = -1, session = 0, percent = -1;
        boolean found = false;

        try (RandomAccessFile in = new RandomAccessFile(image, "r"); RandomAccessFile dst = new RandomAccessFile(iso, "rw")) {
            dst.setLength(0);
            for (long pos = start; pos + stride <= total; pos += (long)stride * batch) {
                // one sector more than the batch: a jump in the addresses is checked against the next one
                in.seek(pos);
                int sectors = readFully(in, buffer) / stride;
                for (int i = 0; i < Math.min(sectors, batch); i++) {
                    int o = i * stride, user = o + dataOffset;
                    int next = lba + 1;
                    if (dataOffset < 0) {
                        if (!isSync(buffer, o)) { // audio or unreadable
                            lba = next;
                            continue;
                        }
                        int address = getAddress(buffer, o);
                        // protected discs have single sectors with a wrong address: follow a jump only if it goes on
                        if (address >= 0 && address != next && (!found
                            || (i + 1 < sectors && isSync(buffer, o + stride) && getAddress(buffer, o + stride) == address + 1))) {
                            if (found && address - next >= SESSION_GAP) session = address;
                            next = address;
                        }
                        user = o + (buffer[o + 15] == 2 ? 24 : 16);
                    }
                    lba = next;
                    found = true;
                    if (outCount == batch || (outCount > 0 && outLba + outCount != lba)) {
                        dst.seek(outLba * ISO_SECTOR);
                        dst.write(out, 0, outCount * ISO_SECTOR);
                        outCount = 0;
                    }
                    if (outCount == 0) outLba = lba;
                    System.arraycopy(buffer, user, out, outCount++ * ISO_SECTOR, ISO_SECTOR);
                }
                int p = (int)(Math.min(total, pos + (long)stride * batch) * 100 / total);
                if (p != percent && listener != null && !listener.onProgress(p)) return false;
                percent = p;
            }
            if (outCount > 0) {
                dst.seek(outLba * ISO_SECTOR);
                dst.write(out, 0, outCount * ISO_SECTOR);
            }
            if (session > 0) useSession(dst, session);
        }
        return found;
    }

    /** The newest session's volume descriptors describe the whole disc: put them where 7-Zip looks. */
    private static void useSession(RandomAccessFile iso, int session) throws IOException {
        for (int i = 0; i <= 150; i++) { // the image may start with the track's pregap
            long pos = (session + 16L + i) * ISO_SECTOR;
            if (!hasVolumeId(iso, pos)) continue;
            byte[] descriptors = new byte[16 * ISO_SECTOR];
            iso.seek(pos);
            int n = readFully(iso, descriptors);
            iso.seek(16L * ISO_SECTOR);
            iso.write(descriptors, 0, n);
            return;
        }
    }

    private static boolean hasVolumeId(RandomAccessFile file, long pos) throws IOException {
        byte[] id = new byte[6];
        if (pos + id.length > file.length()) return false;
        file.seek(pos);
        file.readFully(id);
        return id[1] == 'C' && id[2] == 'D' && id[3] == '0' && id[4] == '0' && id[5] == '1';
    }

    /** Position of the first raw data sector: 0 unless audio tracks come first; -1 without one. */
    private static long findSync(File image, ProgressListener listener) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(image), 1 << 16)) {
            byte[] buffer = new byte[1 << 20];
            long base = 0;
            int kept = 0, n;
            while ((n = in.read(buffer, kept, buffer.length - kept)) > 0) {
                int size = kept + n;
                for (int i = 0; i + 16 <= size; i++) {
                    if (buffer[i] == 0 && isSync(buffer, i) && getAddress(buffer, i) >= 0) return base + i;
                }
                kept = Math.min(15, size);
                System.arraycopy(buffer, size - kept, buffer, 0, kept);
                base += size - kept;
                if (listener != null && !listener.onProgress(0)) return -1;
            }
        }
        return -1;
    }

    private static boolean isSyncAt(RandomAccessFile file, long pos) throws IOException {
        byte[] sync = new byte[12];
        if (pos + sync.length > file.length()) return false;
        file.seek(pos);
        file.readFully(sync);
        return isSync(sync, 0);
    }

    private static boolean isSync(byte[] b, int o) {
        if (b[o] != 0 || b[o + 11] != 0) return false;
        for (int i = 1; i <= 10; i++) if (b[o + i] != (byte)0xff) return false;
        return true;
    }

    /** Logical sector number from the header's minute/second/frame, or -1 when it isn't a data sector's. */
    private static int getAddress(byte[] b, int o) {
        int m = bcd(b[o + 12]), s = bcd(b[o + 13]), f = bcd(b[o + 14]), mode = b[o + 15];
        if (m < 0 || s < 0 || s > 59 || f < 0 || f > 74 || (mode != 1 && mode != 2)) return -1;
        int lba = (m * 60 + s) * 75 + f - 150;
        return lba < MAX_LBA ? lba : -1;
    }

    private static int bcd(byte b) {
        int hi = (b >> 4) & 15, lo = b & 15;
        return hi > 9 || lo > 9 ? -1 : hi * 10 + lo;
    }

    private static int readFully(RandomAccessFile file, byte[] buffer) throws IOException {
        int size = 0, n;
        while (size < buffer.length && (n = file.read(buffer, size, buffer.length - size)) > 0) size += n;
        return size;
    }
}
