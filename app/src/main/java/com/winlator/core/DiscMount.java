package com.winlator.core;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;

import com.winlator.container.Container;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Puts a disc image in a container's X: drive without starting it, like the container's own file
 * manager does: the files go into drive_x, and Wine's CD drivers find the image (raw sectors,
 * audio tracks) through the registry.
 */
public final class DiscMount {
    private static final String IMAGE_KEY = "Software\\Winlator\\WFM\\CurrentCDImagePath";
    private static final String LABELS_KEY = "Software\\Wine\\Labels";

    public static final class Result {
        /** Mounted; text may hold a warning. */
        public final boolean success;
        /** Nothing but audio tracks: X: stays empty. */
        public final boolean audioOnly;
        /** Files that the image has only in part. */
        public final int incomplete;
        /** What went wrong, or null. */
        public final String text;

        private Result(boolean success, boolean audioOnly, int incomplete, String text) {
            this.success = success;
            this.audioOnly = audioOnly;
            this.incomplete = incomplete;
            this.text = text;
        }

        private static Result failure(String text) {
            return new Result(false, false, 0, text);
        }
    }

    private DiscMount() {}

    public static boolean isDiscImage(String name) {
        return Arrays.asList(WineUtils.DISC_IMAGE_EXTENSIONS).contains(FileUtils.getExtension(name).toLowerCase(java.util.Locale.ENGLISH));
    }

    /** Wine writes its registry files when it exits, over any change made meanwhile. */
    public static boolean isWineRunning() {
        for (ProcessHelper.PStat process : ProcessHelper.getChildProcesses()) {
            if (process.state != ProcessHelper.PState.ZOMBIE && (process.guestProcess || process.name.contains("box64"))) return true;
        }
        return false;
    }

    private static File getWineDir(Container container) {
        return new File(container.getRootDir(), ".wine");
    }

    /** The X: drive when a disc's files are on it, or null. */
    public static File getDrive(Container container) {
        File driveX = new File(getWineDir(container), "drive_x");
        String[] names = driveX.list((dir, name) -> !name.equals(".windows-serial") && !name.equals(".windows-label"));
        return names != null && names.length > 0 ? driveX : null;
    }

    /** DOS path of the mounted image, or null. */
    public static String getMounted(Container container) {
        File userReg = new File(getWineDir(container), "user.reg");
        if (!userReg.isFile()) return null;
        try (WineRegistryEditor registryEditor = new WineRegistryEditor(userReg)) {
            String path = registryEditor.getStringValue(IMAGE_KEY, null);
            return path != null && !path.isEmpty() ? path : null;
        }
    }

    public static boolean unmount(Container container) {
        File userReg = new File(getWineDir(container), "user.reg"), systemReg = new File(getWineDir(container), "system.reg");
        if (userReg.isFile()) {
            try (WineRegistryEditor registryEditor = new WineRegistryEditor(userReg)) {
                registryEditor.removeKey(IMAGE_KEY);
            }
        }
        if (systemReg.isFile()) {
            try (WineRegistryEditor registryEditor = new WineRegistryEditor(systemReg)) {
                registryEditor.setCreateKeyIfNotExist(false);
                registryEditor.removeValue(LABELS_KEY, "X:");
            }
        }
        File driveX = new File(getWineDir(container), "drive_x");
        return !driveX.isDirectory() || FileUtils.clear(driveX);
    }

    /** The drive is left as it was when the image can't be read; a stopped or failed copy leaves it empty. */
    public static Result mount(Context context, Container container, File image, SevenZip.Task task, SevenZip.ProgressListener listener) {
        File wineDir = getWineDir(container), userReg = new File(wineDir, "user.reg"), systemReg = new File(wineDir, "system.reg");
        if (!userReg.isFile() || !systemReg.isFile()) return Result.failure("The container has no Windows files yet, start it once first");

        // the drive is emptied first
        if (image.getPath().startsWith(new File(wineDir, "drive_x").getPath() + "/")) return Result.failure("The image is on the X: drive itself, copy it to another folder first");

        WineShortcuts.ensureDrive(context, container, image);
        String dosPath = WineUtils.unixToDOSPath(image.getAbsolutePath(), container);
        if (dosPath == null || !dosPath.contains(":")) return Result.failure("No drive of the container has this folder");

        boolean changed = false;
        try (DiscImageReader reader = new DiscImageReader(image)) {
            boolean udf = reader.hasPlainUdf();
            boolean audioOnly = !reader.hasData() && !FileUtils.getExtension(image.getName()).equalsIgnoreCase("iso");
            if (!audioOnly && !udf && !reader.hasFileSystem()) return Result.failure("No file system found in this image");

            List<DiscImageReader.Item> items = reader.hasData() && reader.hasFileSystem() ? reader.list() : new ArrayList<>();
            String label = reader.hasData() ? reader.getLabel() : "";

            changed = true;
            if (!unmount(container)) return Result.failure("Can't empty the X: drive");
            File driveX = new File(wineDir, "drive_x");
            if (!driveX.isDirectory() && !driveX.mkdirs()) return Result.failure("Can't create the X: drive");
            FileUtils.chmod(driveX, 0771);

            int incomplete = 0;
            if (reader.hasData()) {
                if (driveX.getUsableSpace() < reader.getDataFile().length()) return Result.failure("No space left");
                if (udf) {
                    SevenZip.Result result = SevenZip.extractUdf(context, reader.getDataFile(), driveX, task, listener);
                    if (result.canceled) return abort(container, null);
                    if (!result.isSuccess() && !result.hasWarningsOnly()) {
                        if (!reader.hasFileSystem()) return abort(container, result.getErrorText());
                        FileUtils.clear(driveX);
                        udf = false;
                    }
                }
                if (!udf) {
                    incomplete = reader.extract(items, driveX, (percent) -> {
                        if (listener != null) listener.onProgress(percent);
                        return task == null || !task.isCanceled();
                    }, DiscMount::setHidden);
                    if (incomplete < 0) return abort(container, null);
                }
            }

            if (!label.isEmpty()) {
                try (WineRegistryEditor registryEditor = new WineRegistryEditor(systemReg)) {
                    registryEditor.setStringValue(LABELS_KEY, "X:", label);
                }
            }
            try (WineRegistryEditor registryEditor = new WineRegistryEditor(userReg)) {
                registryEditor.setStringValue(IMAGE_KEY, null, dosPath);
            }
            return new Result(true, !reader.hasData(), incomplete, null);
        }
        catch (IOException | RuntimeException e) {
            String text = e.getMessage() != null ? e.getMessage() : e.toString();
            return changed ? abort(container, text) : Result.failure(text);
        }
    }

    private static Result abort(Container container, String text) {
        unmount(container);
        return Result.failure(text);
    }

    /** Where Wine keeps the DOS attributes; some games look for a hidden file to find their disc. */
    private static void setHidden(File file) {
        try {
            Os.setxattr(file.getPath(), "user.DOSATTRIB", "0x2".getBytes(StandardCharsets.US_ASCII), 0);
        }
        catch (ErrnoException e) {}
    }
}
