package com.winlator.html5;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import org.json.JSONObject;

/**
 * Read-only view of a game packed as a zip: package.nw / app.nw, or a zip
 * appended to the game's .exe (how NW.js games are often shipped). The zip
 * may start anywhere in the file; offsets are corrected for the data in
 * front of it. Only "stored" and "deflate" entries are supported.
 * Electron's app.asar is read too: a JSON index followed by the files.
 * A plain .zip of a game folder may hold the game below a folder of its own:
 * {@link #open(File, String)} gives that folder as the root.
 */
public class Html5Archive {
    private static final int EOCD_SIGNATURE = 0x06054b50;
    private static final int ZIP64_EOCD_SIGNATURE = 0x06064b50;
    private static final int ZIP64_LOCATOR_SIGNATURE = 0x07064b50;
    private static final int CENTRAL_SIGNATURE = 0x02014b50;
    private static final int LOCAL_SIGNATURE = 0x04034b50;
    private static final int MAX_COMMENT = 0xffff;

    public static class Entry {
        public final String name;
        final int method;
        final long compressedSize;
        public final long size;
        final long localHeaderOffset;
        /** where the data starts when known up front (asar), otherwise -1 */
        final long dataOffset;
        public final long time;

        /** stored entries can be read from any offset; compressed ones only from the start */
        public boolean isCompressed() {
            return method != 0;
        }

        Entry(String name, int method, long compressedSize, long size, long localHeaderOffset, long time) {
            this(name, method, compressedSize, size, localHeaderOffset, -1, time);
        }

        Entry(String name, int method, long compressedSize, long size, long localHeaderOffset, long dataOffset, long time) {
            this.name = name;
            this.method = method;
            this.compressedSize = compressedSize;
            this.size = size;
            this.localHeaderOffset = localHeaderOffset;
            this.dataOffset = dataOffset;
            this.time = time;
        }
    }

    /* the last archives opened, with their whole index: a scan opens every zip
     * of a folder once, and keeping them all ran the app out of memory */
    private static final int CACHE_SIZE = 8;
    private static final LinkedHashMap<String, Html5Archive> cache = new LinkedHashMap<String, Html5Archive>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Html5Archive> eldest) {
            return size() > CACHE_SIZE;
        }
    };

    public final File file;
    private final long fileLength;
    private final long fileTime;
    /** for a root folder view: the whole archive it was made from */
    private Html5Archive whole;
    private final HashMap<String, Entry> entries = new HashMap<>();
    private final HashMap<String, Entry> entriesByLowerName = new HashMap<>();
    private final HashMap<String, Set<String>> directories = new HashMap<>();
    private final HashMap<String, String> directoriesByLowerName = new HashMap<>();
    /** names asked for that only a damaged copy's names match (Html5MojibakeNames), null if none */
    private final HashMap<String, String> repairedNames = new HashMap<>();

    private Html5Archive(File file) {
        this.file = file;
        this.fileLength = file.length();
        this.fileTime = file.lastModified();
    }

    /** the archive in file, or null when the file holds no readable zip */
    public static Html5Archive open(File file) {
        if (file == null || !file.isFile()) return null;
        String key = file.getAbsolutePath();
        synchronized (cache) {
            Html5Archive archive = cache.get(key);
            if (archive != null && archive.fileLength == file.length() && archive.fileTime == file.lastModified()) return archive;
            archive = new Html5Archive(file);
            try {
                if (!archive.readIndex()) archive = null;
            }
            catch (IOException | RuntimeException e) {
                archive = null;
            }
            if (archive != null) cache.put(key, archive);
            else cache.remove(key);
            return archive;
        }
    }

    /**
     * The part of the archive below root ("Game/" or "Game/resources/app"), with
     * paths relative to it; root "" or null is the whole archive.
     */
    public static Html5Archive open(File file, String root) {
        Html5Archive archive = open(file);
        String prefix = normalize(root);
        if (archive == null || prefix == null || prefix.isEmpty()) return archive;
        String key = file.getAbsolutePath() + "!/" + prefix;
        synchronized (cache) {
            Html5Archive view = cache.get(key);
            if (view != null && view.whole == archive) return view;
            view = archive.subArchive(prefix);
            if (view != null) cache.put(key, view);
            else cache.remove(key);
            return view;
        }
    }

    private Html5Archive subArchive(String prefix) {
        Html5Archive view = new Html5Archive(file);
        view.whole = this;
        String start = prefix + "/";
        for (String dir : directories.keySet()) {
            if (dir.startsWith(start)) view.addDirectory(dir.substring(start.length()));
        }
        view.addDirectory("");
        for (Entry entry : entries.values()) {
            if (!entry.name.startsWith(start)) continue;
            String name = entry.name.substring(start.length());
            Entry copy = new Entry(name, entry.method, entry.compressedSize, entry.size, entry.localHeaderOffset, entry.dataOffset, entry.time);
            view.entries.put(name, copy);
            view.entriesByLowerName.put(name.toLowerCase(Locale.ENGLISH), copy);
            view.addDirectory(parentOf(name));
            view.directories.get(parentOf(name)).add(baseName(name));
        }
        return view.entries.isEmpty() ? null : view;
    }

    private boolean readIndex() throws IOException {
        if (file.getName().toLowerCase(Locale.ENGLISH).endsWith(".asar")) return readAsarIndex();
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            if (length < 22) return false;

            int tailSize = (int)Math.min(length, 22 + MAX_COMMENT);
            byte[] tail = new byte[tailSize];
            raf.seek(length - tailSize);
            raf.readFully(tail);

            int eocd = -1;
            for (int i = tailSize - 22; i >= 0; i--) {
                if (getInt(tail, i) == EOCD_SIGNATURE && i + 22 + getShort(tail, i + 20) <= tailSize) {
                    eocd = i;
                    break;
                }
            }
            if (eocd < 0) return false;

            long count = getShort(tail, eocd + 10);
            long centralSize = getInt(tail, eocd + 12) & 0xffffffffL;
            long centralOffset = getInt(tail, eocd + 16) & 0xffffffffL;

            long eocdPosition = length - tailSize + eocd;
            // where the central directory ends: the end record, or the zip64 end record before it
            long centralEnd = eocdPosition;
            if (count == 0xffff || centralSize == 0xffffffffL || centralOffset == 0xffffffffL) {
                // zip64 (over 65535 files or 4 GB): the locator sits just before the end record,
                // and the zip64 end record normally just before the locator
                if (eocdPosition < 20 + 56) return false;
                byte[] locator = new byte[20];
                raf.seek(eocdPosition - 20);
                raf.readFully(locator);
                if (getInt(locator, 0) != ZIP64_LOCATOR_SIGNATURE) return false;
                long recordPosition = eocdPosition - 20 - 56;
                byte[] record = new byte[56];
                raf.seek(recordPosition);
                raf.readFully(record);
                if (getInt(record, 0) != ZIP64_EOCD_SIGNATURE) {
                    recordPosition = getLong(locator, 8);
                    if (recordPosition < 0 || recordPosition + 56 > length) return false;
                    raf.seek(recordPosition);
                    raf.readFully(record);
                    if (getInt(record, 0) != ZIP64_EOCD_SIGNATURE) return false;
                }
                count = getLong(record, 32);
                centralSize = getLong(record, 40);
                centralOffset = getLong(record, 48);
                centralEnd = recordPosition;
            }

            long centralStart = centralEnd - centralSize;
            if (centralStart < 0 || centralSize > Integer.MAX_VALUE) return false;
            // bytes in front of the zip (an .exe) shift every offset
            long shift = centralStart - centralOffset;
            if (shift < 0) return false;

            byte[] central = new byte[(int)centralSize];
            raf.seek(centralStart);
            raf.readFully(central);

            Charset cp437 = Charset.forName("IBM437");
            int position = 0;
            for (int i = 0; i < count; i++) {
                if (position + 46 > central.length || getInt(central, position) != CENTRAL_SIGNATURE) return false;
                int flags = getShort(central, position + 8);
                int method = getShort(central, position + 10);
                int dosTime = getInt(central, position + 12);
                long compressedSize = getInt(central, position + 20) & 0xffffffffL;
                long size = getInt(central, position + 24) & 0xffffffffL;
                int nameLength = getShort(central, position + 28);
                int extraLength = getShort(central, position + 30);
                int commentLength = getShort(central, position + 32);
                long localOffset = getInt(central, position + 42) & 0xffffffffL;
                if (position + 46 + nameLength + extraLength > central.length) return false;
                if (size == 0xffffffffL || compressedSize == 0xffffffffL || localOffset == 0xffffffffL) {
                    // zip64 extra field (id 1): the 64-bit values, only those that did not fit
                    int extra = position + 46 + nameLength, extraEnd = extra + extraLength;
                    while (extra + 4 <= extraEnd) {
                        int id = getShort(central, extra), dataLength = getShort(central, extra + 2);
                        int data = extra + 4;
                        if (id == 1) {
                            if (size == 0xffffffffL && data + 8 <= extraEnd) { size = getLong(central, data); data += 8; }
                            if (compressedSize == 0xffffffffL && data + 8 <= extraEnd) { compressedSize = getLong(central, data); data += 8; }
                            if (localOffset == 0xffffffffL && data + 8 <= extraEnd) localOffset = getLong(central, data);
                            break;
                        }
                        extra = data + dataLength;
                    }
                }

                Charset charset = (flags & 0x800) != 0 ? StandardCharsets.UTF_8 : cp437;
                String name = new String(central, position + 46, nameLength, charset).replace('\\', '/');
                // names written by Windows tools are often UTF-8 without the flag, or Shift-JIS on
                // Japanese Windows
                if (charset == cp437 && !isAscii(central, position + 46, nameLength)) {
                    // the Unicode Path field first: a Shift-JIS name can also be valid UTF-8 by chance
                    String unicode = unicodePathName(central, position + 46, nameLength, position + 46 + nameLength, extraLength);
                    if (unicode != null) name = unicode.replace('\\', '/');
                    else {
                        Charset guess = isUtf8(central, position + 46, nameLength) ? StandardCharsets.UTF_8 : SHIFT_JIS;
                        name = new String(central, position + 46, nameLength, guess).replace('\\', '/');
                    }
                }
                position += 46 + nameLength + extraLength + commentLength;

                while (name.startsWith("/")) name = name.substring(1);
                if (name.isEmpty() || name.contains("../")) continue;
                if (name.endsWith("/")) {
                    addDirectory(name.substring(0, name.length() - 1));
                    continue;
                }
                if ((flags & 1) != 0) continue; // encrypted
                Entry entry = new Entry(name, method, compressedSize, size, localOffset + shift, dosToJavaTime(dosTime));
                entries.put(name, entry);
                entriesByLowerName.put(name.toLowerCase(Locale.ENGLISH), entry);
                addDirectory(parentOf(name));
                directories.get(parentOf(name)).add(baseName(name));
            }
        }
        return !entries.isEmpty();
    }

    /**
     * asar: a pickle holding the size of the header, then a pickle holding the
     * JSON index; file offsets count from the end of the header.
     */
    private boolean readAsarIndex() throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            if (raf.length() < 16) return false;
            byte[] head = new byte[16];
            raf.readFully(head);
            if (getInt(head, 0) != 4) return false;
            long headerSize = getInt(head, 4) & 0xffffffffL;
            long jsonLength = getInt(head, 12) & 0xffffffffL;
            if (jsonLength > headerSize || 8 + headerSize > raf.length() || jsonLength > 64 * 1024 * 1024) return false;
            byte[] json = new byte[(int)jsonLength];
            raf.readFully(json);
            JSONObject root = new JSONObject(new String(json, StandardCharsets.UTF_8));
            addAsarDirectory(root, "", 8 + headerSize);
        }
        catch (org.json.JSONException e) {
            return false;
        }
        return !entries.isEmpty();
    }

    private void addAsarDirectory(JSONObject node, String dir, long base) {
        addDirectory(dir);
        JSONObject files = node.optJSONObject("files");
        if (files == null) return;
        java.util.Iterator<String> names = files.keys();
        while (names.hasNext()) {
            String name = names.next();
            JSONObject child = files.optJSONObject(name);
            if (child == null || name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/")) continue;
            String path = dir.isEmpty() ? name : dir + "/" + name;
            if (child.has("files")) {
                addAsarDirectory(child, path, base);
                continue;
            }
            // unpacked files live next to the archive, links are not followed
            if (child.optBoolean("unpacked") || child.has("link") || !child.has("offset")) continue;
            long offset;
            try {
                offset = Long.parseLong(child.optString("offset"));
            }
            catch (NumberFormatException e) {
                continue;
            }
            long size = child.optLong("size", 0);
            Entry entry = new Entry(path, 0, size, size, -1, base + offset, fileTime);
            entries.put(path, entry);
            entriesByLowerName.put(path.toLowerCase(Locale.ENGLISH), entry);
            directories.get(dir).add(name);
        }
    }

    private void addDirectory(String dir) {
        if (directories.containsKey(dir)) return;
        directories.put(dir, new LinkedHashSet<>());
        directoriesByLowerName.putIfAbsent(dir.toLowerCase(Locale.ENGLISH), dir);
        if (dir.isEmpty()) return;
        String parent = parentOf(dir);
        addDirectory(parent);
        directories.get(parent).add(baseName(dir));
    }

    private static String parentOf(String name) {
        int slash = name.lastIndexOf('/');
        return slash >= 0 ? name.substring(0, slash) : "";
    }

    private static String baseName(String name) {
        return name.substring(name.lastIndexOf('/') + 1);
    }

    /** "a/b.txt", "/a/b.txt" and "a\\b.txt" all name the same entry */
    static String normalize(String path) {
        if (path == null) return null;
        path = path.replace('\\', '/');
        ArrayList<String> parts = new ArrayList<>();
        for (String part : path.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                if (parts.isEmpty()) return null;
                parts.remove(parts.size() - 1);
            }
            else parts.add(part);
        }
        return String.join("/", parts);
    }

    public Entry getEntry(String path) {
        String name = normalize(path);
        if (name == null) return null;
        Entry entry = entries.get(name);
        // Windows paths are case-insensitive and games rely on it
        if (entry == null) entry = entriesByLowerName.get(name.toLowerCase(Locale.ENGLISH));
        if (entry == null) {
            String repaired = repairName(name);
            if (repaired != null) entry = entries.get(repaired);
        }
        return entry;
    }

    private Boolean modeSuffixNames;

    /** some entries have a file mode on the end of their names (Html5MojibakeNames) */
    private boolean hasModeSuffixNames() {
        synchronized (repairedNames) {
            if (modeSuffixNames == null) {
                boolean found = false;
                for (String entryName : entries.keySet()) {
                    if (Html5MojibakeNames.endsWithMode(entryName)) {
                        found = true;
                        break;
                    }
                }
                modeSuffixNames = found;
            }
            return modeSuffixNames;
        }
    }

    /** the archive's damaged spelling of a path, part by part, or null */
    private String repairName(String name) {
        boolean ascii = true;
        for (int i = 0; i < name.length() && ascii; i++) ascii = name.charAt(i) < 0x80;
        if (ascii && !hasModeSuffixNames()) return null;
        synchronized (repairedNames) {
            if (repairedNames.containsKey(name)) return repairedNames.get(name);
        }
        String path = "";
        String[] parts = name.split("/");
        for (int i = 0; i < parts.length && path != null; i++) {
            String candidate = path.isEmpty() ? parts[i] : path + "/" + parts[i];
            String dir = directoryName(candidate);
            Entry entry = i == parts.length - 1 ? entriesByLowerName.get(candidate.toLowerCase(Locale.ENGLISH)) : null;
            if (dir != null) path = dir;
            else if (entry != null) path = entry.name;
            else {
                Set<String> names = directories.get(path);
                String match = Html5MojibakeNames.find(parts[i], names);
                path = match == null ? null : (path.isEmpty() ? match : path + "/" + match);
            }
        }
        synchronized (repairedNames) {
            repairedNames.put(name, path);
        }
        return path;
    }

    public boolean isDirectory(String path) {
        return directoryName(path) != null;
    }

    /** the archive's spelling of a directory; Windows paths are case-insensitive */
    private String directoryName(String path) {
        String name = normalize(path);
        if (name == null || directories.containsKey(name)) return name;
        return directoriesByLowerName.get(name.toLowerCase(Locale.ENGLISH));
    }

    /** names in a directory of the archive, or null if there is no such directory */
    public List<String> list(String path) {
        String name = directoryName(path);
        Set<String> names = name != null ? directories.get(name) : null;
        return names != null ? new ArrayList<>(names) : null;
    }

    public InputStream openStream(Entry entry) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        if (entry.dataOffset >= 0) {
            raf.seek(entry.dataOffset);
            return new BoundedInputStream(raf, entry.compressedSize);
        }
        try {
            raf.seek(entry.localHeaderOffset);
            byte[] header = new byte[30];
            raf.readFully(header);
            if (getInt(header, 0) != LOCAL_SIGNATURE) throw new IOException("bad local header: " + entry.name);
            long dataStart = entry.localHeaderOffset + 30 + getShort(header, 26) + getShort(header, 28);
            raf.seek(dataStart);
        }
        catch (IOException e) {
            raf.close();
            throw e;
        }

        InputStream raw = new BoundedInputStream(raf, entry.compressedSize);
        if (entry.method == 0) return raw;
        if (entry.method == 8) {
            final Inflater inflater = new Inflater(true);
            return new InflaterInputStream(raw, inflater, 64 * 1024) {
                private boolean closed;

                @Override
                public void close() throws IOException {
                    if (closed) return;
                    closed = true;
                    super.close();
                    inflater.end();
                }
            };
        }
        raw.close();
        throw new IOException("unsupported compression " + entry.method + ": " + entry.name);
    }

    public byte[] read(Entry entry) throws IOException {
        try (InputStream input = openStream(entry)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream((int)Math.min(entry.size, 64 * 1024 * 1024));
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = input.read(buffer)) > 0) output.write(buffer, 0, n);
            return output.toByteArray();
        }
    }

    private static final Charset SHIFT_JIS = Charset.forName("windows-31j");

    private static boolean isUtf8(byte[] data, int offset, int length) {
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data, offset, length));
            return true;
        }
        catch (CharacterCodingException e) {
            return false;
        }
    }

    /** Info-ZIP Unicode Path field (0x7075): version 1, CRC-32 of the stored name, UTF-8 name. */
    private static String unicodePathName(byte[] data, int nameOffset, int nameLength, int extraOffset, int extraLength) {
        int pos = extraOffset, end = extraOffset + extraLength;
        while (pos + 4 <= end) {
            int id = getShort(data, pos), length = getShort(data, pos + 2);
            if (pos + 4 + length > end) break;
            if (id == 0x7075 && length > 5 && data[pos + 4] == 1) {
                CRC32 crc = new CRC32();
                crc.update(data, nameOffset, nameLength);
                if ((getInt(data, pos + 5) & 0xffffffffL) != crc.getValue()) return null;
                if (!isUtf8(data, pos + 9, length - 5)) return null;
                return new String(data, pos + 9, length - 5, StandardCharsets.UTF_8);
            }
            pos += 4 + length;
        }
        return null;
    }

    private static long getLong(byte[] data, int offset) {
        return (getInt(data, offset) & 0xffffffffL) | (long)getInt(data, offset + 4) << 32;
    }

    private static boolean isAscii(byte[] data, int offset, int length) {
        for (int i = 0; i < length; i++) if (data[offset + i] < 0) return false;
        return true;
    }

    private static int getShort(byte[] data, int offset) {
        return (data[offset] & 0xff) | (data[offset + 1] & 0xff) << 8;
    }

    private static int getInt(byte[] data, int offset) {
        return (data[offset] & 0xff) | (data[offset + 1] & 0xff) << 8 | (data[offset + 2] & 0xff) << 16 | (data[offset + 3] & 0xff) << 24;
    }

    private static long dosToJavaTime(int dosTime) {
        java.util.Calendar calendar = java.util.Calendar.getInstance();
        calendar.set(((dosTime >> 25) & 0x7f) + 1980, ((dosTime >> 21) & 0x0f) - 1, (dosTime >> 16) & 0x1f,
                     (dosTime >> 11) & 0x1f, (dosTime >> 5) & 0x3f, (dosTime << 1) & 0x3e);
        calendar.set(java.util.Calendar.MILLISECOND, 0);
        return calendar.getTimeInMillis();
    }

    /** reads at most count bytes from an already positioned file, then closes it */
    private static class BoundedInputStream extends InputStream {
        private final RandomAccessFile file;
        private long remaining;

        BoundedInputStream(RandomAccessFile file, long count) {
            this.file = file;
            this.remaining = count;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = file.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (remaining <= 0) return -1;
            int n = file.read(buffer, offset, (int)Math.min(length, remaining));
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long count = Math.min(n, remaining);
            if (count <= 0) return 0;
            file.seek(file.getFilePointer() + count);
            remaining -= count;
            return count;
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }
}
