package com.winlator.mkxp;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Entry names of game zips. Some Windows zip tools store names in the local
 * code page (e.g. Shift-JIS) and put the UTF-8 name in an Info-ZIP Unicode
 * Path extra field (0x7075); our PhysFS reads that field too, so such zips run.
 */
final class ZipNames {
    private static final int UNICODE_PATH_FIELD = 0x7075;

    private ZipNames() {}

    /** Opens a zip so names without the UTF-8 flag keep their raw bytes. */
    static ZipFile open(File file) throws IOException {
        return new ZipFile(file, StandardCharsets.ISO_8859_1);
    }

    /** The entry's real name, or null when it can't be read as UTF-8. */
    static String name(ZipEntry entry) {
        String name = entry.getName();
        if (name == null) return null;
        for (int i = 0; i < name.length(); i++) {
            // decoded as UTF-8 already (the entry has the UTF-8 flag)
            if (name.charAt(i) > 0xFF) return name;
        }
        byte[] raw = name.getBytes(StandardCharsets.ISO_8859_1);
        String utf8 = decodeUtf8(raw);
        if (utf8 != null) return utf8;
        return unicodePathName(entry.getExtra(), raw);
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

    /* The field is: version 1, CRC-32 of the stored name, UTF-8 name. A CRC
     * mismatch means the name was changed by a tool unaware of the field. */
    private static String unicodePathName(byte[] extra, byte[] raw) {
        if (extra == null) return null;
        int pos = 0;
        while (pos + 4 <= extra.length) {
            int id = (extra[pos] & 0xFF) | (extra[pos + 1] & 0xFF) << 8;
            int len = (extra[pos + 2] & 0xFF) | (extra[pos + 3] & 0xFF) << 8;
            if (pos + 4 + len > extra.length) break;
            if (id == UNICODE_PATH_FIELD && len > 5 && extra[pos + 4] == 1) {
                long crc = (extra[pos + 5] & 0xFFL) | (extra[pos + 6] & 0xFFL) << 8
                    | (extra[pos + 7] & 0xFFL) << 16 | (extra[pos + 8] & 0xFFL) << 24;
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
}
