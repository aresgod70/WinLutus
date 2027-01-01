package com.winlator.core;

import android.content.Context;

import com.winlator.container.Container;
import com.winlator.container.Drive;
import com.winlator.win32.MSLogFont;
import com.winlator.win32.WinVersions;
import com.winlator.xenvironment.RootFS;
import com.winlator.xenvironment.XEnvironment;
import com.winlator.xenvironment.components.GuestProgramLauncherComponent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Locale;

public abstract class WineUtils {
    public static void createDosdevicesSymlinks(Container container, boolean addDriveCDRom) {
        File rootDir = container.getRootDir();
        String dosdevicesPath = (new File(rootDir, ".wine/dosdevices")).getPath();
        File[] files = (new File(dosdevicesPath)).listFiles();
        if (files != null) for (File file : files) if (file.getName().matches("[a-z]:")) file.delete();

        FileUtils.symlink("../drive_c", dosdevicesPath+"/c:");
        FileUtils.symlink("../../../../", dosdevicesPath+"/z:");

        if (addDriveCDRom) {
            File driveX = new File(rootDir, ".wine/drive_x");
            if (!driveX.isDirectory()) {
                driveX.mkdir();
                FileUtils.chmod(driveX, 0771);
            }

            String serial = String.format(Locale.ENGLISH, "%-8x", (int)'X').replace(' ', '0');
            FileUtils.writeString(new File(driveX, ".windows-serial"), serial+"\n");
            FileUtils.symlink("../drive_x", dosdevicesPath+"/x:");
        }

        for (Drive drive : container.drivesIterator()) {
            File linkTarget = new File(drive.path);
            String path = linkTarget.getAbsolutePath();
            if (!linkTarget.isDirectory() && path.startsWith(AppUtils.INTERNAL_STORAGE)) {
                linkTarget.mkdirs();
                FileUtils.chmod(linkTarget, 0771);
            }
            FileUtils.symlink(path, dosdevicesPath+"/"+drive.letter.toLowerCase(Locale.ENGLISH)+":");
        }

        setRemovableDriveTypes(container);
    }

    /* SD cards and USB storage are mounted at /storage/XXXX-XXXX, beside the internal
     * /storage/emulated; apps often can't write to them directly. */
    private static boolean isRemovableStorage(String path) {
        if (!path.startsWith("/storage/") && !path.startsWith("/mnt/media_rw/")) return false;
        return !path.startsWith(AppUtils.INTERNAL_STORAGE) && !path.startsWith("/storage/emulated") &&
               !path.startsWith("/storage/self");
    }

    /* Drives on removable storage are DRIVE_REMOVABLE for Windows programs, like USB sticks on
     * Windows; as fixed disks, installers that unpack to the fixed drive with the most free space
     * chose them and then couldn't write there. */
    private static void setRemovableDriveTypes(Container container) {
        File systemRegFile = new File(container.getRootDir(), ".wine/system.reg");
        if (!systemRegFile.isFile()) return;

        try (WineRegistryEditor registryEditor = new WineRegistryEditor(systemRegFile)) {
            for (Drive drive : container.drivesIterator()) {
                String letter = drive.letter.toLowerCase(Locale.ENGLISH)+":";
                if (letter.equals("c:") || letter.equals("x:") || letter.equals("z:")) continue;

                String path = new File(drive.path).getAbsolutePath();
                if (isRemovableStorage(path))
                    registryEditor.setStringValue("Software\\Wine\\Drives", letter, "floppy");
                else if ("floppy".equals(registryEditor.getStringValue("Software\\Wine\\Drives", letter)))
                    registryEditor.removeValue("Software\\Wine\\Drives", letter);
            }
        }
    }

    public static void setSystemFont(WineRegistryEditor userRegistry, String faceName) {
        userRegistry.removeValue("Control Panel\\Desktop\\WindowMetrics", "CaptionFont");
        userRegistry.removeValue("Control Panel\\Desktop\\WindowMetrics", "IconFont");
        userRegistry.removeValue("Control Panel\\Desktop\\WindowMetrics", "MenuFont");
        userRegistry.removeValue("Control Panel\\Desktop\\WindowMetrics", "MessageFont");
        userRegistry.removeValue("Control Panel\\Desktop\\WindowMetrics", "SmCaptionFont");
        userRegistry.removeValue("Control Panel\\Desktop\\WindowMetrics", "StatusFont");
    }

    /* disc image files the virtual CD/DVD drive can mount (dlls/mcicda/parser.c in Wine);
     * .bin and .img are only the data of a .cue or .ccd */
    public static final String[] DISC_IMAGE_EXTENSIONS = {"iso", "cue", "ccd", "mds", "mdf", "cdi"};

    public static void registerDiscImageTypes(WineRegistryEditor registryEditor) {
        for (String extension : DISC_IMAGE_EXTENSIONS)
            registryEditor.setStringValue("Software\\Classes\\."+extension, null, "WineDiscImage");
        registryEditor.setStringValue("Software\\Classes\\WineDiscImage", null, "Disc Image");
        registryEditor.setStringValue("Software\\Classes\\WineDiscImage\\DefaultIcon", null, "C:\\windows\\system32\\winecdrom.ico");
    }

    /* archives get the compressed folder icon (compressed.ico comes with rootfs_patches.tzst) */
    public static final String[] ARCHIVE_EXTENSIONS = {"zip", "rar", "7z"};

    public static void registerArchiveTypes(WineRegistryEditor registryEditor) {
        for (String extension : ARCHIVE_EXTENSIONS)
            registryEditor.setStringValue("Software\\Classes\\."+extension, null, "WineArchive");
        registryEditor.setStringValue("Software\\Classes\\WineArchive", null, "Compressed Archive");
        registryEditor.setStringValue("Software\\Classes\\WineArchive\\DefaultIcon", null, "C:\\windows\\system32\\compressed.ico");
    }

    /* mpv is a component package (.wcp) now, which brings its own file types. Containers of older
     * versions still open videos in the one that came with the app: forget that one. */
    private static final String[] VIDEO_EXTENSIONS = {"mp4", "m4v", "mkv", "webm", "avi", "wmv", "asf", "mpg", "mpeg", "mov", "flv", "3gp", "ogv", "ts", "m2ts", "vob"};

    private static void unregisterOldVideoTypes(WineRegistryEditor registryEditor) {
        String command = registryEditor.getStringValue("Software\\Classes\\WineVideo\\shell\\open\\command", null, "");
        if (!command.contains("opt\\apps\\mpv") && !command.contains("opt\\\\apps\\\\mpv")) return;
        for (String extension : VIDEO_EXTENSIONS) {
            String key = "Software\\Classes\\."+extension;
            if (registryEditor.getStringValue(key, null, "").equals("WineVideo")) registryEditor.removeValue(key, null);
        }
        registryEditor.removeKey("Software\\Classes\\WineVideo", true);
    }

    /* images open in Minimal Image Viewer (Z:\opt\apps\MinimalImageViewer, from imageviewer.tzst)
     * instead of Internet Explorer */
    public static final String[] IMAGE_EXTENSIONS = {"jpg", "jpeg", "jpe", "jfif", "png", "gif", "bmp", "dib", "tif", "tiff", "webp",
                                                     "tga", "psd", "qoi", "hdr", "svg", "ppm", "pgm", "pbm", "pnm"};

    public static void registerImageTypes(WineRegistryEditor registryEditor) {
        for (String extension : IMAGE_EXTENSIONS)
            registryEditor.setStringValue("Software\\Classes\\."+extension, null, "WineImage");
        registryEditor.setStringValue("Software\\Classes\\WineImage", null, "Image");
        registryEditor.setStringValue("Software\\Classes\\WineImage\\DefaultIcon", null, "Z:\\opt\\apps\\MinimalImageViewer\\MinimalImageViewer.exe,0");
        registryEditor.setStringValue("Software\\Classes\\WineImage\\shell\\open\\command", null, "\"Z:\\opt\\apps\\MinimalImageViewer\\MinimalImageViewer.exe\" \"%1\"");

        /* icons show themselves (DefaultIcon %1, like Windows' icofile) and open in the viewer too */
        registryEditor.setStringValue("Software\\Classes\\.ico", null, "icofile");
        registryEditor.setStringValue("Software\\Classes\\icofile", null, "Icon");
        registryEditor.setStringValue("Software\\Classes\\icofile\\DefaultIcon", null, "%1");
        registryEditor.setStringValue("Software\\Classes\\icofile\\shell\\open\\command", null, "\"Z:\\opt\\apps\\MinimalImageViewer\\MinimalImageViewer.exe\" \"%1\"");
    }

    /* Shared directory across all containers (Z:\opt\wine-addons) where Wine caches downloaded
     * Gecko and Mono MSI installers the first time and reuses them for every other container */
    public static final String WINE_ADDONS_PATH = "/opt/wine-addons";

    public static void setupWineAddons(Context context, WineRegistryEditor userRegistryEditor) {
        File addonsDir = new File(RootFS.find(context).getRootDir(), WINE_ADDONS_PATH);
        if (!addonsDir.isDirectory()) addonsDir.mkdirs();
        userRegistryEditor.setStringValue("Software\\Wine\\MSHTML", "GeckoCabDir", addonsDir.getPath());
        userRegistryEditor.setStringValue("Software\\Wine\\Dotnet", "MonoCabDir", addonsDir.getPath());
    }

    public static void applySystemTweaks(Context context, WineInfo wineInfo) {
        File rootDir = RootFS.find(context).getRootDir();

        File userCacheDir = new File(rootDir, RootFS.USER_CACHE_PATH);
        if (!userCacheDir.isDirectory()) userCacheDir.mkdirs();
        File userConfigDir = new File(rootDir, RootFS.USER_CONFIG_PATH);
        if (!userConfigDir.isDirectory()) userConfigDir.mkdirs();

        File systemRegFile = new File(rootDir, RootFS.WINEPREFIX+"/system.reg");
        File userRegFile = new File(rootDir, RootFS.WINEPREFIX+"/user.reg");

        try (WineRegistryEditor registryEditor = new WineRegistryEditor(systemRegFile)) {
            registryEditor.setStringValue("Software\\Wine\\Drives", "x:", "cdrom");
            registryEditor.setStringValue("Software\\Classes\\.reg", null, "REGfile");
            registryEditor.setStringValue("Software\\Classes\\.reg", "Content Type", "application/reg");
            registryEditor.setStringValue("Software\\Classes\\REGfile\\Shell\\Open\\command", null, "C:\\windows\\regedit.exe /C \"%1\"");
            registryEditor.setStringValue("Software\\Classes\\txtfile\\shell\\open\\command", (String) null, "\"Z:\\opt\\apps\\AkelPad.exe\" \"%1\"");

            registryEditor.setStringValue("Software\\Classes\\dllfile\\DefaultIcon", null, "shell32.dll,-154");
            registryEditor.setStringValue("Software\\Classes\\lnkfile\\DefaultIcon", null, "shell32.dll,-30");
            registryEditor.setStringValue("Software\\Classes\\inifile\\DefaultIcon", null, "shell32.dll,-151");

            registerDiscImageTypes(registryEditor);
            registerArchiveTypes(registryEditor);
            unregisterOldVideoTypes(registryEditor);
            registerImageTypes(registryEditor);

            // SDL can't reach Android input devices; gamepads go through winhandler instead
            String controlSetPath = registryEditor.getSymlinkValue("System\\CurrentControlSet", "SymbolicLinkValue");
            if (controlSetPath == null) controlSetPath = "System\\CurrentControlSet";
            registryEditor.setDwordValue(controlSetPath+"\\Services\\winebus", "Enable SDL", 0);

            File corefontsAddedFile = new File(userConfigDir, "corefonts.added");
            if (!corefontsAddedFile.isFile()) {
                setupSystemFonts(registryEditor, wineInfo.path);
                FileUtils.writeString(corefontsAddedFile, String.valueOf(System.currentTimeMillis()));
            }
        }

        final String[] direct3dLibs = {"d3d8", "d3d9", "d3d10", "d3d10_1", "d3d10core", "d3d11", "d3d12", "d3d12core", "ddraw", "dxgi", "wined3d", "d2d1", "winhttp", "version"};
        final String[] inputLibs = {"dinput", "dinput8", "xinput1_1", "xinput1_2", "xinput1_3", "xinput1_4", "xinput9_1_0", "xinputuap"};
        final String dllOverridesKey = "Software\\Wine\\DllOverrides";

        boolean isMainWineVersion = WineInfo.isMainWineVersion(wineInfo.identifier());

        File wineDir = new File(wineInfo.path);
        if (!wineDir.exists()) {
            if (wineInfo.path.startsWith("/")) {
                wineDir = new File(rootDir, wineInfo.path.substring(1));
            } else {
                wineDir = new File(rootDir, wineInfo.path);
            }
        }

        File wineSystem32Dir = new File(wineDir, "lib/wine/x86_64-windows");
        File wineSysWoW64Dir = new File(wineDir, "lib/wine/i386-windows");

        // Fallback for older wine versions
        if (!wineSystem32Dir.exists()) wineSystem32Dir = new File(wineDir, "lib/wine");
        if (!wineSysWoW64Dir.exists()) wineSysWoW64Dir = new File(wineDir, "lib/wine");

        File containerSystem32Dir = new File(rootDir, RootFS.WINEPREFIX+"/drive_c/windows/system32");
        File containerSysWoW64Dir = new File(rootDir, RootFS.WINEPREFIX+"/drive_c/windows/syswow64");

        try (WineRegistryEditor registryEditor = new WineRegistryEditor(userRegFile)) {
            setupWineAddons(context, registryEditor);
            for (String name : direct3dLibs) registryEditor.setStringValue(dllOverridesKey, name, "native,builtin");
            for (String name : inputLibs) {
                if (!isMainWineVersion) {
                    registryEditor.setStringValue(dllOverridesKey, name, "native,builtin");

                    FileUtils.copy(new File(wineSysWoW64Dir, name+".dll"), new File(containerSysWoW64Dir, name+".dll"));
                    FileUtils.copy(new File(wineSystem32Dir, name+".dll"), new File(containerSystem32Dir, name+".dll"));
                }
                else registryEditor.setStringValue(dllOverridesKey, name, "builtin,native");
            }

            String Colors = "feff010000000000ffffff0030303000ffffff000288d10000000000d0d6da000288d10075757500212121000288d1000288d100c7d3d900ffffff0061616100a3a3a300";

            registryEditor.removeKey("Software\\Winlator\\WFM\\ContextMenu\\7-Zip");
            registryEditor.setStringValue("Software\\Winlator\\WFM\\ContextMenu\\7-Zip", "Open Archive", "Z:\\opt\\apps\\7-Zip\\7zFM.exe \"%FILE%\"");
            registryEditor.setStringValue("Software\\Winlator\\WFM\\ContextMenu\\7-Zip", "Extract Here", "Z:\\opt\\apps\\7-Zip\\7zG.exe x \"%FILE%\" -r -o\"%DIR%\" -y");
            registryEditor.setStringValue("Software\\Winlator\\WFM\\ContextMenu\\7-Zip", "Extract to Folder", "Z:\\opt\\apps\\7-Zip\\7zG.exe x \"%FILE%\" -r -o\"%DIR%\\%BASENAME%\" -y");
            registryEditor.setStringValue("Software\\Winlator\\WFM\\ContextMenu\\7-Zip", "Compress to 7z", "Z:\\opt\\apps\\7-Zip\\7z.exe a \"%DIR%\\%BASENAME%.7z\" \"%FILE%\"");
            registryEditor.setStringValue("Software\\Wine\\Drivers", "Graphics", "x11");
            registryEditor.setStringValue("Software\\Wine\\X11 Driver", "UseEGL", "y");
            registryEditor.setStringValue("Software\\Akelsoft\\AkelPad\\Options", "LanguageModule", "English.dll");
            registryEditor.setHexValue("Software\\Akelsoft\\AkelPad\\Options", "Colors", Colors);
            registryEditor.setStringValue("Software\\7-Zip", "Lang", "-");
        }
    }

    public static void changeBrowsersRegistryKey(Container container, boolean useAndroidBrowser) {
        File userRegFile = new File(container.getRootDir(), ".wine/user.reg");

        try (WineRegistryEditor registryEditor = new WineRegistryEditor(userRegFile)) {
            if (useAndroidBrowser) {
                registryEditor.setStringValue("Software\\Wine\\WineBrowser", "Browsers", "C:\\windows\\winhandler.exe /url");
            }
            else registryEditor.setStringValue("Software\\Wine\\WineBrowser", "Browsers", "C:\\windows\\system32\\iexplore.exe");
        }
    }

    public static void overrideWinComponentDlls(Context context, Container container, String wincomponents) {
        final String dllOverridesKey = "Software\\Wine\\DllOverrides";
        File userRegFile = new File(container.getRootDir(), ".wine/user.reg");
        Iterator<String[]> oldWinComponentsIter = new KeyValueSet(container.getExtra("wincomponents", Container.FALLBACK_WINCOMPONENTS)).iterator();

        try (WineRegistryEditor registryEditor = new WineRegistryEditor(userRegFile)) {
            JSONObject wincomponentsJSONObject = new JSONObject(FileUtils.readString(context, "wincomponents/wincomponents.json"));

            for (String[] wincomponent : new KeyValueSet(wincomponents)) {
                if (wincomponent[1].equals(oldWinComponentsIter.next()[1])) continue;
                String identifier = wincomponent[0];
                boolean useNative = wincomponent[1].equals("1");

                JSONObject wincomponentJSONObject = wincomponentsJSONObject.getJSONObject(identifier);
                JSONArray dlnames = wincomponentJSONObject.getJSONArray("dlnames");
                for (int i = 0; i < dlnames.length(); i++) {
                    String dlname = dlnames.getString(i);
                    if (useNative) {
                        registryEditor.setStringValue(dllOverridesKey, dlname, "native,builtin");
                    }
                    else registryEditor.removeValue(dllOverridesKey, dlname);
                }
            }
        }
        catch (JSONException e) {}
    }

    public static void setWinComponentRegistryKeys(File systemRegFile, String identifier, boolean useNative) {
        if (identifier.equals("directsound")) {
            try (WineRegistryEditor registryEditor = new WineRegistryEditor(systemRegFile)) {
                final String key64 = "Software\\Classes\\CLSID\\{083863F1-70DE-11D0-BD40-00A0C911CE86}\\Instance\\{E30629D1-27E5-11CE-875D-00608CB78066}";
                final String key32 = "Software\\Classes\\Wow6432Node\\CLSID\\{083863F1-70DE-11D0-BD40-00A0C911CE86}\\Instance\\{E30629D1-27E5-11CE-875D-00608CB78066}";

                if (useNative) {
                    registryEditor.setStringValue(key32, "CLSID", "{E30629D1-27E5-11CE-875D-00608CB78066}");
                    registryEditor.setHexValue(key32, "FilterData", "02000000000080000100000000000000307069330200000000000000010000000000000000000000307479330000000038000000480000006175647300001000800000aa00389b710100000000001000800000aa00389b71");
                    registryEditor.setStringValue(key32, "FriendlyName", "Wave Audio Renderer");

                    registryEditor.setStringValue(key64, "CLSID", "{E30629D1-27E5-11CE-875D-00608CB78066}");
                    registryEditor.setHexValue(key64, "FilterData", "02000000000080000100000000000000307069330200000000000000010000000000000000000000307479330000000038000000480000006175647300001000800000aa00389b710100000000001000800000aa00389b71");
                    registryEditor.setStringValue(key64, "FriendlyName", "Wave Audio Renderer");
                }
                else {
                    registryEditor.removeKey(key32);
                    registryEditor.removeKey(key64);
                }
            }
        }
        else if (identifier.equals("wmdecoder")) {
            try (WineRegistryEditor registryEditor = new WineRegistryEditor(systemRegFile)) {
                if (useNative) {
                    registryEditor.setStringValue("Software\\Classes\\Wow6432Node\\CLSID\\{2EEB4ADF-4578-4D10-BCA7-BB955F56320A}\\InprocServer32", null, "C:\\windows\\syswow64\\wmadmod.dll");
                    registryEditor.setStringValue("Software\\Classes\\Wow6432Node\\CLSID\\{82D353DF-90BD-4382-8BC2-3F6192B76E34}\\InprocServer32", null, "C:\\windows\\syswow64\\wmvdecod.dll");
                }
                else {
                    registryEditor.setStringValue("Software\\Classes\\Wow6432Node\\CLSID\\{2EEB4ADF-4578-4D10-BCA7-BB955F56320A}\\InprocServer32", null, "C:\\windows\\syswow64\\winegstreamer.dll");
                    registryEditor.setStringValue("Software\\Classes\\Wow6432Node\\CLSID\\{82D353DF-90BD-4382-8BC2-3F6192B76E34}\\InprocServer32", null, "C:\\windows\\syswow64\\winegstreamer.dll");
                }
            }
        }
        else if (identifier.equals("directshow")) {
            // Native quartz.dll creates its video renderer through this class, which only
            // regsvr32 registers; Wine's builtin registration covers the other classes.
            final String key64 = "Software\\Classes\\CLSID\\{7D8AA343-6E63-4663-BE90-6B80F66540A3}";
            final String key32 = "Software\\Classes\\Wow6432Node\\CLSID\\{7D8AA343-6E63-4663-BE90-6B80F66540A3}";

            try (WineRegistryEditor registryEditor = new WineRegistryEditor(systemRegFile)) {
                if (useNative) {
                    registryEditor.setStringValue(key32+"\\InprocServer32", null, "C:\\windows\\system32\\quartz.dll");
                    registryEditor.setStringValue(key32+"\\InprocServer32", "ThreadingModel", "Both");
                    registryEditor.setStringValue(key64+"\\InprocServer32", null, "C:\\windows\\system32\\quartz.dll");
                    registryEditor.setStringValue(key64+"\\InprocServer32", "ThreadingModel", "Both");
                }
                else {
                    registryEditor.removeKey(key32, true);
                    registryEditor.removeKey(key64, true);
                }
            }
        }
    }

    public static void updateWineprefix(Context context, final Callback<Integer> terminationCallback) {
        RootFS rootFS = RootFS.find(context);
        final File rootDir = rootFS.getRootDir();
        File tmpDir = rootFS.getTmpDir();
        if (!tmpDir.isDirectory()) tmpDir.mkdir();

        FileUtils.writeString(new File(rootDir, RootFS.WINEPREFIX+"/.update-timestamp"), "0\n");

        EnvVars envVars = new EnvVars();
        envVars.put("WINEPREFIX", rootDir+RootFS.WINEPREFIX);
        envVars.put("WINEDLLOVERRIDES", "mscoree,mshtml=d");

        XEnvironment environment = new XEnvironment(context, rootFS);
        GuestProgramLauncherComponent guestProgramLauncherComponent = new GuestProgramLauncherComponent();
        guestProgramLauncherComponent.setEnvVars(envVars);
        guestProgramLauncherComponent.setGuestExecutable("wine wineboot -u");
        guestProgramLauncherComponent.setTerminationCallback((status) -> {
            FileUtils.writeString(new File(rootDir, RootFS.WINEPREFIX+"/.update-timestamp"), "disable\n");
            if (terminationCallback != null) terminationCallback.call(status);
        });
        environment.addComponent(guestProgramLauncherComponent);
        environment.startEnvironmentComponents();
    }

    public static boolean isWineprefixWasUpdated(Container container) {
        File file = new File(container.getRootDir(), "/.wine/.update-timestamp");
        String content = FileUtils.readString(file);

        if (!content.startsWith("disable")) {
            content = content.replaceAll("[\r\n]+", "");
            try {
                int updateTimestamp = Integer.parseInt(content);
                if (updateTimestamp != 0) return FileUtils.writeString(file, "disable\n");
            }
            catch (NumberFormatException e) {}
        }
        return false;
    }

    public static void changeServicesStatus(Container container, boolean onlyEssential) {
        final byte SERVICE_DISABLED = 4;
        final String[] services = {"BITS:3", "Eventlog:2", "HTTP:3", "LanmanServer:3", "NDIS:2", "PlugPlay:2", "RpcSs:3", "scardsvr:3", "Schedule:3", "Spooler:3", "StiSvc:3", "TermService:3", "winebus:3", "winehid:3", "Winmgmt:3", "wuauserv:3", "winebth:3"};
        File systemRegFile = new File(container.getRootDir(), ".wine/system.reg");

        try (WineRegistryEditor registryEditor = new WineRegistryEditor(systemRegFile)) {
            registryEditor.setCreateKeyIfNotExist(false);

            String controlSetPath = registryEditor.getSymlinkValue("System\\CurrentControlSet", "SymbolicLinkValue");
            if (controlSetPath == null) controlSetPath = "System\\CurrentControlSet";

            for (String service : services) {
                String name = service.substring(0, service.indexOf(":"));
                int value = onlyEssential ? SERVICE_DISABLED : Character.getNumericValue(service.charAt(service.length()-1));
                registryEditor.setDwordValue(controlSetPath+"\\Services\\"+name, "Start", value);
            }
        }
    }

    public static String unixToDOSPath(String unixPath, Container container) {
        String dosPath = "";
        String driveLetter = "";

        String normUnix = StringUtils.removeEndSlash(unixPath);
        String canonUnix = normUnix;
        try {
            canonUnix = StringUtils.removeEndSlash(new File(unixPath).getCanonicalPath());
        }
        catch (IOException ignored) {}

        int bestMatchLen = -1;
        for (Drive drive : container.drivesIterator()) {
            String normDrive = StringUtils.removeEndSlash(drive.path);
            if (!normDrive.isEmpty() && (normUnix.equals(normDrive) || normUnix.startsWith(normDrive + "/"))) {
                if (normDrive.length() > bestMatchLen) {
                    bestMatchLen = normDrive.length();
                    driveLetter = drive.letter + ":";
                    dosPath = normUnix.substring(normDrive.length()).replace("/", "\\");
                }
            }
            else {
                try {
                    String canonDrive = StringUtils.removeEndSlash(new File(drive.path).getCanonicalPath());
                    if (!canonDrive.isEmpty() && (canonUnix.equals(canonDrive) || canonUnix.startsWith(canonDrive + "/"))) {
                        if (canonDrive.length() > bestMatchLen) {
                            bestMatchLen = canonDrive.length();
                            driveLetter = drive.letter + ":";
                            dosPath = canonUnix.substring(canonDrive.length()).replace("/", "\\");
                        }
                    }
                }
                catch (IOException ignored) {}
            }
        }

        if (dosPath.isEmpty()) {
            int index = unixPath.indexOf("/.wine/drive_c");
            if (index != -1) {
                driveLetter = "C:";
                dosPath = unixPath.substring(index + 14).replace("/", "\\");
            }
            else if ((index = unixPath.indexOf("/.wine/drive_x")) != -1) {
                driveLetter = "X:";
                dosPath = unixPath.substring(index + 14).replace("/", "\\");
            }
        }

        if (!dosPath.startsWith("\\")) dosPath += "\\";
        dosPath = driveLetter+StringUtils.removeEndSlash(dosPath);
        if (dosPath.equals(driveLetter)) dosPath += "\\";
        return dosPath;
    }

    public static String dosToUnixPath(String dosPath, Container container) {
        int index = dosPath.indexOf(":");
        if (index == -1) return "";

        String unixPath = "";
        String driveLetter = dosPath.substring(0, index).toUpperCase(Locale.ENGLISH);
        String relativePath = StringUtils.removeStartSlash(dosPath.substring(index+1).replace("\\", "/"));

        if (driveLetter.equals("C")) {
            unixPath = container.getRootDir()+"/.wine/drive_c/"+relativePath;
        }
        else if (driveLetter.equals("X")) {
            unixPath = container.getRootDir()+"/.wine/drive_x/"+relativePath;
        }
        else if (driveLetter.equals("Z")) {
            File rootDir = new File(container.getRootDir(), "../../");
            try {
                unixPath = rootDir.getCanonicalPath()+"/"+relativePath;
            }
            catch (IOException e) {}
        }
        else {
            for (Drive drive : container.drivesIterator()) {
                if (drive.letter.equals(driveLetter)) {
                    unixPath = drive.path+"/"+relativePath;
                    break;
                }
            }
        }

        return unixPath;
    }

public static void setWinVersion(Container container, String winVersionIdentifier) {
        WinVersions.WinVersion winVersion = WinVersions.getWinVersionByIdentifier(winVersionIdentifier);
        setWinVersion(container, winVersion);
    }

    public static void setWinVersion(Container container, int winVersionIdx) {
        WinVersions.WinVersion winVersion = WinVersions.getWinVersions()[winVersionIdx];
        setWinVersion(container, winVersion);
    }

    public static void setWinVersion(Container container, WinVersions.WinVersion winVersion) {
        String currentBuild = String.valueOf(winVersion.buildNumber);
        String currentVersion = winVersion.currentVersion != null ? winVersion.currentVersion : winVersion.majorVersion+"."+winVersion.minorVersion;

        File systemRegFile = new File(container.getRootDir(), ".wine/system.reg");
        try (WineRegistryEditor registryEditor = new WineRegistryEditor(systemRegFile)) {
            String key64 = "Software\\Microsoft\\Windows NT\\CurrentVersion";
            String key32 = "Software\\Wow6432Node\\Microsoft\\Windows NT\\CurrentVersion";
            String key9x64 = "Software\\Microsoft\\Windows\\CurrentVersion";
            String key9x32 = "Software\\Wow6432Node\\Microsoft\\Windows\\CurrentVersion";
            String keyEnv = "System\\CurrentControlSet\\Control\\Session Manager\\Environment";

            // Wine only falls back to the Windows 9x keys when the NT CurrentVersion value is missing,
            // so a 9x version removes the NT values (same as winecfg) and an NT version removes the 9x ones.
            if (winVersion.win9x) {
                String versionNumber = winVersion.majorVersion+"."+winVersion.minorVersion+"."+winVersion.buildNumber;
                for (String key : new String[]{key9x64, key9x32}) {
                    registryEditor.setStringValue(key, "VersionNumber", versionNumber);
                    registryEditor.setStringValue(key, "SubVersionNumber", winVersion.csdVersion);
                    registryEditor.setStringValue(key, "ProductName", "Microsoft "+winVersion.description);
                }

                for (String key : new String[]{key64, key32}) {
                    for (String name : new String[]{"CurrentVersion", "CurrentMajorVersionNumber", "CurrentMinorVersionNumber",
                                                    "CSDVersion", "CurrentBuild", "CurrentBuildNumber", "ProductName", "UBR"}) {
                        registryEditor.removeValue(key, name);
                    }
                }
                registryEditor.removeValue(keyEnv, "OS");
                return;
            }

            for (String key : new String[]{key9x64, key9x32}) {
                registryEditor.removeValue(key, "VersionNumber");
                registryEditor.removeValue(key, "SubVersionNumber");
                registryEditor.removeValue(key, "ProductName");
            }
            registryEditor.setStringValue(keyEnv, "OS", "Windows_NT");

            registryEditor.setStringValue(key32, "CurrentVersion", currentVersion);
            registryEditor.setDwordValue(key32, "CurrentMajorVersionNumber", winVersion.majorVersion);
            registryEditor.setDwordValue(key32, "CurrentMinorVersionNumber", winVersion.minorVersion);
            registryEditor.setStringValue(key32, "CSDVersion", winVersion.csdVersion);
            registryEditor.setStringValue(key32, "CurrentBuild", currentBuild);
            registryEditor.setStringValue(key32, "CurrentBuildNumber", currentBuild);
            registryEditor.setStringValue(key32, "ProductName", "Microsoft "+winVersion.description);

            registryEditor.setStringValue(key64, "CurrentVersion", currentVersion);
            registryEditor.setDwordValue(key64, "CurrentMajorVersionNumber", winVersion.majorVersion);
            registryEditor.setDwordValue(key64, "CurrentMinorVersionNumber", winVersion.minorVersion);
            registryEditor.setStringValue(key64, "CSDVersion", winVersion.csdVersion);
            registryEditor.setStringValue(key64, "CurrentBuild", currentBuild);
            registryEditor.setStringValue(key64, "CurrentBuildNumber", currentBuild);
            registryEditor.setStringValue(key64, "ProductName", "Microsoft "+winVersion.description);
        }
    }

    /* The registry of an Arm64EC container has font paths in the folder of its Wine, which is a
     * Wine package's or that of the built-in one of older versions of the app. */
    public static void updateArm64ECFontPaths(File containerDir, String oldPath, String newPath) {
        File systemRegFile = new File(containerDir, ".wine/system.reg");
        byte[] data = systemRegFile.isFile() ? FileUtils.read(systemRegFile) : null;
        if (data == null) return;

        // one char per byte, so everything else stays as it is
        String text = new String(data, StandardCharsets.ISO_8859_1);
        String newText = text.replace(toRegistryPath(oldPath), toRegistryPath(newPath));
        if (newText.equals(text)) return;

        File tmpFile = new File(containerDir, ".wine/system.reg.tmp");
        if (!FileUtils.write(tmpFile, newText.getBytes(StandardCharsets.ISO_8859_1)) || !tmpFile.renameTo(systemRegFile)) tmpFile.delete();
    }

    /* a rootfs folder as it is written in a .reg file, where backslashes are doubled */
    private static String toRegistryPath(String path) {
        return "Z:"+path.replace("/", "\\\\")+"\\\\";
    }

    private static void setupSystemFonts(WineRegistryEditor registryEditor, String winePath) {
        final String[][] corefonts = {
            {"Andale Mono (TrueType)", "andalemo.ttf"},
            {"Arial (TrueType)", "arial.ttf"},
            {"Arial Black (TrueType)", "ariblk.ttf"},
            {"Arial Bold (TrueType)", "arialbd.ttf"},
            {"Arial Bold Italic (TrueType)", "arialbi.ttf"},
            {"Arial Italic (TrueType)", "ariali.ttf"},
            {"Comic Sans MS (TrueType)", "comic.ttf"},
            {"Comic Sans MS Bold (TrueType)", "comicbd.ttf"},
            {"Courier New (TrueType)", "cour.ttf"},
            {"Courier New Bold (TrueType)", "courbd.ttf"},
            {"Courier New Bold Italic (TrueType)", "courbi.ttf"},
            {"Courier New Italic (TrueType)", "couri.ttf"},
            {"Georgia (TrueType)", "georgia.ttf"},
            {"Georgia Bold (TrueType)", "georgiab.ttf"},
            {"Georgia Bold Italic (TrueType)", "georgiaz.ttf"},
            {"Georgia Italic (TrueType)", "georgiai.ttf"},
            {"Impact (TrueType)", "impact.ttf"},
            {"Times New Roman (TrueType)", "times.ttf"},
            {"Times New Roman Bold (TrueType)", "timesbd.ttf"},
            {"Times New Roman Bold Italic (TrueType)", "timesbi.ttf"},
            {"Times New Roman Italic (TrueType)", "timesi.ttf"},
            {"Trebuchet MS (TrueType)", "trebuc.ttf"},
            {"Trebuchet MS Bold (TrueType)", "trebucbd.ttf"},
            {"Trebuchet MS Bold Italic (TrueType)", "trebucbi.ttf"},
            {"Trebuchet MS Italic (TrueType)", "trebucit.ttf"},
            {"Verdana (TrueType)", "verdana.ttf"},
            {"Verdana Bold (TrueType)", "verdanab.ttf"},
            {"Verdana Bold Italic (TrueType)", "verdanaz.ttf"},
            {"Verdana Italic (TrueType)", "verdanai.ttf"},
            {"Webdings (TrueType)", "webdings.ttf"}
        };

        registryEditor.setStringValues("Software\\Microsoft\\Windows\\CurrentVersion\\Fonts", corefonts);
        registryEditor.setStringValues("Software\\Microsoft\\Windows NT\\CurrentVersion\\Fonts", corefonts);

        String dosWinePath;
        File wineDir = new File(winePath);
        if (wineDir.exists() && wineDir.isAbsolute()) {
            dosWinePath = "Z:" + winePath.replace("/", "\\");
        } else {
            String wp = winePath;
            if (wp.startsWith("/")) wp = wp.substring(1);
            dosWinePath = "Z:\\opt\\" + wp.replace("/", "\\");
        }
        if (!dosWinePath.endsWith("\\")) dosWinePath += "\\";

        final String[][] wineFonts = {
            {"Marlett (TrueType)", dosWinePath + "share\\wine\\fonts\\marlett.ttf"},
            {"Symbol (TrueType)", dosWinePath + "share\\wine\\fonts\\symbol.ttf"},
            {"Tahoma (TrueType)", dosWinePath + "share\\wine\\fonts\\tahoma.ttf"},
            {"Tahoma Bold (TrueType)", dosWinePath + "share\\wine\\fonts\\tahomabd.ttf"},
            {"Wingdings (TrueType)", dosWinePath + "share\\wine\\fonts\\wingding.ttf"}
        };

        registryEditor.setStringValues("Software\\Microsoft\\Windows\\CurrentVersion\\Fonts", wineFonts);
        registryEditor.setStringValues("Software\\Microsoft\\Windows NT\\CurrentVersion\\Fonts", wineFonts);
    }

    public static void setDirect3DLibOverrides(Container container, boolean useNative) {
        final String[] direct3dLibs = {"d3d8", "d3d9", "d3d10", "d3d10_1", "d3d10core", "d3d11", "d3d12", "d3d12core", "ddraw", "dxgi", "wined3d"};
        final String dllOverridesKey = "Software\\Wine\\DllOverrides";
        File userRegFile = new File(container.getRootDir(), ".wine/user.reg");
        try (WineRegistryEditor registryEditor = new WineRegistryEditor(userRegFile)) {
            for (String name : direct3dLibs) {
                if (useNative) registryEditor.setStringValue(dllOverridesKey, name, "native,builtin");
                else registryEditor.setStringValue(dllOverridesKey, name, "builtin");
            }
        }
    }

    public static void setDDrawLibOverride(Container container, boolean useNative) {
        final String dllOverridesKey = "Software\\Wine\\DllOverrides";
        File userRegFile = new File(container.getRootDir(), ".wine/user.reg");
        try (WineRegistryEditor registryEditor = new WineRegistryEditor(userRegFile)) {
            if (useNative) registryEditor.setStringValue(dllOverridesKey, "ddraw", "native,builtin");
            else registryEditor.setStringValue(dllOverridesKey, "ddraw", "builtin");
        }
    }
}
