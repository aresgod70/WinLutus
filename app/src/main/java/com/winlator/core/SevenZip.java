package com.winlator.core;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Runs 7-Zip's console tool (lib7zz.so in the native library dir, built by tools/7zip/build-7zz.sh)
 * as a child process: native multi-threaded decoders, progress read from its -bsp1 output,
 * cancel = kill the process.
 */
public final class SevenZip {
    /** Passed as the password while none is known, so 7-Zip never waits for one on stdin. */
    private static final String NO_PASSWORD = "\u0001";

    private static final String[] ARCHIVE_EXTENSIONS = {
        "7z", "zip", "rar", "tar", "gz", "tgz", "bz2", "tbz", "tbz2", "xz", "txz", "zst", "tzst",
        "lzma", "lzh", "lha", "cab", "iso", "mdf", "wim", "arj", "cpio", "z", "001"
    };

    public interface ProgressListener {
        void onProgress(int percent);
    }

    /** A running 7-Zip process that can be cancelled from another thread. */
    public static final class Task {
        private Process process;
        private volatile boolean canceled;

        public void cancel() {
            canceled = true;
            synchronized (this) {
                if (process != null) process.destroy();
            }
        }

        void setProcess(Process process) {
            synchronized (this) {
                this.process = process;
            }
        }

        public boolean isCanceled() {
            return canceled;
        }
    }

    public static final class Result {
        public final int exitCode;
        public final boolean canceled;
        /** Non-progress output lines (errors and warnings), newest last. */
        public final List<String> messages;

        Result(int exitCode, boolean canceled, List<String> messages) {
            this.exitCode = exitCode;
            this.canceled = canceled;
            this.messages = messages;
        }

        public boolean isSuccess() {
            return exitCode == 0 && !canceled;
        }

        /** 1 = warnings only (some files could not be read/written); the rest was done. */
        public boolean hasWarningsOnly() {
            return exitCode == 1 && !canceled;
        }

        public boolean isWrongPassword() {
            for (String line : messages) {
                String l = line.toLowerCase(Locale.ENGLISH);
                if (l.contains("wrong password") || l.contains("can not open encrypted archive")
                    || l.contains("cannot open encrypted archive")) return true;
            }
            return false;
        }

        public String getErrorText() {
            StringBuilder sb = new StringBuilder();
            for (String line : messages) {
                if (line.trim().isEmpty()) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append(line.trim());
            }
            return sb.toString();
        }
    }

    public enum Format { ZIP, SEVEN_ZIP }

    private SevenZip() {}

    public static File getExecutable(Context context) {
        return new File(context.getApplicationInfo().nativeLibraryDir, "lib7zz.so");
    }

    public static boolean isArchive(File file) {
        String name = file.getName().toLowerCase(Locale.ENGLISH);
        int dot = name.lastIndexOf('.');
        if (dot < 0) return false;
        String ext = name.substring(dot + 1);
        for (String e : ARCHIVE_EXTENSIONS) {
            if (e.equals(ext)) return !ext.equals("001") || name.matches(".*\\.(7z|zip|rar|tar)\\.001");
        }
        return false;
    }

    /** Name for "Extract to <name>/": the archive name without its archive/volume extensions. */
    public static String getBaseName(File archive) {
        String name = archive.getName();
        String lower = name.toLowerCase(Locale.ENGLISH);
        String[] suffixes = {".tar.gz", ".tar.bz2", ".tar.xz", ".tar.zst", ".7z.001", ".zip.001", ".rar.001", ".tar.001"};
        for (String s : suffixes) {
            if (lower.endsWith(s)) return name.substring(0, name.length() - s.length());
        }
        String stripped = name.replaceAll("(?i)\\.part0*1\\.rar$", "");
        if (!stripped.equals(name)) return stripped;
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name + "_files";
    }

    /**
     * Whether the archive needs a password: its headers are encrypted, or any entry is.
     * Reads the headers only, so it is fast even for big archives.
     */
    public static boolean needsPassword(Context context, File archive) {
        ArrayList<String> args = new ArrayList<>();
        args.add("l");
        args.add("-slt");
        args.add("-ba");
        args.add("-p" + NO_PASSWORD);
        args.add(archive.getAbsolutePath());
        final boolean[] encryptedEntry = {false};
        Result result = run(context, args, archive.getParentFile(), null, null, (line) -> {
            if (line.startsWith("Encrypted = +")) encryptedEntry[0] = true;
        });
        return encryptedEntry[0] || result.isWrongPassword();
    }

    /** Extracts everything into outDir, overwriting existing files. */
    public static Result extract(Context context, File archive, File outDir, String password,
                                 boolean skipDuplicateRoot, Task task, ProgressListener listener) {
        if (archive.getName().toLowerCase(Locale.ENGLISH).endsWith(".mdf")) {
            try {
                if (!RawDiscImage.isPlain(archive)) return extractRawImage(context, archive, outDir, task, listener);
            }
            catch (IOException e) {
                return failure(e.toString(), task);
            }
        }
        return extractArchive(context, archive, outDir, password, skipDuplicateRoot, task, listener);
    }

    /** The UDF file system of a disc image, also when the disc has an ISO 9660 one too. */
    public static Result extractUdf(Context context, File image, File outDir, Task task, ProgressListener listener) {
        ArrayList<String> args = new ArrayList<>(Arrays.asList("x", "-tudf", image.getAbsolutePath(),
            "-o" + outDir.getAbsolutePath(), "-aoa", "-y"));
        return run(context, args, outDir, task, listener, null);
    }

    /** CD image with raw sectors: its data track goes through a temporary ISO in the cache folder. */
    private static Result extractRawImage(Context context, File image, File outDir, Task task, ProgressListener listener) {
        File iso = null;
        try {
            if (context.getCacheDir().getUsableSpace() < image.length()) return failure("No space left for a temporary copy", task);
            iso = File.createTempFile("disc-image-", ".iso", context.getCacheDir());
            boolean converted = RawDiscImage.convert(image, iso, (percent) -> {
                if (listener != null) listener.onProgress(percent * 3 / 10);
                return task == null || !task.isCanceled();
            });
            if (!converted) return failure("No data track in this image (audio CD?)", task);
            return extractArchive(context, iso, outDir, null, false, task,
                listener != null ? (percent) -> listener.onProgress(30 + percent * 7 / 10) : null);
        }
        catch (IOException e) {
            return failure(e.toString(), task);
        }
        finally {
            if (iso != null) iso.delete();
        }
    }

    private static Result failure(String message, Task task) {
        ArrayList<String> messages = new ArrayList<>();
        messages.add(message);
        return new Result(-1, task != null && task.isCanceled(), messages);
    }

    private static Result extractArchive(Context context, File archive, File outDir, String password,
                                         boolean skipDuplicateRoot, Task task, ProgressListener listener) {
        ArrayList<String> args = new ArrayList<>();
        args.add("x");
        args.add(archive.getAbsolutePath());
        args.add("-o" + outDir.getAbsolutePath());
        args.add("-aoa");
        args.add("-y");
        // Avoids <name>/<name>/... when the archive already has a single root folder of that name.
        if (skipDuplicateRoot) args.add("-spe");
        args.add("-p" + (password != null && !password.isEmpty() ? password : NO_PASSWORD));
        return run(context, args, outDir, task, listener, null);
    }

    /**
     * Creates a zip or 7z archive (no password) from files that all live in the same folder;
     * they are stored with paths relative to that folder.
     */
    public static Result compress(Context context, File archive, List<File> files, Format format, int level,
                                  Task task, ProgressListener listener) {
        ArrayList<String> args = new ArrayList<>();
        args.add("a");
        args.add(format == Format.ZIP ? "-tzip" : "-t7z");
        args.add("-mx=" + level);
        args.add("-y");
        args.add(archive.getAbsolutePath());
        File cwd = files.get(0).getParentFile();
        for (File file : files) args.add(file.getName());
        return run(context, args, cwd, task, listener, null);
    }

    private interface LineListener {
        void onLine(String line);
    }

    private static Result run(Context context, List<String> args, File cwd, Task task,
                              ProgressListener progress, LineListener lineListener) {
        ArrayList<String> command = new ArrayList<>();
        command.add(getExecutable(context).getAbsolutePath());
        command.addAll(args);
        command.add("-bso1");
        command.add("-bse1");
        command.add("-bsp1");

        ArrayDeque<String> messages = new ArrayDeque<>();
        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            if (cwd != null) builder.directory(cwd);
            builder.redirectErrorStream(true);
            builder.environment().put("TMPDIR", context.getCacheDir().getAbsolutePath());
            process = builder.start();
        }
        catch (IOException e) {
            messages.add(e.getMessage() != null ? e.getMessage() : e.toString());
            return new Result(-1, false, new ArrayList<>(messages));
        }

        if (task != null) {
            synchronized (task) {
                task.process = process;
            }
            if (task.isCanceled()) process.destroy();
        }

        try {
            process.getOutputStream().close();
        }
        catch (IOException e) {}

        int lastPercent = -1;
        StringBuilder segment = new StringBuilder();
        byte[] buffer = new byte[8192];
        java.io.ByteArrayOutputStream lineBytes = new java.io.ByteArrayOutputStream();
        try (InputStream in = process.getInputStream()) {
            int n;
            while ((n = in.read(buffer)) > 0) {
                for (int i = 0; i < n; i++) {
                    byte b = buffer[i];
                    // -bsp1 redraws its line with backspaces; '\r' and '\n' end normal lines.
                    if (b == '\b' || b == '\r' || b == '\n') {
                        if (lineBytes.size() > 0) {
                            String line = lineBytes.toString("UTF-8");
                            lineBytes.reset();
                            int percent = parsePercent(line);
                            if (percent >= 0) {
                                if (percent != lastPercent && progress != null) progress.onProgress(percent);
                                lastPercent = percent;
                            }
                            else if (!line.trim().isEmpty()) {
                                if (lineListener != null) lineListener.onLine(line);
                                if (isMessage(line)) {
                                    messages.add(line);
                                    if (messages.size() > 30) messages.removeFirst();
                                }
                            }
                        }
                    }
                    else lineBytes.write(b);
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
        if (!canceled && exitCode == 0 && progress != null) progress.onProgress(100);
        return new Result(exitCode, canceled, new ArrayList<>(messages));
    }

    private static int parsePercent(String line) {
        String s = line.trim();
        int p = s.indexOf('%');
        if (p <= 0 || p > 3) return -1;
        try {
            return Integer.parseInt(s.substring(0, p));
        }
        catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Lines worth showing to the user: errors, warnings and what they refer to. */
    private static boolean isMessage(String line) {
        String l = line.toLowerCase(Locale.ENGLISH);
        return l.startsWith("error") || l.startsWith("warning") || l.contains("wrong password")
            || l.contains("encrypted archive") || l.contains("can not open") || l.contains("cannot open")
            || l.contains("unexpected end") || l.contains("data error") || l.contains("crc failed")
            || l.contains("no space") || l.contains("errno") || l.contains("is not archive")
            || l.startsWith("sub items errors") || l.startsWith("archives with errors");
    }
}
