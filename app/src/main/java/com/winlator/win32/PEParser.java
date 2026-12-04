package com.winlator.win32;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * Extracts application icons from Windows PE32 / PE32+ executables (.exe / .dll).
 * Uses RandomAccessFile for exact reads (avoiding short reads and full-.rsrc allocations),
 * resolves resources via the PE Optional Header DataDirectory + section table (falling back to .rsrc),
 * follows RT_GROUP_ICON to pick the main app icon, and decodes PNG as well as 32/24/8/4/1-bit DIB icons
 * with proper 1-bpp AND-mask alpha handling.
 */
public class PEParser {
    private static final int RT_ICON = 3;
    private static final int RT_GROUP_ICON = 14;
    private static final int MAX_ICON_BYTES = 8 * 1024 * 1024;
    private static final int MAX_GROUP_BYTES = 64 * 1024;

    private final File peFile;
    private final ArrayList<Section> sections = new ArrayList<>();
    private long resourceTableRva = 0;

    private static final class Section {
        final String name;
        final long virtualSize;
        final long virtualAddress;
        final long rawSize;
        final long rawOffset;

        Section(String name, long virtualSize, long virtualAddress, long rawSize, long rawOffset) {
            this.name = name;
            this.virtualSize = virtualSize;
            this.virtualAddress = virtualAddress;
            this.rawSize = rawSize;
            this.rawOffset = rawOffset;
        }
    }

    private static final class ResourceDataEntry {
        final int id;
        final long dataRva;
        final int size;

        ResourceDataEntry(int id, long dataRva, int size) {
            this.id = id;
            this.dataRva = dataRva;
            this.size = size;
        }
    }

    static final class DecodedCandidate {
        final Bitmap bitmap;
        final int tier;
        final int bitCount;
        final int width;
        final boolean isPng;

        DecodedCandidate(Bitmap bitmap, int tier, int bitCount, int width, boolean isPng) {
            this.bitmap = bitmap;
            this.tier = tier;
            this.bitCount = bitCount;
            this.width = width;
            this.isPng = isPng;
        }

        boolean isBetterThan(DecodedCandidate other) {
            if (other == null) return true;
            if (this.tier != other.tier) return this.tier > other.tier;
            if (this.tier == 4 || this.tier == 2) {
                // 32-bit / PNG tier: prefer largest resolution, then PNG over DIB.
                if (this.width != other.width) return this.width > other.width;
                return this.isPng && !other.isPng;
            }
            // Fallback <32-bit tier: prefer higher bit depth, then largest resolution.
            if (this.bitCount != other.bitCount) return this.bitCount > other.bitCount;
            return this.width > other.width;
        }
    }

    private PEParser(File peFile) {
        this.peFile = peFile;
    }

    private long rvaToFileOffset(long rva) {
        if (rva <= 0) return -1;
        for (Section s : sections) {
            long span = Math.max(s.virtualSize, s.rawSize);
            if (rva >= s.virtualAddress && rva < s.virtualAddress + span) {
                long delta = rva - s.virtualAddress;
                if (delta < s.rawSize) return s.rawOffset + delta;
            }
        }
        return -1;
    }

    private static byte[] readSlice(RandomAccessFile raf, long offset, int length) throws IOException {
        if (offset < 0 || length <= 0 || offset + length > raf.length()) return null;
        byte[] buf = new byte[length];
        raf.seek(offset);
        raf.readFully(buf);
        return buf;
    }

    private boolean parseHeaders(RandomAccessFile raf) throws IOException {
        long fileLen = raf.length();
        if (fileLen < 64) return false;

        byte[] dosBytes = readSlice(raf, 0, 64);
        if (dosBytes == null) return false;
        ByteBuffer dos = ByteBuffer.wrap(dosBytes).order(ByteOrder.LITTLE_ENDIAN);
        if (Short.toUnsignedInt(dos.getShort(0)) != 0x5a4d) return false;

        long peOffset = Integer.toUnsignedLong(dos.getInt(60));
        if (peOffset < 64 || peOffset + 24 > fileLen) return false;

        byte[] peSigAndCoff = readSlice(raf, peOffset, 24);
        if (peSigAndCoff == null) return false;
        ByteBuffer coff = ByteBuffer.wrap(peSigAndCoff).order(ByteOrder.LITTLE_ENDIAN);
        if (coff.getInt(0) != 0x00004550) return false; // "PE\0\0"

        int numberOfSections = Short.toUnsignedInt(coff.getShort(6));
        int sizeOfOptionalHeader = Short.toUnsignedInt(coff.getShort(20));
        if (numberOfSections == 0 || numberOfSections > 512) return false;

        long optOffset = peOffset + 24;
        resourceTableRva = 0;

        if (sizeOfOptionalHeader >= 2 && optOffset + sizeOfOptionalHeader <= fileLen) {
            int optReadSize = Math.min(sizeOfOptionalHeader, 256);
            byte[] optBytes = readSlice(raf, optOffset, optReadSize);
            if (optBytes != null) {
                ByteBuffer opt = ByteBuffer.wrap(optBytes).order(ByteOrder.LITTLE_ENDIAN);
                int magic = Short.toUnsignedInt(opt.getShort(0));
                if (magic == 0x10b && optReadSize >= 120) { // PE32
                    long numDataDirs = Integer.toUnsignedLong(opt.getInt(92));
                    if (numDataDirs > 2) {
                        resourceTableRva = Integer.toUnsignedLong(opt.getInt(112));
                    }
                }
                else if (magic == 0x20b && optReadSize >= 136) { // PE32+
                    long numDataDirs = Integer.toUnsignedLong(opt.getInt(108));
                    if (numDataDirs > 2) {
                        resourceTableRva = Integer.toUnsignedLong(opt.getInt(128));
                    }
                }
            }
        }

        long sectionsOffset = optOffset + sizeOfOptionalHeader;
        if (sectionsOffset + (long) numberOfSections * 40L > fileLen) return false;

        byte[] secBytes = readSlice(raf, sectionsOffset, numberOfSections * 40);
        if (secBytes == null) return false;
        ByteBuffer secBuf = ByteBuffer.wrap(secBytes).order(ByteOrder.LITTLE_ENDIAN);

        long rsrcFallbackRva = 0;
        for (int i = 0; i < numberOfSections; i++) {
            int base = i * 40;
            int nameLen = 0;
            while (nameLen < 8 && secBytes[base + nameLen] != 0) nameLen++;
            String name = new String(secBytes, base, nameLen, StandardCharsets.US_ASCII);
            long virtualSize = Integer.toUnsignedLong(secBuf.getInt(base + 8));
            long virtualAddress = Integer.toUnsignedLong(secBuf.getInt(base + 12));
            long rawSize = Integer.toUnsignedLong(secBuf.getInt(base + 16));
            long rawOffset = Integer.toUnsignedLong(secBuf.getInt(base + 20));
            sections.add(new Section(name, virtualSize, virtualAddress, rawSize, rawOffset));
            if (".rsrc".equals(name) && rsrcFallbackRva == 0) {
                rsrcFallbackRva = virtualAddress;
            }
        }

        if (resourceTableRva == 0) resourceTableRva = rsrcFallbackRva;
        return resourceTableRva > 0 && rvaToFileOffset(resourceTableRva) >= 0;
    }

    private void readResourceTypeEntries(RandomAccessFile raf, int targetType,
                                         List<ResourceDataEntry> outList,
                                         HashMap<Integer, ResourceDataEntry> outById) throws IOException {
        long rootOffset = rvaToFileOffset(resourceTableRva);
        if (rootOffset < 0) return;

        long typeDirOffset = findSubDirectoryOffset(raf, rootOffset, targetType);
        if (typeDirOffset < 0) return;

        // Level 1: resource IDs / names under targetType
        byte[] lvl1Header = readSlice(raf, typeDirOffset, 16);
        if (lvl1Header == null) return;
        ByteBuffer h1 = ByteBuffer.wrap(lvl1Header).order(ByteOrder.LITTLE_ENDIAN);
        int count1 = Short.toUnsignedInt(h1.getShort(12)) + Short.toUnsignedInt(h1.getShort(14));
        if (count1 <= 0 || count1 > 4096) return;

        byte[] lvl1Entries = readSlice(raf, typeDirOffset + 16, count1 * 8);
        if (lvl1Entries == null) return;
        ByteBuffer e1 = ByteBuffer.wrap(lvl1Entries).order(ByteOrder.LITTLE_ENDIAN);

        for (int i = 0; i < count1; i++) {
            int field1 = e1.getInt(i * 8);
            int field2 = e1.getInt(i * 8 + 4);
            boolean nameIsString = (field1 & 0x80000000) != 0;
            int id = field1 & 0x7fffffff;
            boolean isDir = (field2 & 0x80000000) != 0;
            long relOffset = field2 & 0x7fffffffL;

            ResourceDataEntry dataEntry = null;
            if (isDir) {
                long langDirOffset = rvaToFileOffset(resourceTableRva + relOffset);
                if (langDirOffset >= 0) {
                    dataEntry = readFirstDataEntryInDir(raf, langDirOffset, nameIsString ? -1 : id);
                }
            }
            else {
                long dataEntryOffset = rvaToFileOffset(resourceTableRva + relOffset);
                if (dataEntryOffset >= 0) {
                    dataEntry = readDataEntry(raf, dataEntryOffset, nameIsString ? -1 : id);
                }
            }

            if (dataEntry != null) {
                outList.add(dataEntry);
                if (outById != null && !nameIsString && !outById.containsKey(id)) {
                    outById.put(id, dataEntry);
                }
            }
        }
    }

    private long findSubDirectoryOffset(RandomAccessFile raf, long dirOffset, int targetId) throws IOException {
        byte[] header = readSlice(raf, dirOffset, 16);
        if (header == null) return -1;
        ByteBuffer hb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int count = Short.toUnsignedInt(hb.getShort(12)) + Short.toUnsignedInt(hb.getShort(14));
        if (count <= 0 || count > 4096) return -1;

        byte[] entries = readSlice(raf, dirOffset + 16, count * 8);
        if (entries == null) return -1;
        ByteBuffer eb = ByteBuffer.wrap(entries).order(ByteOrder.LITTLE_ENDIAN);

        for (int i = 0; i < count; i++) {
            int field1 = eb.getInt(i * 8);
            int field2 = eb.getInt(i * 8 + 4);
            boolean nameIsString = (field1 & 0x80000000) != 0;
            int id = field1 & 0x7fffffff;
            boolean isDir = (field2 & 0x80000000) != 0;
            long relOffset = field2 & 0x7fffffffL;
            if (!nameIsString && id == targetId && isDir) {
                return rvaToFileOffset(resourceTableRva + relOffset);
            }
        }
        return -1;
    }

    private ResourceDataEntry readFirstDataEntryInDir(RandomAccessFile raf, long dirOffset, int resourceId) throws IOException {
        byte[] header = readSlice(raf, dirOffset, 16);
        if (header == null) return null;
        ByteBuffer hb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int count = Short.toUnsignedInt(hb.getShort(12)) + Short.toUnsignedInt(hb.getShort(14));
        if (count <= 0 || count > 1024) return null;

        byte[] entries = readSlice(raf, dirOffset + 16, count * 8);
        if (entries == null) return null;
        ByteBuffer eb = ByteBuffer.wrap(entries).order(ByteOrder.LITTLE_ENDIAN);

        for (int i = 0; i < count; i++) {
            int field2 = eb.getInt(i * 8 + 4);
            boolean isDir = (field2 & 0x80000000) != 0;
            long relOffset = field2 & 0x7fffffffL;
            if (!isDir) {
                long dataEntryOffset = rvaToFileOffset(resourceTableRva + relOffset);
                if (dataEntryOffset >= 0) {
                    return readDataEntry(raf, dataEntryOffset, resourceId);
                }
            }
        }
        return null;
    }

    private ResourceDataEntry readDataEntry(RandomAccessFile raf, long offset, int resourceId) throws IOException {
        byte[] bytes = readSlice(raf, offset, 16);
        if (bytes == null) return null;
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        long dataRva = Integer.toUnsignedLong(bb.getInt(0));
        int size = bb.getInt(4);
        if (dataRva == 0 || size <= 0) return null;
        return new ResourceDataEntry(resourceId, dataRva, size);
    }

    private List<Integer> parseGroupIconIds(RandomAccessFile raf, ResourceDataEntry groupEntry) throws IOException {
        ArrayList<Integer> ids = new ArrayList<>();
        if (groupEntry == null || groupEntry.size < 6 || groupEntry.size > MAX_GROUP_BYTES) return ids;
        long offset = rvaToFileOffset(groupEntry.dataRva);
        byte[] data = readSlice(raf, offset, groupEntry.size);
        if (data == null || data.length < 6) return ids;

        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int idType = Short.toUnsignedInt(bb.getShort(2));
        int idCount = Short.toUnsignedInt(bb.getShort(4));
        if (idType != 1 || idCount <= 0) return ids;

        int maxEntries = (data.length - 6) / 14;
        int count = Math.min(idCount, maxEntries);
        for (int i = 0; i < count; i++) {
            int entryOffset = 6 + i * 14;
            int iconId = Short.toUnsignedInt(bb.getShort(entryOffset + 12));
            if (iconId > 0) ids.add(iconId);
        }
        return ids;
    }

    private Bitmap decodeBestFromEntries(RandomAccessFile raf, List<ResourceDataEntry> entries) throws IOException {
        DecodedCandidate best = null;
        for (ResourceDataEntry entry : entries) {
            if (entry == null || entry.size <= 0 || entry.size > MAX_ICON_BYTES) continue;
            long fileOffset = rvaToFileOffset(entry.dataRva);
            byte[] iconBytes = readSlice(raf, fileOffset, entry.size);
            if (iconBytes == null) continue;

            DecodedCandidate candidate = decodeIconBytes(iconBytes);
            if (candidate != null && candidate.isBetterThan(best)) {
                if (best != null && best.bitmap != null) best.bitmap.recycle();
                best = candidate;
            }
            else if (candidate != null && candidate.bitmap != null) {
                candidate.bitmap.recycle();
            }
        }
        return best != null ? best.bitmap : null;
    }

    private static boolean isPngBytes(byte[] data) {
        return data.length >= 8
            && (data[0] & 0xff) == 0x89
            && data[1] == 'P' && data[2] == 'N' && data[3] == 'G'
            && data[4] == 0x0d && data[5] == 0x0a && data[6] == 0x1a && data[7] == 0x0a;
    }

    private static int computeTier(int width, int bitCount, boolean isPng) {
        boolean highQuality = isPng || bitCount >= 32;
        if (width >= 32) return highQuality ? 4 : 3;
        return highQuality ? 2 : 1;
    }

    static DecodedCandidate decodeIconBytes(byte[] data) {
        if (data == null || data.length < 8) return null;

        if (isPngBytes(data)) {
            Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
            if (bmp == null || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) return null;
            int width = bmp.getWidth();
            return new DecodedCandidate(bmp, computeTier(width, 32, true), 32, width, true);
        }

        if (data.length < 40) return null;
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int headerSize = bb.getInt(0);
        int width = bb.getInt(4);
        int rawHeight = bb.getInt(8);
        int bitCount = Short.toUnsignedInt(bb.getShort(14));
        int compression = bb.getInt(16);
        int clrUsed = bb.getInt(32);

        if (headerSize < 40 || headerSize > data.length) return null;
        if (width <= 0 || width > 512) return null;
        if (compression != 0 && !(compression == 3 && bitCount == 32)) return null;
        if (bitCount != 32 && bitCount != 24 && bitCount != 8 && bitCount != 4 && bitCount != 1) return null;

        boolean topDown = rawHeight < 0;
        int height = Math.abs(rawHeight) / 2;
        if (height <= 0) height = width;
        if (height > 512) return null;

        int paletteOffset = headerSize;
        int paletteEntries = 0;
        int xorOffset;
        if (bitCount <= 8) {
            paletteEntries = (clrUsed > 0 && clrUsed <= 256) ? clrUsed : (1 << bitCount);
            xorOffset = paletteOffset + paletteEntries * 4;
        }
        else {
            xorOffset = headerSize + (compression == 3 && headerSize == 40 ? 12 : 0);
        }

        int xorRowStride = ((width * bitCount + 31) / 32) * 4;
        long xorSize = (long) xorRowStride * height;
        if (xorOffset < 0 || xorOffset + xorSize > data.length) return null;

        int andOffset = (int) (xorOffset + xorSize);
        int andRowStride = ((width + 31) / 32) * 4;
        boolean hasAndMask = andOffset + (long) andRowStride * height <= data.length;

        int[] argb = new int[width * height];
        boolean anyAlphaNonZero = false;

        for (int y = 0; y < height; y++) {
            int srcY = topDown ? y : (height - 1 - y);
            int xorRow = xorOffset + srcY * xorRowStride;
            int andRow = andOffset + srcY * andRowStride;
            int dstRow = y * width;

            for (int x = 0; x < width; x++) {
                int r, g, b, a;
                if (bitCount == 32) {
                    int p = xorRow + x * 4;
                    b = data[p] & 0xff;
                    g = data[p + 1] & 0xff;
                    r = data[p + 2] & 0xff;
                    a = data[p + 3] & 0xff;
                    if (a != 0) anyAlphaNonZero = true;
                }
                else if (bitCount == 24) {
                    int p = xorRow + x * 3;
                    b = data[p] & 0xff;
                    g = data[p + 1] & 0xff;
                    r = data[p + 2] & 0xff;
                    a = 0xff;
                }
                else {
                    int idx;
                    if (bitCount == 8) {
                        idx = data[xorRow + x] & 0xff;
                    }
                    else if (bitCount == 4) {
                        int byteVal = data[xorRow + (x >> 1)] & 0xff;
                        idx = (x & 1) == 0 ? (byteVal >> 4) : (byteVal & 0x0f);
                    }
                    else {
                        int byteVal = data[xorRow + (x >> 3)] & 0xff;
                        idx = (byteVal >> (7 - (x & 7))) & 1;
                    }
                    if (idx >= paletteEntries) idx = 0;
                    int pal = paletteOffset + idx * 4;
                    b = data[pal] & 0xff;
                    g = data[pal + 1] & 0xff;
                    r = data[pal + 2] & 0xff;
                    a = 0xff;
                }

                if (bitCount < 32 && hasAndMask) {
                    int maskByte = data[andRow + (x >> 3)] & 0xff;
                    boolean transparent = ((maskByte >> (7 - (x & 7))) & 1) != 0;
                    if (transparent) a = 0;
                }

                argb[dstRow + x] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }

        // Legacy 32-bit DIB icons often store 0 in every alpha byte and rely on the 1-bpp AND mask.
        if (bitCount == 32 && !anyAlphaNonZero) {
            boolean anyOpaque = false;
            for (int y = 0; y < height; y++) {
                int srcY = topDown ? y : (height - 1 - y);
                int andRow = andOffset + srcY * andRowStride;
                int dstRow = y * width;
                for (int x = 0; x < width; x++) {
                    boolean transparent = false;
                    if (hasAndMask) {
                        int maskByte = data[andRow + (x >> 3)] & 0xff;
                        transparent = ((maskByte >> (7 - (x & 7))) & 1) != 0;
                    }
                    int a = transparent ? 0 : 0xff;
                    if (!transparent) anyOpaque = true;
                    argb[dstRow + x] = (a << 24) | (argb[dstRow + x] & 0x00ffffff);
                }
            }
            if (!anyOpaque) {
                for (int i = 0; i < argb.length; i++) {
                    argb[i] = 0xff000000 | (argb[i] & 0x00ffffff);
                }
            }
        }

        // Verify the icon isn't completely invisible (all alpha == 0).
        boolean hasVisiblePixel = false;
        for (int pixel : argb) {
            if ((pixel & 0xff000000) != 0) {
                hasVisiblePixel = true;
                break;
            }
        }
        if (!hasVisiblePixel) return null;

        Bitmap bitmap = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888);
        return new DecodedCandidate(bitmap, computeTier(width, bitCount, false), bitCount, width, false);
    }

    private Bitmap extractIcon(int iconIndex) {
        if (peFile == null || !peFile.isFile()) return null;

        try (RandomAccessFile raf = new RandomAccessFile(peFile, "r")) {
            if (!parseHeaders(raf)) return null;

            ArrayList<ResourceDataEntry> allIcons = new ArrayList<>();
            HashMap<Integer, ResourceDataEntry> iconsById = new HashMap<>();
            readResourceTypeEntries(raf, RT_ICON, allIcons, iconsById);
            if (allIcons.isEmpty()) return null;

            ArrayList<ResourceDataEntry> groups = new ArrayList<>();
            readResourceTypeEntries(raf, RT_GROUP_ICON, groups, null);

            if (!groups.isEmpty()) {
                int groupIdx = (iconIndex >= 0 && iconIndex < groups.size()) ? iconIndex : 0;
                List<Integer> groupIconIds = parseGroupIconIds(raf, groups.get(groupIdx));
                if (!groupIconIds.isEmpty()) {
                    ArrayList<ResourceDataEntry> groupEntries = new ArrayList<>();
                    for (int id : groupIconIds) {
                        ResourceDataEntry entry = iconsById.get(id);
                        if (entry != null) groupEntries.add(entry);
                    }
                    Bitmap fromGroup = decodeBestFromEntries(raf, groupEntries);
                    if (fromGroup != null) return fromGroup;
                }
            }

            if (iconIndex >= 0 && iconIndex < allIcons.size()) {
                ArrayList<ResourceDataEntry> single = new ArrayList<>(1);
                single.add(allIcons.get(iconIndex));
                Bitmap fromSingle = decodeBestFromEntries(raf, single);
                if (fromSingle != null) return fromSingle;
            }

            return decodeBestFromEntries(raf, allIcons);
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    public static Bitmap extractIcon(File peFile) {
        return extractIcon(peFile, -1);
    }

    public static Bitmap extractIcon(File peFile, int iconIndex) {
        return (new PEParser(peFile)).extractIcon(iconIndex);
    }
}
