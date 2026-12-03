package com.winlator.mkxp;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.Os;

import androidx.preference.PreferenceManager;

import com.winlator.core.DefaultVersion;
import com.winlator.core.FileUtils;
import com.winlator.core.GeneralComponents;
import com.winlator.core.TarCompressorUtils;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Manages shared RTP folders (RPG Maker XP / VX / VX Ace), Ruby 3.1 stdlib
 * extraction, compat.rb installation, system CJK font symlinks, and Winlator's
 * SoundFont resolution for mkxp-z.
 */
public class MkxpRtpManager {
    public static final String PREF_RTP_XP = "mkxp_rtp_xp";
    public static final String PREF_RTP_VX = "mkxp_rtp_vx";
    public static final String PREF_RTP_VX_ACE = "mkxp_rtp_vxace";

    private static final String RUBY_VERSION = "3.1.0";
    private static final String RUBY_MARKER = ".extracted_v1";

    public static String getPrefKey(MkxpEngine engine) {
        switch (engine) {
            case RPG_MAKER_XP: return PREF_RTP_XP;
            case RPG_MAKER_VX: return PREF_RTP_VX;
            case RPG_MAKER_VX_ACE:
            default:
                return PREF_RTP_VX_ACE;
        }
    }

    public static String getPrefKey(int rgssVersion) {
        return getPrefKey(MkxpEngine.fromRgssVersion(rgssVersion));
    }

    public static String getRtpPath(Context context, MkxpEngine engine) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        String saved = prefs.getString(getPrefKey(engine), "");
        return saved != null ? saved.trim() : "";
    }

    public static void setRtpPath(Context context, MkxpEngine engine, String path) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        prefs.edit().putString(getPrefKey(engine), path != null ? path.trim() : "").apply();
    }

    public static List<String> getRtpDirsForVersion(Context context, int rgssVersion) {
        List<String> dirs = new ArrayList<>();
        MkxpEngine engine = MkxpEngine.fromRgssVersion(rgssVersion);
        String configured = getRtpPath(context, engine);
        if (!configured.isEmpty()) {
            File dir = new File(configured);
            if (dir.isDirectory()) dirs.add(dir.getAbsolutePath());
        }

        String sub;
        if (rgssVersion == 1) sub = "xp";
        else if (rgssVersion == 2) sub = "vx";
        else sub = "vxace";

        File defaultDir = new File(new File(context.getFilesDir(), "mkxp_rtp"), sub);
        if (defaultDir.isDirectory()) {
            String path = defaultDir.getAbsolutePath();
            if (!dirs.contains(path)) dirs.add(path);
        }
        return dirs;
    }

    public static File getMkxpRootDir(Context context) {
        File dir = new File(context.getFilesDir(), "mkxp");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    public static File getRubyStdlibDir(Context context) {
        return new File(new File(getMkxpRootDir(context), "ruby"), RUBY_VERSION);
    }

    public static File getCompatScriptFile(Context context) {
        return new File(getMkxpRootDir(context), "compat.rb");
    }

    public static File getSysFontsRtpDir(Context context) {
        return new File(getMkxpRootDir(context), "sysfonts");
    }

    /** Ensures Ruby 3.1 stdlib, compat.rb, and system font links are ready on disk. */
    public static void ensureRuntimeAssets(Context context) {
        ensureRubyStdlib(context);
        ensureCompatScript(context);
        ensureSysFonts(context);
    }

    private static void ensureRubyStdlib(Context context) {
        File rubyBase = new File(getMkxpRootDir(context), "ruby");
        File stdlibDir = new File(rubyBase, RUBY_VERSION);
        File marker = new File(stdlibDir, RUBY_MARKER);
        if (marker.isFile()) return;

        if (stdlibDir.isDirectory()) FileUtils.delete(stdlibDir);
        rubyBase.mkdirs();
        if (TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, context, "mkxp_ruby.tzst", rubyBase)) {
            if (stdlibDir.isDirectory()) {
                FileUtils.writeString(marker, "ok\n");
            }
        }
    }

    private static void ensureCompatScript(Context context) {
        File target = getCompatScriptFile(context);
        FileUtils.copy(context, "mkxp/compat.rb", target);
    }

    /**
     * Symlinks Android's CJK and fallback system fonts into <filesDir>/mkxp/sysfonts/Fonts/
     * so mkxp-z's PhysFS font scanner discovers them and fontSub can map Windows font names.
     */
    private static void ensureSysFonts(Context context) {
        File fontsDir = new File(getSysFontsRtpDir(context), "Fonts");
        if (!fontsDir.isDirectory()) fontsDir.mkdirs();

        String[] candidates = {
            "/system/fonts/NotoSansCJK-Regular.ttc",
            "/system/fonts/NotoSerifCJK-Regular.ttc",
            "/system/fonts/DroidSansFallback.ttf",
            "/system/fonts/Roboto-Regular.ttf"
        };
        for (String fontPath : candidates) {
            File src = new File(fontPath);
            if (!src.isFile()) continue;
            File link = new File(fontsDir, src.getName());
            if (link.exists()) continue;
            try {
                Os.symlink(src.getAbsolutePath(), link.getAbsolutePath());
            }
            catch (Exception e) {
                FileUtils.symlink(src.getAbsolutePath(), link.getAbsolutePath());
            }
        }
    }

    /** Returns the primary CJK font family name available via sysfonts, or null. */
    public static String getPrimaryCjkFontFamily() {
        if (new File("/system/fonts/NotoSansCJK-Regular.ttc").isFile()) {
            return "Noto Sans CJK JP";
        }
        if (new File("/system/fonts/DroidSansFallback.ttf").isFile()) {
            return "Droid Sans Fallback";
        }
        return null;
    }

    /**
     * Resolves Winlator's selected MIDI SoundFont (.sf2) to an accessible file path
     * for mkxp-z's FluidSynth loader, caching built-in asset soundfonts under
     * <filesDir>/mkxp/soundfont/winlator.sf2.
     */
    public static File resolveSoundFont(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        String soundfont = prefs.getString("soundfont", DefaultVersion.SOUNDFONT);
        if (soundfont == null || soundfont.isEmpty()) return null;

        if (!GeneralComponents.isBuiltinComponent(GeneralComponents.Type.SOUNDFONT, soundfont)) {
            File userSf2 = new File(GeneralComponents.getComponentDir(GeneralComponents.Type.SOUNDFONT, context), soundfont + ".sf2");
            if (userSf2.isFile() && userSf2.length() > 0) return userSf2;
        }

        File sfDir = new File(getMkxpRootDir(context), "soundfont");
        File destination = new File(sfDir, "winlator.sf2");
        File nameFile = new File(sfDir, "winlator.sf2.name");
        String installed = nameFile.isFile() ? FileUtils.readString(nameFile) : null;

        if (!destination.isFile() || destination.length() == 0 || installed == null || !soundfont.equals(installed.trim())) {
            if (!sfDir.isDirectory()) sfDir.mkdirs();
            File tmp = new File(sfDir, "winlator.sf2.tmp");
            tmp.delete();

            if (GeneralComponents.isBuiltinComponent(GeneralComponents.Type.SOUNDFONT, soundfont)) {
                FileUtils.copy(context, "soundfont/" + soundfont + ".sf2", tmp);
            }
            else {
                File source = new File(GeneralComponents.getComponentDir(GeneralComponents.Type.SOUNDFONT, context), soundfont + ".sf2");
                if (source.isFile()) FileUtils.copy(source, tmp);
            }

            if (!tmp.isFile() || tmp.length() == 0 || !tmp.renameTo(destination)) {
                tmp.delete();
                return destination.isFile() ? destination : null;
            }
            FileUtils.writeString(nameFile, soundfont);
        }
        return destination.isFile() ? destination : null;
    }
}
