package com.winlator.core;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;

import com.winlator.win32.MSBitmap;
import com.winlator.xenvironment.RootFS;
import com.winlator.xserver.ScreenInfo;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;

public abstract class WineThemeManager {
    public enum Theme {LIGHT, DARK}
    public enum BackgroundType {IMAGE, COLOR}
    public static final String DEFAULT_DESKTOP_THEME = "DARK,IMAGE,#0277bd";
    public static final String DEFAULT_WALLPAPER_ID = "wallpaper-1";

    /* Winlator's dark scheme only suits the programs that draw everything with the system colors;
     * installers and games mix them with colors of their own (black text on a dark face), so
     * like on Windows the classic colors stay light for every other program */
    public static final String[] DARK_MODE_PROGRAMS = {"wfm.exe", "explorer.exe", "AkelPad.exe", "regedit.exe", "winecfg.exe", "taskmgr.exe", "notepad.exe", "iexplore.exe"};

    /* web pages in Internet Explorer: Wine's Gecko (Firefox 47) has no dark mode for sites, so its
     * own page colors are forced to the system ones (read by the custom Wine from GeckoPrefs) */
    public static final String[] DARK_PAGE_PROGRAMS = {"iexplore.exe"};

    private static final String[][] LIGHT_COLORS = {
        {"ActiveBorder", "245 245 245"},
        {"ActiveTitle", "96 125 139"},
        {"ButtonAlternateFace", "245 245 245"},
        {"ButtonDkShadow", "158 158 158"},
        {"ButtonFace", "245 245 245"},
        {"ButtonHilight", "224 224 224"},
        {"ButtonLight", "255 255 255"},
        {"ButtonShadow", "158 158 158"},
        {"ButtonText", "0 0 0"},
        {"GradientActiveTitle", "96 125 139"},
        {"GradientInactiveTitle", "117 117 117"},
        {"GrayText", "158 158 158"},
        {"Hilight", "2 136 209"},
        {"HilightText", "255 255 255"},
        {"HotTrackingColor", "2 136 209"},
        {"InactiveBorder", "255 255 255"},
        {"InactiveTitle", "117 117 117"},
        {"InactiveTitleText", "200 200 200"},
        {"InfoText", "0 0 0"},
        {"InfoWindow", "255 255 255"},
        {"Menu", "245 245 245"},
        {"MenuBar", "245 245 245"},
        {"MenuHilight", "2 136 209"},
        {"MenuText", "0 0 0"},
        {"Scrollbar", "245 245 245"},
        {"TitleText", "255 255 255"},
        {"Window", "245 245 245"},
        {"WindowFrame", "158 158 158"},
        {"WindowText", "0 0 0"}
    };

    private static final String[][] DARK_COLORS = {
        {"ActiveBorder", "48 48 48"},
        {"ActiveTitle", "33 33 33"},
        {"ButtonAlternateFace", "33 33 33"},
        {"ButtonDkShadow", "0 0 0"},
        {"ButtonFace", "33 33 33"},
        {"ButtonHilight", "48 48 48"},
        {"ButtonLight", "48 48 48"},
        {"ButtonShadow", "0 0 0"},
        {"ButtonText", "255 255 255"},
        {"GradientActiveTitle", "33 33 33"},
        {"GradientInactiveTitle", "33 33 33"},
        {"GrayText", "117 117 117"},
        {"Hilight", "2 136 209"},
        {"HilightText", "255 255 255"},
        {"HotTrackingColor", "2 136 209"},
        {"InactiveBorder", "48 48 48"},
        {"InactiveTitle", "33 33 33"},
        {"InactiveTitleText", "117 117 117"},
        {"InfoText", "255 255 255"},
        {"InfoWindow", "255 255 255"},
        {"Menu", "33 33 33"},
        {"MenuBar", "48 48 48"},
        {"MenuHilight", "2 136 209"},
        {"MenuText", "255 255 255"},
        {"Scrollbar", "48 48 48"},
        {"TitleText", "255 255 255"},
        {"Window", "48 48 48"},
        {"WindowFrame", "0 0 0"},
        {"WindowText", "255 255 255"}
    };

    public static class ThemeInfo {
        public final Theme theme;
        public final BackgroundType backgroundType;
        public final int backgroundColor;
        public final String wallpaperId;

        public ThemeInfo(String value) {
            String[] values = value.split(",");
            theme = Theme.valueOf(values[0]);

            if (values.length < 3) {
                backgroundColor = Color.parseColor(values[1]);
                backgroundType = BackgroundType.IMAGE;
            }
            else {
                backgroundType = BackgroundType.valueOf(values[1]);
                backgroundColor = Color.parseColor(values[2]);
            }

            String lastValue = values[values.length-1];
            wallpaperId = lastValue.startsWith("wallpaper-") ? lastValue : (lastValue.equals("0") ? DEFAULT_WALLPAPER_ID : "user-wallpaper");
        }
    }

    public static void apply(Context context, ThemeInfo themeInfo, ScreenInfo screenInfo) {
        File rootDir = RootFS.find(context).getRootDir();
        File userRegFile = new File(rootDir, RootFS.WINEPREFIX+"/user.reg");
        String background = Color.red(themeInfo.backgroundColor)+" "+Color.green(themeInfo.backgroundColor)+" "+Color.blue(themeInfo.backgroundColor);

        if (themeInfo.backgroundType == BackgroundType.IMAGE) createWallpaperBMPFile(context, themeInfo.wallpaperId, screenInfo);

        try (WineRegistryEditor registryEditor = new WineRegistryEditor(userRegFile)) {
            registryEditor.setStringValue("Control Panel\\Desktop", "ThemeActive", "1");
            if (themeInfo.backgroundType == BackgroundType.IMAGE) {
                registryEditor.setStringValue("Control Panel\\Desktop", "Wallpaper", RootFS.getDosUserCachePath()+"\\wallpaper.bmp");
            }
            else registryEditor.removeValue("Control Panel\\Desktop", "Wallpaper");

            String personalizeKey = "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize";
            boolean dark = themeInfo.theme == Theme.DARK;
            registryEditor.setDwordValue(personalizeKey, "AppsUseLightTheme", dark ? 0 : 1);
            registryEditor.setDwordValue(personalizeKey, "SystemUsesLightTheme", dark ? 0 : 1);

            for (String[] color : LIGHT_COLORS) registryEditor.setStringValue("Control Panel\\Colors", color[0], color[1]);
            registryEditor.setStringValue("Control Panel\\Colors", "Background", background);

            /* per program colors, read by Wine before the global ones */
            for (String program : DARK_MODE_PROGRAMS) {
                String colorsKey = "Software\\Wine\\AppDefaults\\"+program+"\\Control Panel\\Colors";
                if (dark) {
                    for (String[] color : DARK_COLORS) registryEditor.setStringValue(colorsKey, color[0], color[1]);
                    registryEditor.setStringValue(colorsKey, "Background", background);
                }
                else registryEditor.removeKey(colorsKey);
            }

            for (String program : DARK_PAGE_PROGRAMS) {
                String prefsKey = "Software\\Wine\\AppDefaults\\"+program+"\\MSHTML\\GeckoPrefs";
                if (dark) {
                    registryEditor.setStringValue(prefsKey, "browser.display.use_system_colors", "true");
                    registryEditor.setDwordValue(prefsKey, "browser.display.document_color_use", 2);
                    registryEditor.setStringValue(prefsKey, "browser.anchor_color", "#8ab4f8");
                    registryEditor.setStringValue(prefsKey, "browser.visited_color", "#c58af9");
                }
                else registryEditor.removeKey(prefsKey);
            }
        }
    }

    private static void createWallpaperBMPFile(Context context, String wallpaperId, ScreenInfo screenInfo) {
        final int outputHeight = 480;
        int outputWidth = (int)Math.ceil(((float)outputHeight / screenInfo.height) * screenInfo.width);

        Bitmap outputBitmap = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Canvas canvas = new Canvas(outputBitmap);

        File userWallpaperFile = getUserWallpaperFile(context);
        if (wallpaperId.equals("user-wallpaper") && userWallpaperFile.isFile()) {
            Bitmap image = BitmapFactory.decodeFile(userWallpaperFile.getPath());
            Rect srcRect = new Rect(0, 0, image.getWidth(), image.getHeight());
            Rect dstRect = new Rect(0, 0, outputWidth, outputHeight);
            canvas.drawBitmap(image, srcRect, dstRect, paint);
        }
        else if (wallpaperId.startsWith("wallpaper-")) {
            String wallpaperDir = "wallpapers/"+wallpaperId;
            JSONObject config;
            try {
                config = new JSONObject(FileUtils.readString(context, wallpaperDir+"/config.json"));
            }
            catch (JSONException e) {
                return;
            }

            int primaryColor = Color.parseColor(config.optString("primaryColor", "#ffffff"));
            int secondaryColor = Color.parseColor(config.optString("secondaryColor", "#ffffff"));
            String orientation = config.optString("orientation", "none");
            float scale = (float)config.optDouble("scale", 1.0);
            Bitmap wallpaperBitmap = ImageUtils.getBitmapFromAsset(context, wallpaperDir+"/image.png");
            paint.setStyle(Paint.Style.FILL);

            if (orientation.equals("horizontal")) {
                paint.setColor(primaryColor);
                canvas.drawRect(0, 0, outputWidth * 0.5f, outputHeight, paint);
                paint.setColor(secondaryColor);
                canvas.drawRect(outputWidth * 0.5f, 0, outputWidth, outputHeight, paint);
            }
            else if (orientation.equals("vertical")) {
                paint.setColor(primaryColor);
                canvas.drawRect(0, 0, outputWidth, outputHeight * 0.5f, paint);
                paint.setColor(secondaryColor);
                canvas.drawRect(0, outputHeight * 0.5f, outputWidth, outputHeight, paint);
            }

            float targetSize = outputHeight * scale;
            float centerX = (outputWidth - targetSize) * 0.5f;
            float centerY = (outputHeight - targetSize) * 0.5f;
            Rect srcRect = new Rect(0, 0, wallpaperBitmap.getWidth(), wallpaperBitmap.getHeight());
            RectF dstRect = new RectF(centerX, centerY, centerX + targetSize, centerY + targetSize);
            canvas.drawBitmap(wallpaperBitmap, srcRect, dstRect, paint);
        }

        RootFS rootFS = RootFS.find(context);
        MSBitmap.create(outputBitmap, new File(rootFS.getRootDir(), RootFS.USER_CACHE_PATH +"/wallpaper.bmp"));
    }

    public static File getUserWallpaperFile(Context context) {
        return new File(RootFS.find(context).getRootDir(), RootFS.USER_CONFIG_PATH +"/user-wallpaper.png");
    }
}
