package com.winlator.core;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unpacks Inno Setup installers without running them: innoextract (libinnoextract.so in the
 * native library dir, built by tools/innoextract/build-innoextract.sh) runs as a child process
 * like {@link SevenZip}; progress is read from its progress bar, cancel = kill the process.
 */
public final class InnoExtract {
    private static final int MAX_SCAN = 16 << 20;
    private static final Pattern PERCENT = Pattern.compile("(\\d{1,3})(?:\\.\\d)?%");

    private static final byte[][] TABLE_MAGICS = {
        {'r', 'D', 'l', 'P', 't', 'S'},
        {'n', 'S', '5', 'W', '7', 'd', 'T', (byte)0x83, (byte)0xaa, 0x1b, 0x0f, 'j'},
    };

    private static String cachedKey;
    private static boolean cachedResult;

    private InnoExtract() {}

    public static File getExecutable(Context context) {
        return new File(context.getApplicationInfo().nativeLibraryDir, "libinnoextract.so");
    }

    /**
     * Whether the file is an Inno Setup installer: old ones have "Inno" at 0x30, newer ones keep
     * the loader offset table in a resource, so only the PE resource section is searched.
     */
    public static synchronized boolean isInstaller(File file) {
        String name = file.getName().toLowerCase(Locale.ENGLISH);
        if (!name.endsWith(".exe") || !file.isFile()) return false;
        String key = file.getAbsolutePath() + ":" + file.length() + ":" + file.lastModified();
        if (key.equals(cachedKey)) return cachedResult;
        boolean result = false;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            result = checkInstaller(raf);
        }
        catch (IOException e) {}
        cachedKey = key;
        cachedResult = result;
        return result;
    }

    private static boolean checkInstaller(RandomAccessFile raf) throws IOException {
        byte[] head = new byte[0x40];
        if (raf.length() < 0x1000 || raf.read(head) != head.length) return false;
        if (head[0] != 'M' || head[1] != 'Z') return false;
        if (head[0x30] == 'I' && head[0x31] == 'n' && head[0x32] == 'n' && head[0x33] == 'o') return true;

        long peOffset = le32(head, 0x3c);
        if (peOffset <= 0 || peOffset > raf.length() - 24) return false;
        byte[] pe = new byte[24];
        raf.seek(peOffset);
        raf.readFully(pe);
        if (pe[0] != 'P' || pe[1] != 'E' || pe[2] != 0 || pe[3] != 0) return false;
        int sections = le16(pe, 6);
        int optionalSize = le16(pe, 20);
        byte[] table = new byte[40 * Math.min(sections, 96)];
        raf.seek(peOffset + 24 + optionalSize);
        raf.readFully(table);
        for (int i = 0; i < table.length; i += 40) {
            if (table[i] != '.' || table[i + 1] != 'r' || table[i + 2] != 's' || table[i + 3] != 'r'
                || table[i + 4] != 'c') continue;
            long size = le32(table, i + 16);
            long start = le32(table, i + 20);
            return scan(raf, start, Math.min(size, MAX_SCAN));
        }
        return false;
    }

    private static boolean scan(RandomAccessFile raf, long start, long length) throws IOException {
        final int overlap = 16;
        byte[] buffer = new byte[256 * 1024 + overlap];
        long pos = start;
        long end = Math.min(start + length, raf.length());
        int kept = 0;
        while (pos < end) {
            raf.seek(pos);
            int n = raf.read(buffer, kept, (int)Math.min(buffer.length - kept, end - pos));
            if (n <= 0) break;
            int total = kept + n;
            for (int i = 0; i < total; i++) {
                for (byte[] magic : TABLE_MAGICS) {
                    if (i + magic.length > total) continue;
                    int j = 0;
                    while (j < magic.length && buffer[i + j] == magic[j]) j++;
                    if (j == magic.length) return true;
                }
            }
            pos += n;
            kept = Math.min(overlap, total);
            System.arraycopy(buffer, total - kept, buffer, 0, kept);
        }
        return false;
    }

    private static long le32(byte[] b, int o) {
        return (b[o] & 0xffL) | (b[o + 1] & 0xffL) << 8 | (b[o + 2] & 0xffL) << 16 | (b[o + 3] & 0xffL) << 24;
    }

    private static int le16(byte[] b, int o) {
        return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8;
    }

    /** "setup.exe" -> "setup". */
    public static String getBaseName(File installer) {
        String name = installer.getName();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name + "_files";
    }

    /**
     * Extracts the installer's files into outDir (app/ holds what goes to the install folder),
     * skipping the installer's own temporary files. Without a password, encrypted files are
     * reported with {@link SevenZip.Result#isWrongPassword()} so the caller can ask for one.
     */
    public static SevenZip.Result extract(Context context, File installer, File outDir, String password,
                                          SevenZip.Task task, SevenZip.ProgressListener listener) {
        ArrayList<String> command = new ArrayList<>();
        command.add(getExecutable(context).getAbsolutePath());
        command.add("-e");
        command.add("-m");
        command.add("-c0");
        command.add("-p1");
        command.add("-q");
        command.add("-d");
        command.add(outDir.getAbsolutePath());
        if (password != null && !password.isEmpty()) {
            command.add("--password");
            command.add(password);
            command.add("--check-password");
        }
        command.add(installer.getAbsolutePath());

        ArrayDeque<String> messages = new ArrayDeque<>();
        boolean[] needsPassword = {false};
        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(outDir);
            builder.redirectErrorStream(true);
            builder.environment().put("TMPDIR", context.getCacheDir().getAbsolutePath());
            process = builder.start();
        }
        catch (IOException e) {
            messages.add(e.getMessage() != null ? e.getMessage() : e.toString());
            return new SevenZip.Result(-1, false, new ArrayList<>(messages));
        }
        if (task != null) {
            task.setProcess(process);
            if (task.isCanceled()) process.destroy();
        }
        try {
            process.getOutputStream().close();
        }
        catch (IOException e) {}

        int lastPercent = -1;
        byte[] buffer = new byte[8192];
        ByteArrayOutputStream lineBytes = new ByteArrayOutputStream();
        try (InputStream in = process.getInputStream()) {
            int n;
            while ((n = in.read(buffer)) > 0) {
                for (int i = 0; i < n; i++) {
                    byte b = buffer[i];
                    if (b != '\r' && b != '\n') {
                        lineBytes.write(b);
                        continue;
                    }
                    if (lineBytes.size() == 0) continue;
                    // Drop terminal escapes ("ESC[K" before every redraw).
                    String line = lineBytes.toString("UTF-8").replaceAll("\u001b\\[[0-9;]*[A-Za-z]", "").trim();
                    lineBytes.reset();
                    if (line.isEmpty()) continue;
                    if (line.startsWith("[")) {
                        Matcher m = PERCENT.matcher(line);
                        if (m.find()) {
                            int percent = Math.min(100, Integer.parseInt(m.group(1)));
                            if (percent != lastPercent && listener != null) listener.onProgress(percent);
                            lastPercent = percent;
                        }
                        continue;
                    }
                    String l = line.toLowerCase(Locale.ENGLISH);
                    if (l.contains("use the --password option") || l.contains("incorrect password")) {
                        needsPassword[0] = true;
                        continue;
                    }
                    if (l.startsWith("- \"")) continue;
                    messages.add(line);
                    if (messages.size() > 30) messages.removeFirst();
                }
            }
        }
        catch (IOException e) {}

        int exitCode;
        try {
            exitCode = process.waitFor();
        }
        catch (InterruptedException e) {
            process.destroy();
            exitCode = -1;
        }
        boolean canceled = task != null && task.isCanceled();
        if (needsPassword[0]) {
            messages.addFirst("wrong password");
            if (exitCode == 0) exitCode = 2;
        }
        else if (exitCode != 0) exitCode = 2;
        else messages.clear();
        if (!canceled && exitCode == 0 && listener != null) listener.onProgress(100);
        return new SevenZip.Result(exitCode, canceled, new ArrayList<>(messages));
    }
}
