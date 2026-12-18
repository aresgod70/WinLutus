package com.winlator.xenvironment;

import android.content.Context;

import androidx.appcompat.app.AppCompatActivity;

import com.winlator.MainActivity;
import com.winlator.R;
import com.winlator.SettingsFragment;
import com.winlator.container.Container;
import com.winlator.container.ContainerManager;
import com.winlator.core.AppUtils;
import com.winlator.core.DownloadProgressDialog;
import com.winlator.core.FileUtils;
import com.winlator.core.PreloaderDialog;
import com.winlator.core.TarCompressorUtils;
import com.winlator.core.WineInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public abstract class RootFSInstaller {
    public static final byte LATEST_VERSION = 30; // TODO increment it on rootfs update
    public static final byte UPDATE_WINEPREFIX_VERSION = 21; // set it if main wine version change
    public static final String FILENAME = "rootfs.tzst";
    /* The built-in Wine (/opt/x86_64-wine) comes apart from the rootfs (tools/pack_wine.py makes
     * wine.tzst), so a new Wine is installed without reinstalling the rootfs. */
    public static final byte WINE_VERSION = 17; // TODO increment it on wine.tzst update
    public static final String WINE_FILENAME = "wine.tzst";
    /* The built-in Arm64EC Wine (/opt/arm64ec-wine) has the layout of a Wine package (.wcp):
     * profile.json and prefixPack.tzst at the top. */
    public static final byte ARM64EC_WINE_VERSION = 8; // TODO increment it on wine-arm64ec.tzst update
    public static final String ARM64EC_WINE_FILENAME = "wine-arm64ec.tzst";
    private static final byte ARM64EC_WINE_OWN_DIR_VERSION = 5; // older ones were installed as a Wine package

    private static void resetContainerRFSVersions(Context context) {
        ContainerManager manager = new ContainerManager(context);
        for (Container container : manager.getContainers()) {
            String rfsVersion = container.getExtra("rfsVersion");
            String wineVersion = container.getWineVersion();
            if (!rfsVersion.isEmpty() && WineInfo.isMainWineVersion(wineVersion) && Short.parseShort(rfsVersion) <= UPDATE_WINEPREFIX_VERSION) {
                container.putExtra("wineprefixNeedsUpdate", "t");
            }

            container.putExtra("rfsVersion", null);
            container.saveData();
        }
    }

    public static void install(final MainActivity activity) {
        AppUtils.keepScreenOn(activity);
        RootFS rootFS = RootFS.find(activity);
        final File rootDir = rootFS.getRootDir();

        SettingsFragment.resetBox64Version(activity);

        final DownloadProgressDialog dialog = new DownloadProgressDialog(activity);
        dialog.show(R.string.installing_system_files);
        Executors.newSingleThreadExecutor().execute(() -> {
            removeOldArm64ECWine(activity, rootFS);
            clearRootDir(rootDir);
            final long contentLength = TarCompressorUtils.getContentLength(TarCompressorUtils.Type.ZSTD, activity, FILENAME, rootDir) +
                                       TarCompressorUtils.getContentLength(TarCompressorUtils.Type.ZSTD, activity, WINE_FILENAME, rootDir) +
                                       TarCompressorUtils.getContentLength(TarCompressorUtils.Type.ZSTD, activity, ARM64EC_WINE_FILENAME, rootDir);
            TarCompressorUtils.OnExtractFileListener listener = progressListener(activity, dialog, contentLength);

            boolean success = TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, activity, FILENAME, rootDir, listener) &&
                              extractWine(activity, rootFS, listener);
            // nothing else needs the Arm64EC Wine, so the installation is good without it
            if (success && !extractArm64ECWine(activity, rootFS, listener))
                AppUtils.showToast(activity, R.string.unable_to_install_system_files);

            if (success) {
                rootFS.createRFSVersionFile(LATEST_VERSION);
                resetContainerRFSVersions(activity);
            }
            else AppUtils.showToast(activity, R.string.unable_to_install_system_files);

            dialog.closeOnUiThread();
        });
    }

    public static void installIfNeeded(final MainActivity activity) {
        RootFS rootFS = RootFS.find(activity);
        if (!rootFS.isValid() || rootFS.getVersion() < LATEST_VERSION) install(activity);
        else {
            boolean updateWine = rootFS.getWineVersion() < WINE_VERSION;
            boolean updateArm64ECWine = rootFS.getArm64ECWineVersion() < ARM64EC_WINE_VERSION;
            if (updateWine || updateArm64ECWine) installWine(activity, updateWine, updateArm64ECWine);
        }
    }

    private static TarCompressorUtils.OnExtractFileListener progressListener(MainActivity activity, DownloadProgressDialog dialog, long contentLength) {
        AtomicLong totalSizeRef = new AtomicLong();
        return (file, size) -> {
            if (size > 0 && contentLength > 0) {
                long totalSize = totalSizeRef.addAndGet(size);
                final int progress = (int)(((float)totalSize / contentLength) * 100);
                activity.runOnUiThread(() -> dialog.setProgress(progress));
            }
            return file;
        };
    }

    /* replaces the built-in Wine with the one in the app */
    private static boolean extractWine(Context context, RootFS rootFS, TarCompressorUtils.OnExtractFileListener listener) {
        File rootDir = rootFS.getRootDir();
        File versionFile = rootFS.getWineVersionFile();
        FileUtils.delete(versionFile);
        FileUtils.delete(new File(rootDir, WineInfo.MAIN_WINE_VERSION.path));
        if (!TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, context, WINE_FILENAME, rootDir, listener)) return false;
        versionFile.getParentFile().mkdirs();
        return FileUtils.writeString(versionFile, String.valueOf(WINE_VERSION));
    }

    /* Removes the built-in Arm64EC Wine of older versions from the folder of the Wine packages. The
     * installed version tells it apart from a .wcp installed by the user, so this must be done while
     * the version file is still there. */
    private static void removeOldArm64ECWine(Context context, RootFS rootFS) {
        int version = rootFS.getArm64ECWineVersion();
        if (version == 0 || version >= ARM64EC_WINE_OWN_DIR_VERSION) return;
        FileUtils.delete(new File(rootFS.getRootDir(), WineInfo.OLD_ARM64EC_PATH));
        new ContainerManager(context); // gives its containers the new name
    }

    private static boolean extractArm64ECWine(Context context, RootFS rootFS, TarCompressorUtils.OnExtractFileListener listener) {
        File wineDir = new File(rootFS.getRootDir(), WineInfo.WINE_ARM64EC.path);
        File versionFile = rootFS.getArm64ECWineVersionFile();
        removeOldArm64ECWine(context, rootFS);
        FileUtils.delete(versionFile);
        FileUtils.delete(wineDir);
        wineDir.mkdirs();
        if (!TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, context, ARM64EC_WINE_FILENAME, wineDir, listener)) {
            FileUtils.delete(wineDir);
            return false;
        }
        versionFile.getParentFile().mkdirs();
        return FileUtils.writeString(versionFile, String.valueOf(ARM64EC_WINE_VERSION));
    }

    private static void installWine(final MainActivity activity, boolean updateWine, boolean updateArm64ECWine) {
        AppUtils.keepScreenOn(activity);
        RootFS rootFS = RootFS.find(activity);

        final DownloadProgressDialog dialog = new DownloadProgressDialog(activity);
        dialog.show(R.string.installing_system_files);
        Executors.newSingleThreadExecutor().execute(() -> {
            File rootDir = rootFS.getRootDir();
            long contentLength = 0;
            if (updateWine) contentLength += TarCompressorUtils.getContentLength(TarCompressorUtils.Type.ZSTD, activity, WINE_FILENAME, rootDir);
            if (updateArm64ECWine) contentLength += TarCompressorUtils.getContentLength(TarCompressorUtils.Type.ZSTD, activity, ARM64EC_WINE_FILENAME, rootDir);
            TarCompressorUtils.OnExtractFileListener listener = progressListener(activity, dialog, contentLength);

            boolean success = !updateWine || extractWine(activity, rootFS, listener);
            if (updateArm64ECWine && !extractArm64ECWine(activity, rootFS, listener)) success = false;
            if (!success)
                AppUtils.showToast(activity, R.string.unable_to_install_system_files);
            dialog.closeOnUiThread();
        });
    }

    private static void clearOptDir(File optDir) {
        File[] files = optDir.listFiles();
        if (files != null) {
            for (File file : files) {
                // keep installed Wines, user contents (.wcp), and downloaded Wine addons (Gecko/Mono)
                String name = file.getName();
                if (name.equals("installed-wine") || name.equals("contents") || name.equals("wine-addons")) continue;
                FileUtils.delete(file);
            }
        }
    }

    private static void clearRootDir(File rootDir) {
        if (rootDir.isDirectory()) {
            File[] files = rootDir.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (file.isDirectory()) {
                        String name = file.getName();
                        if (name.equals("home") || name.equals("opt")) {
                            if (name.equals("opt")) clearOptDir(file);
                            continue;
                        }
                    }
                    FileUtils.delete(file);
                }
            }
        }
        else rootDir.mkdirs();
    }

    public static void generateCompactContainerPattern(final AppCompatActivity activity) {
        AppUtils.keepScreenOn(activity);
        PreloaderDialog preloaderDialog = new PreloaderDialog(activity);
        preloaderDialog.show(R.string.loading);
        Executors.newSingleThreadExecutor().execute(() -> {
            File[] srcFiles, dstFiles;
            File rootDir = RootFS.find(activity).getRootDir();
            File wineSystem32Dir = new File(rootDir, "/opt/wine/lib/wine/x86_64-windows");
            File wineSysWoW64Dir = new File(rootDir, "/opt/wine/lib/wine/i386-windows");

            File containerPatternDir = new File(activity.getCacheDir(), "container_pattern");
            FileUtils.delete(containerPatternDir);
            TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, activity, "container_pattern.tzst", containerPatternDir);

            File containerSystem32Dir = new File(containerPatternDir, ".wine/drive_c/windows/system32");
            File containerSysWoW64Dir = new File(containerPatternDir, ".wine/drive_c/windows/syswow64");

            dstFiles = containerSystem32Dir.listFiles();
            srcFiles = wineSystem32Dir.listFiles();

            ArrayList<String> system32Files = new ArrayList<>();
            ArrayList<String> syswow64Files = new ArrayList<>();

            for (File dstFile : dstFiles) {
                for (File srcFile : srcFiles) {
                    if (dstFile.getName().equals(srcFile.getName())) {
                        if (FileUtils.contentEquals(srcFile, dstFile)) system32Files.add(srcFile.getName());
                        break;
                    }
                }
            }

            dstFiles = containerSysWoW64Dir.listFiles();
            srcFiles = wineSysWoW64Dir.listFiles();

            for (File dstFile : dstFiles) {
                for (File srcFile : srcFiles) {
                    if (dstFile.getName().equals(srcFile.getName())) {
                        if (FileUtils.contentEquals(srcFile, dstFile)) syswow64Files.add(srcFile.getName());
                        break;
                    }
                }
            }

            try {
                JSONObject data = new JSONObject();

                JSONArray system32JSONArray = new JSONArray();
                for (String name : system32Files) {
                    FileUtils.delete(new File(containerSystem32Dir, name));
                    system32JSONArray.put(name);
                }
                data.put("system32", system32JSONArray);

                JSONArray syswow64JSONArray = new JSONArray();
                for (String name : syswow64Files) {
                    FileUtils.delete(new File(containerSysWoW64Dir, name));
                    syswow64JSONArray.put(name);
                }
                data.put("syswow64", syswow64JSONArray);

                FileUtils.writeString(new File(activity.getCacheDir(), "common_dlls.json"), data.toString());

                File outputFile = new File(activity.getCacheDir(), "container_pattern.tzst");
                FileUtils.delete(outputFile);
                TarCompressorUtils.compress(TarCompressorUtils.Type.ZSTD, new File(containerPatternDir, ".wine"), outputFile, 22);

                FileUtils.delete(containerPatternDir);
                preloaderDialog.closeOnUiThread();
            }
            catch (JSONException e) {}
        });
    }
}
