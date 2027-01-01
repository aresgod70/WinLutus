package com.winlator.core;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the ISO 9660 / Joliet file system of a disc image (iso, cue, ccd, mds, mdf, cdi) the way
 * Windows shows it: local file times, hidden files, Shift-JIS names, and the raw sectors of
 * Mode 2 Form 2 files (CD-XA video and audio) as RIFF/CDXA. 7-Zip gives none of these.
 */
public final class DiscImageReader implements Closeable {
    private static final int SECTOR = 2048;
    private static final int RAW_SECTOR = 2352;
    private static final int BATCH = 128;
    private static final int MAX_DEPTH = 32;
    /** Sessions are at least a lead-out and a lead-in (over 11000 sectors) apart. */
    private static final int SESSION_GAP = 4500;

    public interface ProgressListener {
        /** Returns false to stop. */
        boolean onProgress(int percent);
    }

    public static final class Item {
        public final String path;
        public final boolean dir;
        final boolean hidden, form2;
        final long time;
        long size;
        /** Where the parts of the file are: start sector and length in bytes. */
        final ArrayList<long[]> extents = new ArrayList<>();

        Item(String path, boolean dir, boolean hidden, boolean form2, long time) {
            this.path = path;
            this.dir = dir;
            this.hidden = hidden;
            this.form2 = form2;
            this.time = time;
        }
    }

    public interface ItemListener {
        /** Called for each written file and folder that is hidden on the disc. */
        void onHidden(File file);
    }

    private final File data;
    private final RandomAccessFile file;
    /** Bytes from sector to sector in the image, and where the 2048 data bytes start (-1: see the sector's mode). */
    private int stride, dataOffset;
    private long start;
    /** Runs of sectors with consecutive addresses: {index in the image, disc address}. */
    private final ArrayList<int[]> runs = new ArrayList<>();
    private boolean hasData, joliet, hasUdf;
    private int rootLba, rootSize;
    private String label = "";

    /** image is the file the user picked; its data may be in another file (cue, ccd, mds). */
    public DiscImageReader(File image) throws IOException {
        data = findDataFile(image);
        file = new RandomAccessFile(data, "r");
        try {
            if (detectLayout()) {
                hasData = true;
                findVolume();
            }
        }
        catch (IOException | RuntimeException e) {
            file.close();
            throw e;
        }
    }

    @Override
    public void close() throws IOException {
        file.close();
    }

    public File getDataFile() {
        return data;
    }

    /** False for an audio CD. */
    public boolean hasData() {
        return hasData;
    }

    public boolean hasFileSystem() {
        return rootLba > 0 && rootSize > 0;
    }

    /** The disc has a UDF file system that 7-Zip can read from the data file. */
    public boolean hasPlainUdf() {
        return hasUdf && start == 0 && stride == SECTOR;
    }

    public String getLabel() {
        if (hasPlainUdf()) {
            try {
                String udfLabel = readUdfLabel();
                if (!udfLabel.isEmpty()) return udfLabel;
            }
            catch (IOException e) {}
        }
        return label;
    }

    // ---- descriptor files ----

    private static File findDataFile(File image) throws IOException {
        String ext = FileNames.extension(image);
        File found = image;
        if (ext.equals("cue")) found = findCueData(image);
        else if (ext.equals("ccd")) found = FileNames.sibling(image, FileNames.base(image) + ".img");
        else if (ext.equals("mds")) found = FileNames.sibling(image, FileNames.base(image) + ".mdf");
        if (found == null || !found.isFile()) throw new IOException("The data file of " + image.getName() + " is missing");
        return found;
    }

    /** The file with the first data track, or the first file when all tracks are audio. */
    private static File findCueData(File cue) throws IOException {
        byte[] bytes = new byte[(int)Math.min(cue.length(), 1 << 20)];
        try (RandomAccessFile in = new RandomAccessFile(cue, "r")) {
            in.readFully(bytes);
        }
        String text = decodeName(bytes, 0, bytes.length);
        Pattern filePattern = Pattern.compile("^\\s*\\uFEFF?FILE\\s+(?:\"([^\"]+)\"|(\\S+))", Pattern.CASE_INSENSITIVE);
        Pattern trackPattern = Pattern.compile("^\\s*TRACK\\s+\\d+\\s+(\\S+)", Pattern.CASE_INSENSITIVE);
        String first = null, current = null;
        for (String line : text.split("[\\r\\n]+")) {
            Matcher matcher = filePattern.matcher(line);
            if (matcher.find()) {
                current = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
                if (first == null) first = current;
                continue;
            }
            matcher = trackPattern.matcher(line);
            if (current != null && matcher.find() && !matcher.group(1).equalsIgnoreCase("AUDIO")) {
                first = current;
                break;
            }
        }
        if (first == null) return null;
        return FileNames.sibling(cue, first.substring(Math.max(first.lastIndexOf('/'), first.lastIndexOf('\\')) + 1));
    }

    private static final class FileNames {
        static String extension(File file) {
            String name = file.getName();
            int dot = name.lastIndexOf('.');
            return dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ENGLISH) : "";
        }

        static String base(File file) {
            String name = file.getName();
            int dot = name.lastIndexOf('.');
            return dot > 0 ? name.substring(0, dot) : name;
        }

        /** The file beside this one, whatever the case of its name. */
        static File sibling(File file, String name) {
            File exact = new File(file.getParentFile(), name);
            if (exact.isFile()) return exact;
            String[] names = file.getParentFile() != null ? file.getParentFile().list() : null;
            if (names != null) for (String other : names) if (other.equalsIgnoreCase(name)) return new File(file.getParentFile(), other);
            return null;
        }
    }

    // ---- sectors ----

    private boolean detectLayout() throws IOException {
        dataOffset = 0;
        stride = SECTOR;
        if (RawDiscImage.isPlain(data)) {
            runs.add(new int[]{0, 0});
            return true;
        }
        if (RawDiscImage.hasVolumeId(file, 16L * 2336 + 8)) {
            stride = 2336; // mode 2 without sync and address
            dataOffset = 8;
            runs.add(new int[]{0, 0});
            return true;
        }
        if (FileNames.extension(data).equals("cdi") && detectCdi()) return true;

        start = RawDiscImage.findSync(data, null);
        if (start < 0) {
            start = 0;
            return false;
        }
        stride = RawDiscImage.isSyncAt(file, start + 2448) && !RawDiscImage.isSyncAt(file, start + RAW_SECTOR) ? 2448 : RAW_SECTOR;
        dataOffset = -1;
        findRuns();
        return true;
    }

    /** CDI: a pregap comes before the data track, whose sectors may have no sync pattern. */
    private boolean detectCdi() throws IOException {
        byte[] head = new byte[(int)Math.min(file.length(), 2 << 20)];
        file.seek(0);
        file.readFully(head);
        for (int i = 1; i + 2336 + 5 < head.length; i++) {
            if (head[i] != 'C' || head[i - 1] != 1 || !isCd001(head, i)) continue;
            for (int size : new int[]{SECTOR, 2336}) {
                long first = i - 1 - 16L * size;
                if (first < 0 || !isCd001(head, i + size)) continue;
                start = first;
                stride = size;
                runs.add(new int[]{0, 0});
                return true;
            }
            return false;
        }
        return false;
    }

    private static boolean isCd001(byte[] b, int o) {
        return o + 5 <= b.length && b[o] == 'C' && b[o + 1] == 'D' && b[o + 2] == '0' && b[o + 3] == '0' && b[o + 4] == '1';
    }

    private int getAddressAt(int index) throws IOException {
        byte[] header = new byte[16];
        long pos = start + (long)index * stride;
        if (index < 0 || pos + header.length > file.length()) return -1;
        file.seek(pos);
        file.readFully(header);
        return RawDiscImage.isSync(header, 0) ? RawDiscImage.getAddress(header, 0) : -1;
    }

    /** The address of the sector, when the next one goes on from it: protected discs have single wrong ones. */
    private int getSureAddress(int index) throws IOException {
        int address = getAddressAt(index);
        return address >= 0 && getAddressAt(index + 1) == address + 1 ? address : -1;
    }

    /** Images of several sessions (and some of protected discs) leave parts of the disc out. */
    private void findRuns() throws IOException {
        int count = (int)((file.length() - start) / stride), step = 75;
        int first = Math.max(0, getAddressAt(0));
        runs.add(new int[]{0, first});
        int delta = first, checked = 0;
        for (int i = 1; i < count; i = i + step < count - 2 || i >= count - 2 ? i + step : count - 2) {
            int address = getSureAddress(i);
            if (address < 0) continue;
            if (address - i != delta) {
                int from = i;
                for (int j = checked + 1; j < i; j++) {
                    int a = getSureAddress(j);
                    if (a < 0 || a - j == delta) continue;
                    from = j;
                    if (a - j == address - i) break;
                    delta = a - j;
                    runs.add(new int[]{j, a});
                }
                if (address - i != delta) {
                    delta = address - i;
                    runs.add(new int[]{from, from + delta});
                }
            }
            checked = i;
        }
    }

    /** Position of a disc sector in the image, or -1 when the image doesn't have it. */
    private long getPosition(long lba) throws IOException {
        for (int i = runs.size() - 1; i >= 0; i--) {
            int[] run = runs.get(i);
            long index = run[0] + lba - run[1];
            if (lba < run[1] || (i + 1 < runs.size() && index >= runs.get(i + 1)[0])) continue;
            long pos = start + index * stride;
            return pos + stride <= file.length() || pos + Math.max(0, dataOffset) + SECTOR <= file.length() ? pos : -1;
        }
        return -1;
    }

    /**
     * Reads the data of consecutive sectors into out; raw sectors as they are for form 2 files.
     * Returns false when some are not in the image (they are zeros in out).
     */
    private boolean readSectors(long lba, int count, byte[] out, boolean raw) throws IOException {
        int size = raw ? RAW_SECTOR : SECTOR;
        boolean complete = true;
        Arrays.fill(out, 0, count * size, (byte)0);
        for (int done = 0; done < count; ) {
            long pos = getPosition(lba + done);
            if (pos < 0) {
                complete = false;
                done++;
                continue;
            }
            int n = 1;
            while (done + n < count && getPosition(lba + done + n) == pos + (long)n * stride) n++;
            byte[] buffer = new byte[n * stride];
            file.seek(pos);
            int read = RawDiscImage.readFully(file, buffer);
            for (int i = 0; i < n; i++, done++) {
                int o = i * stride, offset = raw ? 0 : dataOffset;
                if (offset < 0) offset = buffer[o + 15] == 2 ? 24 : 16;
                if (o + offset + size > read || (dataOffset < 0 && !RawDiscImage.isSync(buffer, o))) {
                    complete = false;
                    continue;
                }
                System.arraycopy(buffer, o + offset, out, done * size, size);
            }
        }
        return complete;
    }

    // ---- file system ----

    private void findVolume() throws IOException {
        // the newest session's file system describes the whole disc
        for (int i = runs.size() - 1; i >= 0; i--) {
            if (i > 0 && runs.get(i)[1] - (runs.get(i - 1)[1] + runs.get(i)[0] - runs.get(i - 1)[0]) < SESSION_GAP) continue;
            if (findVolume(runs.get(i)[1])) return;
        }
    }

    /** The descriptors are 16 sectors into the track; the image may start with the track's pregap. */
    private boolean findVolume(int trackStart) throws IOException {
        byte[] sector = new byte[SECTOR];
        boolean found = false;
        for (int i = 16; i < 16 + 84 + 150; i++) {
            if (!readSectors(trackStart + i, 1, sector, false)) {
                if (found) break;
                continue;
            }
            String id = new String(sector, 1, 5, StandardCharsets.ISO_8859_1);
            if (id.startsWith("NSR0")) hasUdf = true;
            if (!id.equals("CD001")) {
                // the UDF descriptors come after the ISO 9660 ones
                if (found && !id.equals("BEA01") && !id.startsWith("NSR0") && !id.equals("TEA01")) break;
                continue;
            }
            int type = sector[0] & 255;
            boolean isJoliet = type == 2 && sector[88] == '%' && sector[89] == '/'
                && (sector[90] == '@' || sector[90] == 'C' || sector[90] == 'E');
            if ((type == 1 && !found) || (isJoliet && !joliet)) {
                found = true;
                joliet = isJoliet;
                rootLba = le32(sector, 156 + 2);
                rootSize = le32(sector, 156 + 10);
                label = trim(joliet ? new String(sector, 40, 32, StandardCharsets.UTF_16BE) : decodeName(sector, 40, 32));
            }
        }
        return found;
    }

    private static String trim(String label) {
        int end = label.indexOf('\0');
        if (end < 0) end = label.length();
        while (end > 0 && label.charAt(end - 1) == ' ') end--;
        return label.substring(0, end);
    }

    /** Names without Joliet are usually ASCII, but Japanese discs often store Shift-JIS. */
    private static String decodeName(byte[] b, int offset, int length) {
        for (String charset : new String[]{"UTF-8", "windows-31j"}) {
            try {
                return Charset.forName(charset).newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b, offset, length)).toString();
            }
            catch (CharacterCodingException | IllegalArgumentException e) {}
        }
        return new String(b, offset, length, StandardCharsets.ISO_8859_1);
    }

    public List<Item> list() throws IOException {
        ArrayList<Item> items = new ArrayList<>();
        if (hasFileSystem()) listDirectory(rootLba, rootSize, "", 0, items);
        return items;
    }

    private void listDirectory(int lba, int size, String parent, int depth, List<Item> items) throws IOException {
        // damaged images have folders that contain themselves
        if (depth > MAX_DEPTH || size <= 0 || size > 64 << 20) return;
        int sectors = (size + SECTOR - 1) / SECTOR;
        byte[] b = new byte[sectors * SECTOR];
        readSectors(lba, sectors, b, false);

        Item unfinished = null;
        for (int o = 0; o < b.length; ) {
            int length = b[o] & 255, sectorEnd = (o / SECTOR + 1) * SECTOR, nameLength = o + 33 <= b.length ? b[o + 32] & 255 : 0;
            if (length < 34 || o + length > sectorEnd || 33 + nameLength > length) { // the rest of the sector is padding
                o = sectorEnd;
                continue;
            }
            int record = o;
            o += length;
            if (nameLength == 0 || (nameLength == 1 && (b[record + 33] == 0 || b[record + 33] == 1))) continue;

            String name = joliet ? new String(b, record + 33, nameLength & ~1, StandardCharsets.UTF_16BE)
                                 : decodeName(b, record + 33, nameLength);
            int semicolon = name.indexOf(';');
            if (semicolon >= 0) name = name.substring(0, semicolon);
            // ISO 9660 writes files without extension as "NAME."
            if (!joliet && name.length() > 1 && name.endsWith(".")) name = name.substring(0, name.length() - 1);
            if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0
                || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) continue;

            int flags = b[record + 25] & 255, extent = le32(b, record + 2);
            long bytes = le32(b, record + 10) & 0xffffffffL;
            boolean dir = (flags & 2) != 0;
            String path = parent + name;
            Item item = unfinished;
            if (item == null || !item.path.equals(path)) {
                boolean form2 = !dir && dataOffset < 0 && isForm2(b, record, length, nameLength);
                item = new Item(path, dir, (flags & 1) != 0, form2, getTime(b, record + 18));
                items.add(item);
            }
            if (dir) {
                if (extent != lba) listDirectory(extent, (int)Math.min(bytes, Integer.MAX_VALUE), path + "/", depth + 1, items);
                continue;
            }
            item.extents.add(new long[]{extent & 0xffffffffL, bytes});
            item.size += item.form2 ? 44 + (bytes + SECTOR - 1) / SECTOR * RAW_SECTOR : bytes;
            unfinished = (flags & 0x80) != 0 ? item : null; // files over 4 GB have several records
        }
    }

    /** The CD-XA record after the name tells which files have 2324-byte sectors. */
    private static boolean isForm2(byte[] b, int record, int length, int nameLength) {
        int su = 33 + nameLength + ((nameLength & 1) != 0 ? 0 : 1);
        if (su + 14 > length || b[record + su + 6] != 'X' || b[record + su + 7] != 'A') return false;
        return (b[record + su + 4] & 0x30) != 0; // mode 2 form 2, or interleaved
    }

    /** Windows takes CD times as local time and ignores their time zone; some games check them. */
    private static long getTime(byte[] b, int o) {
        int month = b[o + 1], day = b[o + 2];
        if (month < 1 || month > 12 || day < 1 || day > 31) return 0;
        return new GregorianCalendar(1900 + (b[o] & 255), month - 1, day, b[o + 3], b[o + 4], b[o + 5]).getTimeInMillis();
    }

    private static int le32(byte[] b, int o) {
        return (b[o] & 255) | (b[o + 1] & 255) << 8 | (b[o + 2] & 255) << 16 | (b[o + 3] & 255) << 24;
    }

    // ---- extraction ----

    /**
     * Writes the items into outDir. Returns how many files the image has only in part (the missing
     * part is zeros), or -1 when the listener stopped it.
     */
    public int extract(List<Item> items, File outDir, ProgressListener listener, ItemListener hiddenListener) throws IOException {
        long total = 0, done = 0;
        int incomplete = 0;
        for (Item item : items) total += item.size;
        byte[] buffer = new byte[BATCH * RAW_SECTOR];

        for (Item item : items) {
            File target = new File(outDir, item.path);
            if (item.dir) {
                if (!target.isDirectory() && !target.mkdirs()) throw new IOException("Can't create " + item.path);
                continue;
            }
            boolean complete = true;
            try (OutputStream out = new FileOutputStream(target)) {
                for (long[] extent : item.extents) {
                    long sectors = (extent[1] + SECTOR - 1) / SECTOR;
                    if (item.form2) out.write(getCdxaHeader(sectors * RAW_SECTOR));
                    for (long i = 0; i < sectors; i += BATCH) {
                        int n = (int)Math.min(BATCH, sectors - i);
                        complete &= readSectors(extent[0] + i, n, buffer, item.form2);
                        int size = item.form2 ? n * RAW_SECTOR : (int)Math.min(n * (long)SECTOR, extent[1] - i * SECTOR);
                        out.write(buffer, 0, size);
                        done += size;
                        int p = total > 0 ? (int)(done * 100 / total) : 100;
                        if (listener != null && !listener.onProgress(Math.min(p, 100))) return -1;
                    }
                }
            }
            if (!complete) incomplete++;
            if (item.time != 0) target.setLastModified(item.time);
            if (item.hidden && hiddenListener != null) hiddenListener.onHidden(target);
        }
        // after their contents, which change the time again
        for (int i = items.size() - 1; i >= 0; i--) {
            Item item = items.get(i);
            if (!item.dir) continue;
            File target = new File(outDir, item.path);
            if (item.hidden && hiddenListener != null) hiddenListener.onHidden(target);
            if (item.time != 0) target.setLastModified(item.time);
        }
        return incomplete;
    }

    /** Windows shows form 2 files as RIFF/CDXA with the whole raw sectors. */
    private static byte[] getCdxaHeader(long size) {
        byte[] header = new byte[44];
        ByteBuffer buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt((int)(size + 36));
        buffer.put("CDXAfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16);
        buffer.position(36);
        buffer.put("data".getBytes(StandardCharsets.US_ASCII)).putInt((int)size);
        return header;
    }

    // ---- UDF label ----

    /** Windows names a UDF disc after its logical volume. */
    private String readUdfLabel() throws IOException {
        byte[] b = new byte[SECTOR];
        if (!readSectors(256, 1, b, false) || le16(b, 0) != 2) return "";
        int count = Math.min(le32(b, 16) / SECTOR, 64), sector = le32(b, 20);
        String primary = "";
        for (int i = 0; i < count; i++) {
            if (!readSectors((sector & 0xffffffffL) + i, 1, b, false)) break;
            int tag = le16(b, 0);
            if (tag == 1) primary = decodeUdfName(b, 24, 32);
            else if (tag == 6) {
                String logical = decodeUdfName(b, 84, 128);
                if (!logical.isEmpty()) return logical;
            }
            else if (tag == 0 || tag == 8) break;
        }
        return primary;
    }

    /** A fixed-size field: 8 or 16 bits per character, then the text; the last byte is the used length. */
    private static String decodeUdfName(byte[] b, int offset, int size) {
        int length = Math.min(b[offset + size - 1] & 255, size - 1) - 1;
        if (length <= 0) return "";
        if (b[offset] == 8) return trim(new String(b, offset + 1, length, StandardCharsets.ISO_8859_1));
        if (b[offset] == 16) return trim(new String(b, offset + 1, length & ~1, StandardCharsets.UTF_16BE));
        return "";
    }

    private static int le16(byte[] b, int o) {
        return (b[o] & 255) | (b[o + 1] & 255) << 8;
    }
}
