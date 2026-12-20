package com.winlator.mkxp;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

/**
 * Pure-Java ZIP central-directory reader for MKXP game archives.
 *
 * Android's java.util.zip.ZipFile rejects archives whose legacy (non-UTF-8)
 * entry names collide after lossy code-page conversion (throwing
 * "Duplicate entry name"), even when each entry carries a unique UTF-8 name
 * in its Info-ZIP Unicode Path extra field (0x7075). Reading the central
 * directory directly matches PhysFS and handles those archives cleanly.
 */
final class ZipNames {
    private static final int EOCD_SIGNATURE = 0x06054b50;
    private static final int ZIP64_LOCATOR_SIGNATURE = 0x07064b50;
    private static final int ZIP64_EOCD_SIGNATURE = 0x06064b50;
    private static final int CENTRAL_SIGNATURE = 0x02014b50;
    private static final int LOCAL_SIGNATURE = 0x04034b50;
    private static final int ZIP64_EXTRA_FIELD = 0x0001;
    private static final int UNICODE_PATH_FIELD = 0x7075;
    private static final int MAX_COMMENT = 0xffff;

    private ZipNames() {}

    static final class Entry {
        /** Resolved UTF-8 name, or null when the entry has no valid UTF-8 / 0x7075 name. */
        final String name;
        final boolean isDirectory;
        final int flags;
        final int method;
        final long compressedSize;
        final long size;
        final long localHeaderOffset;

        Entry(String name, boolean isDirectory, int flags, int method,
              long compressedSize, long size, long localHeaderOffset) {
            this.name = name;
            this.isDirectory = isDirectory;
            this.flags = flags;
            this.method = method;
            this.compressedSize = compressedSize;
            this.size = size;
            this.localHeaderOffset = localHeaderOffset;
        }
    }

    static final class Reader implements Closeable {
        private final RandomAccessFile raf;
        final List<Entry> entries;

        private Reader(RandomAccessFile raf, List<Entry> entries) {
            this.raf = raf;
            this.entries = entries;
        }

        InputStream openStream(Entry entry) throws IOException {
            if ((entry.flags & 1) != 0) throw new ZipException("Encrypted entry");
            if (entry.method != 0 && entry.method != 8) {
                throw new ZipException("Unsupported compression method: " + entry.method);
            }
            byte[] lfh = new byte[30];
            raf.seek(entry.localHeaderOffset);
            raf.readFully(lfh);
            if (le32(lfh, 0) != LOCAL_SIGNATURE) {
                throw new ZipException("Invalid local file header");
            }
            int nameLen = le16(lfh, 26);
            int extraLen = le16(lfh, 28);
            long dataOffset = entry.localHeaderOffset + 30L + nameLen + extraLen;
            InputStream raw = new BoundedRafInputStream(raf, dataOffset, entry.compressedSize);
            if (entry.method == 0) return raw;
            final Inflater inflater = new Inflater(true);
            return new InflaterInputStream(raw, inflater, 8192) {
                @Override
                public void close() throws IOException {
                    try { super.close(); }
                    finally { inflater.end(); }
                }
            };
        }

        @Override
        public void close() throws IOException {
            raf.close();
        }
    }

    static Reader openReader(File file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        try {
            long fileLen = raf.length();
            if (fileLen < 22) throw new ZipException("File too short");

            int tailLen = (int) Math.min(fileLen, MAX_COMMENT + 22L);
            byte[] tail = new byte[tailLen];
            long tailStart = fileLen - tailLen;
            raf.seek(tailStart);
            raf.readFully(tail);

            int eocdPos = -1;
            for (int i = tailLen - 22; i >= 0; i--) {
                if (le32(tail, i) == EOCD_SIGNATURE) {
                    int commentLen = le16(tail, i + 20);
                    if (i + 22 + commentLen == tailLen) {
                        eocdPos = i;
                        break;
                    }
                }
            }
            if (eocdPos < 0) throw new ZipException("EOCD not found");

            long cdSize = u32(tail, eocdPos + 12);
            long cdOffset = u32(tail, eocdPos + 16);

            if (cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL) {
                long locatorPos = tailStart + eocdPos - 20;
                if (locatorPos < 0) throw new ZipException("Missing ZIP64 locator");
                byte[] loc = new byte[20];
                raf.seek(locatorPos);
                raf.readFully(loc);
                if (le32(loc, 0) != ZIP64_LOCATOR_SIGNATURE) {
                    throw new ZipException("Invalid ZIP64 locator");
                }
                long z64Offset = le64(loc, 8);
                byte[] z64 = new byte[56];
                raf.seek(z64Offset);
                raf.readFully(z64);
                if (le32(z64, 0) != ZIP64_EOCD_SIGNATURE) {
                    throw new ZipException("Invalid ZIP64 EOCD");
                }
                cdSize = le64(z64, 40);
                cdOffset = le64(z64, 48);
            }

            if (cdOffset < 0 || cdSize < 0 || cdOffset + cdSize > fileLen || cdSize > 64L * 1024L * 1024L) {
                throw new ZipException("Invalid central directory bounds");
            }

            byte[] cd = new byte[(int) cdSize];
            raf.seek(cdOffset);
            raf.readFully(cd);

            ArrayList<Entry> entries = new ArrayList<>();
            int pos = 0;
            while (pos + 46 <= cd.length) {
                if (le32(cd, pos) != CENTRAL_SIGNATURE) break;
                int flags = le16(cd, pos + 8);
                int method = le16(cd, pos + 10);
                long compSize = u32(cd, pos + 20);
                long uncompSize = u32(cd, pos + 24);
                int nameLen = le16(cd, pos + 28);
                int extraLen = le16(cd, pos + 30);
                int commentLen = le16(cd, pos + 32);
                long localOff = u32(cd, pos + 42);

                if (pos + 46 + nameLen + extraLen + commentLen > cd.length) break;

                byte[] rawName = new byte[nameLen];
                System.arraycopy(cd, pos + 46, rawName, 0, nameLen);
                byte[] extra = extraLen > 0 ? new byte[extraLen] : null;
                if (extra != null) {
                    System.arraycopy(cd, pos + 46 + nameLen, extra, 0, extraLen);
                }

                if (extra != null && (uncompSize == 0xFFFFFFFFL || compSize == 0xFFFFFFFFL || localOff == 0xFFFFFFFFL)) {
                    long[] z64vals = readZip64Extra(extra, uncompSize, compSize, localOff);
                    uncompSize = z64vals[0];
                    compSize = z64vals[1];
                    localOff = z64vals[2];
                }

                String resolved = resolveName(flags, rawName, extra);
                boolean isDir = (resolved != null && resolved.endsWith("/"))
                    || (rawName.length > 0 && (rawName[rawName.length - 1] == '/' || rawName[rawName.length - 1] == '\\'));
                entries.add(new Entry(resolved, isDir, flags, method, compSize, uncompSize, localOff));
                pos += 46 + nameLen + extraLen + commentLen;
            }
            return new Reader(raf, entries);
        }
        catch (IOException | RuntimeException e) {
            try { raf.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    private static String resolveName(int flags, byte[] rawName, byte[] extra) {
        if ((flags & 0x800) != 0) {
            return decodeUtf8(rawName);
        }
        // the Unicode Path field first: a Shift-JIS name can also be valid UTF-8 by chance
        String unicode = unicodePathName(extra, rawName);
        if (unicode != null) return unicode;
        return decodeUtf8(rawName);
    }

    private static String decodeUtf8(byte[] raw) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw)).toString();
        }
        catch (CharacterCodingException e) {
            return null;
        }
    }

    /* Info-ZIP Unicode Path (0x7075): version 1, CRC-32 of stored name, UTF-8 name. */
    private static String unicodePathName(byte[] extra, byte[] raw) {
        if (extra == null) return null;
        int pos = 0;
        while (pos + 4 <= extra.length) {
            int id = le16(extra, pos);
            int len = le16(extra, pos + 2);
            if (pos + 4 + len > extra.length) break;
            if (id == UNICODE_PATH_FIELD && len > 5 && extra[pos + 4] == 1) {
                long crc = u32(extra, pos + 5);
                CRC32 check = new CRC32();
                check.update(raw);
                if (check.getValue() != crc) return null;
                byte[] utf8 = new byte[len - 5];
                System.arraycopy(extra, pos + 9, utf8, 0, utf8.length);
                return decodeUtf8(utf8);
            }
            pos += 4 + len;
        }
        return null;
    }

    private static long[] readZip64Extra(byte[] extra, long uncompSize, long compSize, long localOff) {
        int pos = 0;
        while (pos + 4 <= extra.length) {
            int id = le16(extra, pos);
            int len = le16(extra, pos + 2);
            if (pos + 4 + len > extra.length) break;
            if (id == ZIP64_EXTRA_FIELD) {
                int p = pos + 4;
                int end = p + len;
                if (uncompSize == 0xFFFFFFFFL && p + 8 <= end) { uncompSize = le64(extra, p); p += 8; }
                if (compSize == 0xFFFFFFFFL && p + 8 <= end) { compSize = le64(extra, p); p += 8; }
                if (localOff == 0xFFFFFFFFL && p + 8 <= end) { localOff = le64(extra, p); }
                break;
            }
            pos += 4 + len;
        }
        return new long[]{uncompSize, compSize, localOff};
    }

    private static int le16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static int le32(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8)
            | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }

    private static long u32(byte[] b, int o) {
        return le32(b, o) & 0xFFFFFFFFL;
    }

    private static long le64(byte[] b, int o) {
        return u32(b, o) | (u32(b, o + 4) << 32);
    }

    private static final class BoundedRafInputStream extends InputStream {
        private final RandomAccessFile raf;
        private long pos;
        private long remaining;

        BoundedRafInputStream(RandomAccessFile raf, long offset, long length) {
            this.raf = raf;
            this.pos = offset;
            this.remaining = Math.max(0, length);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n == 1 ? (one[0] & 0xFF) : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            raf.seek(pos);
            int n = raf.read(b, off, toRead);
            if (n > 0) {
                pos += n;
                remaining -= n;
            }
            return n;
        }
    }
}
