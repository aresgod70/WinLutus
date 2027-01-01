package com.winlator.core;

import android.content.Context;
import android.graphics.Bitmap;

import com.winlator.container.Container;
import com.winlator.container.ContainerManager;
import com.winlator.container.Drive;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Locale;

/** Wine shortcuts (.desktop files) for an .exe on the device, shared by the Games and Files tabs. */
public final class WineShortcuts {
    private WineShortcuts() {}

    public static boolean isStorageRoot(Context context, String path) {
        if (path.equals(AppUtils.INTERNAL_STORAGE)) return true;
        for (String externalPath : FileUtils.getExternalStoragePaths(context)) {
            if (path.equals(externalPath)) return true;
        }
        return false;
    }

    private static String normalizePath(String path) {
        if (path == null) return "";
        String cleaned = StringUtils.removeEndSlash(path.trim());
        return cleaned.isEmpty() && path.startsWith("/") ? "/" : cleaned;
    }

    private static String canonicalizePath(String path) {
        try {
            return normalizePath(new File(path).getCanonicalPath());
        }
        catch (IOException e) {
            return normalizePath(path);
        }
    }

    private static boolean pathContains(String parent, String child) {
        if (parent.isEmpty() || child.isEmpty()) return false;
        if (parent.equals("/")) return child.startsWith("/");
        return child.equals(parent) || child.startsWith(parent + "/");
    }

    /** Returns true if any drive already configured in the container (or drive_c) contains targetPath. */
    public static boolean hasDriveForPath(Container container, String targetPath) {
        if (container == null || targetPath == null || targetPath.isEmpty()) return false;
        String normTarget = normalizePath(targetPath);
        String canonTarget = canonicalizePath(targetPath);
        if (normTarget.contains("/.wine/drive_c") || canonTarget.contains("/.wine/drive_c")) return true;
        if (normTarget.contains("/.wine/drive_x/") || canonTarget.contains("/.wine/drive_x/")) return true;
        for (Drive drive : container.drivesIterator()) {
            String normDrive = normalizePath(drive.path);
            if (pathContains(normDrive, normTarget)) return true;
            String canonDrive = canonicalizePath(drive.path);
            if (pathContains(canonDrive, canonTarget)) return true;
        }
        return false;
    }

    /**
     * Adds the game's folder as a drive when no drive covers the exe yet: the folder above the
     * game folder (a game library), unless that is a storage root.
     */
    public static void ensureDrive(Context context, Container container, File exe) {
        File gameFolder = exe.getParentFile();
        if (gameFolder == null) return;
        if (hasDriveForPath(container, exe.getAbsolutePath())) return;
        File libraryFolder = gameFolder.getParentFile();
        File driveFolder = libraryFolder != null && !isStorageRoot(context, libraryFolder.getAbsolutePath()) ? libraryFolder : gameFolder;
        container.addDrive(StringUtils.removeEndSlash(driveFolder.getAbsolutePath()));
        container.saveData();
    }

    /** Saves the exe's icon (or an .ico next to it) for the shortcut; returns the icon name or "". */
    public static String saveIcon(Container container, File exe, String shortcutName) {
        File gameFolder = exe.getParentFile();
        if (gameFolder == null) return "";

        Bitmap icon = NativeCoverArt.extractExeIconFromFolder(gameFolder, exe);
        if (icon == null) {
            File[] icoFiles = gameFolder.listFiles((dir, fileName) -> fileName.toLowerCase(Locale.ENGLISH).endsWith(".ico"));
            if (icoFiles != null) {
                for (File item : icoFiles) {
                    icon = com.winlator.win32.MSIcon.decodeFile(item);
                    if (icon != null) break;
                }
            }
        }
        if (icon == null) return "";

        String iconName = StringUtils.clearReservedChars(shortcutName).toLowerCase(Locale.ENGLISH);
        File iconDir = container.getIconsDir(48);
        if (!iconDir.exists()) iconDir.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(iconDir, iconName + ".png"))) {
            icon.compress(Bitmap.CompressFormat.PNG, 100, out);
            return iconName;
        }
        catch (IOException e) {
            return "";
        }
    }

    /**
     * Creates a shortcut that runs exe with the container's own settings. destinationDir null = the
     * container's Desktop. Returns the .desktop file, or null if the exe has no DOS path.
     */
    public static File create(Context context, ContainerManager manager, Container container, File exe, String name,
                              JSONObject extraData, File destinationDir) {
        ensureDrive(context, container, exe);
        String dosPath = WineUtils.unixToDOSPath(exe.getAbsolutePath(), container);
        if (dosPath == null || !dosPath.contains(":")) return null;

        String iconName = saveIcon(container, exe, name);
        if (destinationDir == null) destinationDir = new File(container.getUserDir(), "Desktop");
        try {
            JSONObject data = new JSONObject();
            data.put("name", name);
            data.put("path", dosPath);
            if (!iconName.isEmpty()) data.put("icon", iconName);
            if (extraData != null) data.put("extraData", extraData);
            manager.createShortcut(container, data, destinationDir);
        }
        catch (JSONException e) {
            return null;
        }
        File file = new File(destinationDir, name + ".desktop");
        return file.isFile() ? file : null;
    }
}
