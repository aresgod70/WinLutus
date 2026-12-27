package com.winlator.core;

import android.content.Context;
import android.os.Parcel;
import android.os.Parcelable;
import android.util.Log;

import androidx.annotation.NonNull;

import com.winlator.contents.ContentProfile;
import com.winlator.contents.ContentsManager;
import com.winlator.xenvironment.RootFS;

import java.io.File;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class WineInfo implements Parcelable {
    public static final WineInfo WINE_X86_64 = new WineInfo("11.6", null, "x86_64", "/opt/x86_64-wine");
    public static final WineInfo WINE_ARM64EC = new WineInfo("11.6", null, "arm64ec", "/opt/arm64ec-wine");
    public static final WineInfo MAIN_WINE_VERSION = WINE_X86_64;
    /* The Arm64EC Wine came with the app until 2026-12, first installed like a Wine package, then in
     * its own folder. Now it is a .wcp again; a phone that already has the old one keeps it. */
    public static final String OLD_ARM64EC_IDENTIFIER = "Wine-11.6-arm64ec-0";
    public static final String PACKAGES_PATH = "/opt/contents/Wine";
    public static final String OLD_ARM64EC_PATH = PACKAGES_PATH+"/11.6-arm64ec-0";
    /* the built-in Wines of older rootfs versions: 10.10 x86_64 now means the built-in Wine,
     * 10.14 arm64ec is shipped as a .wcp (versionName 10.14-arm64ec, versionCode 0) */
    private static final String LEGACY_X86_64 = "Wine-10.10-x86_64";
    private static final String LEGACY_ARM64EC = "Wine-10.14-arm64ec";
    private static final Pattern pattern = Pattern.compile("^wine\\-([0-9\\.]+)\\-?(?:(.+)\\-)?(x86_64|arm64ec)$", Pattern.CASE_INSENSITIVE);
    public final String version;
    public final String subversion;
    public final String path;
    private String arch;

    public WineInfo(String version, String arch) {
        this.version = version;
        this.subversion = null;
        this.arch = arch;
        this.path = null;
    }

    public WineInfo(String version, String subversion, String arch, String path) {
        this.version = version;
        this.subversion = subversion != null && !subversion.isEmpty() ? subversion : null;
        this.arch = arch;
        this.path = path;
    }

    private WineInfo(Parcel in) {
        version = in.readString();
        subversion = in.readString();
        arch = in.readString();
        path = in.readString();
    }

    public String getArch() {
        return arch;
    }

    public void setArch(String arch) {
        this.arch = arch;
    }

    public boolean isWin64() {
        return true; // 强制为 64 位环境
    }

    public String getExecutable(Context context, boolean wow64Mode) {
        // x86_64: 使用 wine（现代 Wine 统一使用 wine 命令）
        // arm64ec: 使用 wine
        return "wine";
    }

    public boolean isDefaultWine() {
        return (this == WINE_X86_64) || (path != null && path.equals("/opt/x86_64-wine"));
    }

    /* comes with the app, so it can't be removed */
    public boolean isBuiltIn() {
        return this == WINE_X86_64 || this == WINE_ARM64EC;
    }

    public String identifier() {
        if (isBuiltIn()) return "Wine-"+version+"-"+arch;
        return "wine-"+fullVersion()+"-"+arch;
    }

    public String fullVersion() {
        return version+(subversion != null ? "-"+subversion : "");
    }

    @NonNull
    @Override
    public String toString() {
        return identifier();
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Parcelable.Creator<WineInfo> CREATOR = new Parcelable.Creator<WineInfo>() {
        public WineInfo createFromParcel(Parcel in) {
            return new WineInfo(in);
        }

        public WineInfo[] newArray(int size) {
            return new WineInfo[size];
        }
    };

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeString(version);
        dest.writeString(subversion);
        dest.writeString(arch);
        dest.writeString(path);
    }

    @NonNull
    public static WineInfo fromIdentifier(Context context, String identifier) {
        if (identifier == null) return MAIN_WINE_VERSION;

        if (identifier.equalsIgnoreCase(WINE_X86_64.identifier()) || identifier.equalsIgnoreCase(LEGACY_X86_64)) return WINE_X86_64;
        if (identifier.equalsIgnoreCase(WINE_ARM64EC.identifier()) || isOldArm64ECWine(context, identifier)) return WINE_ARM64EC;
        if (identifier.equalsIgnoreCase(LEGACY_ARM64EC)) identifier = LEGACY_ARM64EC + "-0";

        ContentsManager contentsManager = new ContentsManager(context);
        contentsManager.syncContents();
        ContentProfile profile = contentsManager.getProfileByEntryName(identifier);
        if (profile != null && profile.type == ContentProfile.ContentType.CONTENT_TYPE_WINE) {
            File installDir = ContentsManager.getInstallDir(context, profile);
            if (installDir.exists()) {
                String arch = identifier.contains("arm64ec") ? "arm64ec" : "x86_64";
                String rootfsPath = RootFS.find(context).getRootDir().getPath();
                String absPath = installDir.getAbsolutePath();
                String relPath = absPath.startsWith(rootfsPath) ? absPath.substring(rootfsPath.length()) : absPath;
                if (relPath.startsWith("/")) relPath = relPath.substring(1);
                android.util.Log.d("Winlator", "WCP Wine path - absolute: " + absPath + ", relative: " + relPath);
                return new WineInfo(profile.verName, null, arch, relPath);
            }
        }

        RootFS rootFS = RootFS.find(context);
        File installedWineDir = rootFS.getInstalledWineDir();
        File customWineDir = new File(installedWineDir, identifier);

        if (!customWineDir.exists()) {
            File contentsWineDir = new File(rootFS.getRootDir(), "opt/contents/Wine/" + identifier);
            if (contentsWineDir.exists()) {
                customWineDir = contentsWineDir;
            } else if (installedWineDir.exists()) {
                File[] files = installedWineDir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f.getName().equalsIgnoreCase(identifier)) {
                            customWineDir = f;
                            break;
                        }
                    }
                }
            }
        }

        String path = customWineDir.exists() ? customWineDir.getAbsolutePath() : rootFS.getRootDir().getPath() + "/opt/contents/Wine/" + identifier;

        Matcher matcher = pattern.matcher(identifier);
        if (matcher.find()) {
            return new WineInfo(matcher.group(1), matcher.group(2), matcher.group(3).toLowerCase(), path);
        } else {
            Matcher verMatcher = Pattern.compile("([0-9]+\\.[0-9]+)").matcher(identifier);
            String ver = verMatcher.find() ? verMatcher.group(1) : "10.17";
            String arch = identifier.toLowerCase().contains("arm64ec") ? "arm64ec" : "x86_64";
            return new WineInfo(ver, null, arch, path);
        }
    }

    /* whether the Arm64EC Wine of an older version of the app is still there */
    public static boolean isBuiltInArm64ECInstalled(Context context) {
        return (new File(RootFS.find(context).getRootDir(), WINE_ARM64EC.path)).isDirectory();
    }

    /* whether this is an Arm64EC Wine that is not installed; the path can be absolute or inside the rootfs */
    public boolean isArm64ECMissing(Context context) {
        return "arm64ec".equals(arch) && path != null && !(new File(RootFS.find(context).getRootDir(), path)).isDirectory() && !(new File(path)).isDirectory();
    }

    /* the folder name (version-code) of the newest installed .wcp that can replace the built-in Arm64EC Wine */
    public static String findArm64ECPackage(Context context) {
        String prefix = WINE_ARM64EC.version+"-arm64ec-";
        File[] files = (new File(RootFS.find(context).getRootDir(), PACKAGES_PATH)).listFiles();
        String result = null;
        int maxCode = -1;
        if (files != null) for (File file : files) {
            String name = file.getName();
            if (!name.startsWith(prefix) || !(new File(file, ContentsManager.PROFILE_NAME)).isFile()) continue;
            try {
                int code = Integer.parseInt(name.substring(prefix.length()));
                if (code > maxCode) {
                    maxCode = code;
                    result = name;
                }
            }
            catch (NumberFormatException e) {}
        }
        return result;
    }

    /* whether this old name means the built-in Arm64EC Wine and not a .wcp installed by the user */
    public static boolean isOldArm64ECWine(Context context, String wineVersion) {
        return OLD_ARM64EC_IDENTIFIER.equalsIgnoreCase(wineVersion) && isBuiltInArm64ECInstalled(context) &&
               !(new File(RootFS.find(context).getRootDir(), OLD_ARM64EC_PATH)).isDirectory();
    }

    public static boolean isMainWineVersion(String wineVersion) {
        return wineVersion == null || wineVersion.equalsIgnoreCase(WINE_X86_64.identifier()) || wineVersion.equalsIgnoreCase(LEGACY_X86_64);
    }

    public boolean isVersionAtLeast(int targetMajor, int targetMinor) {
        if (version == null || version.isEmpty()) return false;
        try {
            String cleanVersion = version.replaceAll("[^0-9\\.]", "");
            String[] parts = cleanVersion.split("\\.");
            int major = parts.length > 0 && !parts[0].isEmpty() ? Integer.parseInt(parts[0]) : 0;
            int minor = parts.length > 1 && !parts[1].isEmpty() ? Integer.parseInt(parts[1]) : 0;
            if (major > targetMajor) return true;
            if (major == targetMajor) return minor >= targetMinor;
        } catch (Exception e) {
            Log.e("WineInfo", "Failed to parse version: " + version, e);
        }
        return false;
    }

    public boolean isWine112OrNewer() {
        return isVersionAtLeast(11, 2);
    }
}
