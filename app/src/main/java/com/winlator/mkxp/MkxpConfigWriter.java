package com.winlator.mkxp;

import android.content.Context;

import com.winlator.core.FileUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Writes the runtime launcher config JSON passed to mkxp-z via --conf=<path>.
 * Keys match mkxp-z's src/config.cpp exactly.
 */
public class MkxpConfigWriter {
    public static final String WINLATOR_CJK_ALIAS = "__winlator_cjk__";

    private static final String[] CJK_SUBSTITUTE_FONTS = {
        "MS Gothic",
        "MS PGothic",
        "MS Mincho",
        "MS PMincho",
        "MS UI Gothic",
        "VL Gothic",
        "VL PGothic",
        "UmePlus Gothic",
        "UmePlus P Gothic",
        "Meiryo",
        "Meiryo UI",
        "Yu Gothic",
        "Yu Mincho",
        "SimSun",
        "NSimSun",
        "SimHei",
        "Microsoft YaHei",
        "Gulim",
        "Batang",
        "Malgun Gothic",
        "Arial",
        "Tahoma",
        "Verdana",
        "Courier New",
        "ＭＳ ゴシック",
        "ＭＳ Ｐゴシック",
        "ＭＳ 明朝",
        "ＭＳ Ｐ明朝",
        "メイリオ",
        "游ゴシック",
        "游明朝",
        "ヒラギノ角ゴ ProN",
        "HG丸ｺﾞｼｯｸM-PRO",
        "HGP創英角ｺﾞｼｯｸUB",
        "宋体",
        "黑体",
        "微软雅黑"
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
        // draw text through a GPU copy instead of uploading it straight into the
        // bitmap: with direct uploads some phone drivers lost the clear before a new
        // message page, so pages were written over the old text
        conf.put("subImageFix", true);

        File soundFont = MkxpRtpManager.resolveSoundFont(context);
        if (soundFont != null && soundFont.isFile()) {
            conf.put("midiSoundFont", soundFont.getAbsolutePath());
        }

        // Shared RTP folders for this RGSS version + sysfonts dir for Android CJK fonts
        JSONArray rtps = new JSONArray();
        if (game.isZipArchive()) {
            // Mount the game's .zip first so PhysFS streams Data/Graphics/Audio/Fonts directly from it.
            rtps.put(game.gameDir.getAbsolutePath());
        }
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
        // Only substitute families not already physically shipped in the game's or RTP's Fonts/ dir
        // so bundled/RTP fonts (e.g. VL Gothic, UmePlus Gothic, custom pixel fonts) remain native.
        String cjkFamily = MkxpRtpManager.getPrimaryCjkFontFamily(context, rtpDirs);
        if (cjkFamily != null && !cjkFamily.isEmpty()) {
            Set<String> presentLower = new HashSet<>();
            if (!game.isZipArchive()) {
                for (String fam : MkxpRtpManager.collectFontFamilies(game.gameDir)) {
                    presentLower.add(fam.toLowerCase(Locale.ENGLISH));
                }
            }
            for (String rtpDir : rtpDirs) {
                for (String fam : MkxpRtpManager.collectFontFamilies(new File(rtpDir))) {
                    presentLower.add(fam.toLowerCase(Locale.ENGLISH));
                }
            }

            JSONArray fontSubs = new JSONArray();
            fontSubs.put(WINLATOR_CJK_ALIAS + ">" + cjkFamily);
            for (String winFont : CJK_SUBSTITUTE_FONTS) {
                if (winFont.equalsIgnoreCase(cjkFamily)) continue;
                if (presentLower.contains(winFont.toLowerCase(Locale.ENGLISH))) continue;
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
}
