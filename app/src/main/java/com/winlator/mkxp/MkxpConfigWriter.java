package com.winlator.mkxp;

import android.content.Context;

import com.winlator.core.FileUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.List;

/**
 * Writes the runtime launcher config JSON passed to mkxp-z via --conf=<path>.
 * Keys match mkxp-z's src/config.cpp exactly.
 */
public class MkxpConfigWriter {
    private static final String[] CJK_SUBSTITUTE_FONTS = {
        "MS Gothic",
        "MS PGothic",
        "MS Mincho",
        "MS PMincho",
        "VL Gothic",
        "UmePlus Gothic",
        "Meiryo",
        "Meiryo UI",
        "Yu Gothic",
        "MS UI Gothic",
        "SimSun",
        "SimHei",
        "Gulim",
        "Batang"
    };

    public static File write(Context context, MkxpGame game) throws Exception {
        MkxpRtpManager.ensureRuntimeAssets(context);

        File runtimeDir = new File(new File(MkxpRtpManager.getMkxpRootDir(context), "runtime"), game.id);
        if (!runtimeDir.isDirectory()) runtimeDir.mkdirs();
        File configFile = new File(runtimeDir, "mkxp.json");

        JSONObject conf = new JSONObject();
        int rgssVersion = game.getEffectiveRgssVersion();
        conf.put("rgssVersion", rgssVersion);
        conf.put("fixedAspectRatio", !game.stretch);
        conf.put("smoothScaling", game.smoothScaling);
        conf.put("vsync", game.vsync);
        conf.put("frameSkip", game.frameSkip);
        conf.put("fullscreen", true);
        conf.put("winResizable", true);
        conf.put("enableReset", true);
        conf.put("enableSettings", true);
        conf.put("allowSymlinks", true);

        File soundFont = MkxpRtpManager.resolveSoundFont(context);
        if (soundFont != null && soundFont.isFile()) {
            conf.put("midiSoundFont", soundFont.getAbsolutePath());
        }

        // Shared RTP folders for this RGSS version + sysfonts dir for Android CJK fonts
        JSONArray rtps = new JSONArray();
        List<String> rtpDirs = MkxpRtpManager.getRtpDirsForVersion(context, rgssVersion);
        for (String rtpDir : rtpDirs) {
            rtps.put(rtpDir);
        }
        File sysFontsDir = MkxpRtpManager.getSysFontsRtpDir(context);
        File sysFontsSub = new File(sysFontsDir, "Fonts");
        if (sysFontsSub.isDirectory()) {
            String[] fontFiles = sysFontsSub.list();
            if (fontFiles != null && fontFiles.length > 0) {
                rtps.put(sysFontsDir.getAbsolutePath());
            }
        }
        if (rtps.length() > 0) {
            conf.put("RTP", rtps);
        }

        // CJK font substitutions (mkxp-z format: "FromFamily>ToFamily").
        // Skip overriding VL Gothic / bundled fonts when the game ships its own Fonts/ directory.
        String cjkFamily = MkxpRtpManager.getPrimaryCjkFontFamily();
        if (cjkFamily != null && !hasBundledFonts(game.gameDir)) {
            JSONArray fontSubs = new JSONArray();
            for (String winFont : CJK_SUBSTITUTE_FONTS) {
                fontSubs.put(winFont + ">" + cjkFamily);
            }
            conf.put("fontSub", fontSubs);
        }

        // Ruby 3.1 stdlib load paths
        JSONArray loadPaths = new JSONArray();
        File stdlibDir = MkxpRtpManager.getRubyStdlibDir(context);
        if (stdlibDir.isDirectory()) {
            loadPaths.put(stdlibDir.getAbsolutePath());
            File[] subDirs = stdlibDir.listFiles(File::isDirectory);
            if (subDirs != null) {
                for (File sub : subDirs) {
                    if (sub.getName().contains("android")) {
                        loadPaths.put(sub.getAbsolutePath());
                    }
                }
            }
        }
        if (loadPaths.length() > 0) {
            conf.put("rubyLoadpath", loadPaths);
        }

        // Optional Ruby 1.8/1.9 compatibility preload shim
        if (game.compatShim) {
            File compatFile = MkxpRtpManager.getCompatScriptFile(context);
            if (compatFile.isFile()) {
                JSONArray preloads = new JSONArray();
                preloads.put(compatFile.getAbsolutePath());
                conf.put("preloadScript", preloads);
            }
        }

        FileUtils.writeString(configFile, conf.toString(2));
        return configFile;
    }

    private static boolean hasBundledFonts(File gameDir) {
        if (gameDir == null || !gameDir.isDirectory()) return false;
        File[] children = gameDir.listFiles();
        if (children == null) return false;
        for (File child : children) {
            if (child.isDirectory() && child.getName().equalsIgnoreCase("Fonts")) {
                File[] fonts = child.listFiles();
                if (fonts != null) {
                    for (File f : fonts) {
                        String name = f.getName().toLowerCase(java.util.Locale.ENGLISH);
                        if (f.isFile() && (name.endsWith(".ttf") || name.endsWith(".otf") || name.endsWith(".ttc"))) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }
}
