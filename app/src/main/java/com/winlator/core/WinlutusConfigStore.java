package com.winlator.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import androidx.preference.PreferenceManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Persists app settings and File Manager bookmarks/recents inside /storage/emulated/0/Winlutus/
 * so configurations survive app uninstall/reinstall.
 */
public final class WinlutusConfigStore {
    private static final String PREF_INITIALIZED = "winlutus_external_config_initialized";
    private static final String FILE_SETTINGS = "settings.json";
    private static final String FILE_MANAGER = "file_manager.json";

    private static final String[] STRING_KEYS = {
        "soundfont", "midi_input_device", "box64_preset", "fex_preset",
        "clipboard_charset", "wine_debug_channels", "log_file",
        "gamepad_player0", "gamepad_player1", "gamepad_player2", "gamepad_player3",
        "files_search_history", NativeCoverArt.PREF_COVER_SCRAPER_URL, NativeCoverArt.PREF_COVER_SCRAPER_USER
    };

    private static final String[] INT_KEYS = {
        "app_theme", "lc_index", "box64_logs", "cursor_color",
        "preferred_input_api", "files_view_style"
    };

    private static final String[] FLOAT_KEYS = {
        "cursor_speed", "cursor_scale", "overlay_opacity"
    };

    private static final String[] BOOLEAN_KEYS = {
        "move_cursor_to_touchpoint", "capture_pointer_on_external_mouse",
        "open_android_browser_from_wine", "use_android_clipboard_on_wine",
        "enable_background_protection", "enable_background_wakelock",
        "enable_wine_debug", "save_logs_to_file",
        "show_shortcuts_first", "files_side_panel", "files_show_hidden"
    };

    private WinlutusConfigStore() {}

    public static File getBaseDir() {
        File ext = Environment.getExternalStorageDirectory();
        File dir = new File(ext, "Winlutus");
        if (!dir.isDirectory()) {
            File alt = new File(ext, "WinLutus");
            if (alt.isDirectory()) {
                ensureNoMedia(alt);
                return alt;
            }
        }
        else {
            ensureNoMedia(dir);
        }
        return dir;
    }

    public static void ensureNoMedia(File dir) {
        if (dir == null) return;
        try {
            if (!dir.isDirectory()) dir.mkdirs();
            File nomedia = new File(dir, ".nomedia");
            if (!nomedia.exists()) nomedia.createNewFile();
        }
        catch (Exception ignored) {}
    }

    private static File getSettingsFile() {
        return new File(getBaseDir(), FILE_SETTINGS);
    }

    private static File getFileManagerFile() {
        return new File(getBaseDir(), FILE_MANAGER);
    }

    /**
     * On a fresh install, restores settings and File Manager bookmarks/recents from /Winlutus/.
     * On an existing install with no external backup yet, exports the current configuration.
     * Returns true if theme or language changed during restore.
     */
    public static boolean restoreOrBackup(Context context) {
        if (context == null) return false;
        ensureNoMedia(getBaseDir());
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        boolean initialized = prefs.getBoolean(PREF_INITIALIZED, false);
        File settingsFile = getSettingsFile();
        File fmFile = getFileManagerFile();

        if (!initialized) {
            boolean needsRecreate = false;
            if (settingsFile.isFile()) {
                int oldTheme = prefs.getInt("app_theme", 1);
                int oldLang = prefs.getInt("lc_index", 0);
                restoreSettings(prefs, settingsFile);
                int newTheme = prefs.getInt("app_theme", 1);
                int newLang = prefs.getInt("lc_index", 0);
                needsRecreate = (oldTheme != newTheme || oldLang != newLang);
            }
            else {
                saveSettings(context);
            }

            if (fmFile.isFile()) {
                restoreFileManager(prefs, fmFile);
            }
            else {
                saveFileManagerFromPrefs(prefs);
            }

            prefs.edit().putBoolean(PREF_INITIALIZED, true).apply();
            return needsRecreate;
        }

        if (!settingsFile.isFile()) saveSettings(context);
        if (!fmFile.isFile()) saveFileManagerFromPrefs(prefs);
        return false;
    }

    public static void saveSettings(Context context) {
        if (context == null) return;
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        try {
            JSONObject root = new JSONObject();
            JSONObject strings = new JSONObject();
            for (String k : STRING_KEYS) {
                if (prefs.contains(k)) strings.put(k, prefs.getString(k, ""));
            }
            JSONObject ints = new JSONObject();
            for (String k : INT_KEYS) {
                if (prefs.contains(k)) ints.put(k, prefs.getInt(k, 0));
            }
            JSONObject floats = new JSONObject();
            for (String k : FLOAT_KEYS) {
                if (prefs.contains(k)) floats.put(k, (double) prefs.getFloat(k, 0f));
            }
            JSONObject bools = new JSONObject();
            for (String k : BOOLEAN_KEYS) {
                if (prefs.contains(k)) bools.put(k, prefs.getBoolean(k, false));
            }
            root.put("strings", strings);
            root.put("ints", ints);
            root.put("floats", floats);
            root.put("booleans", bools);

            File dir = getBaseDir();
            if (!dir.exists()) dir.mkdirs();
            FileUtils.writeString(getSettingsFile(), root.toString(2));
        }
        catch (Exception ignored) {}
    }

    private static void restoreSettings(SharedPreferences prefs, File file) {
        try {
            String raw = FileUtils.readString(file);
            if (raw == null || raw.isEmpty()) return;
            JSONObject root = new JSONObject(raw);
            SharedPreferences.Editor editor = prefs.edit();

            JSONObject strings = root.optJSONObject("strings");
            if (strings != null) {
                for (String k : STRING_KEYS) {
                    if (strings.has(k)) editor.putString(k, strings.optString(k, ""));
                }
            }
            JSONObject ints = root.optJSONObject("ints");
            if (ints != null) {
                for (String k : INT_KEYS) {
                    if (ints.has(k)) editor.putInt(k, ints.optInt(k, 0));
                }
            }
            JSONObject floats = root.optJSONObject("floats");
            if (floats != null) {
                for (String k : FLOAT_KEYS) {
                    if (floats.has(k)) editor.putFloat(k, (float) floats.optDouble(k, 0.0));
                }
            }
            JSONObject bools = root.optJSONObject("booleans");
            if (bools != null) {
                for (String k : BOOLEAN_KEYS) {
                    if (bools.has(k)) editor.putBoolean(k, bools.optBoolean(k, false));
                }
            }
            editor.commit();
        }
        catch (Exception ignored) {}
    }

    public static ArrayList<String> loadFileManagerList(SharedPreferences prefs, String prefKey) {
        File file = getFileManagerFile();
        if (file.isFile()) {
            try {
                String raw = FileUtils.readString(file);
                if (raw != null && !raw.isEmpty()) {
                    JSONObject root = new JSONObject(raw);
                    JSONArray arr = root.optJSONArray(prefKey);
                    if (arr != null) {
                        ArrayList<String> list = new ArrayList<>(arr.length());
                        for (int i = 0; i < arr.length(); i++) list.add(arr.getString(i));
                        return list;
                    }
                }
            }
            catch (Exception ignored) {}
        }

        ArrayList<String> fallback = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs.getString(prefKey, "[]"));
            for (int i = 0; i < array.length(); i++) fallback.add(array.getString(i));
        }
        catch (Exception ignored) {}
        return fallback;
    }

    public static void saveFileManagerList(SharedPreferences prefs, String prefKey, List<String> items) {
        JSONArray array = new JSONArray();
        for (String item : items) array.put(item);
        prefs.edit().putString(prefKey, array.toString()).apply();

        try {
            File dir = getBaseDir();
            if (!dir.exists()) dir.mkdirs();
            File file = getFileManagerFile();
            JSONObject root = new JSONObject();
            if (file.isFile()) {
                String existing = FileUtils.readString(file);
                if (existing != null && !existing.isEmpty()) {
                    try {
                        root = new JSONObject(existing);
                    }
                    catch (Exception ignored) {}
                }
            }
            root.put(prefKey, array);
            FileUtils.writeString(file, root.toString(2));
        }
        catch (Exception ignored) {}
    }

    private static void saveFileManagerFromPrefs(SharedPreferences prefs) {
        try {
            JSONObject root = new JSONObject();
            root.put("files_bookmarks", new JSONArray(prefs.getString("files_bookmarks", "[]")));
            root.put("files_recent", new JSONArray(prefs.getString("files_recent", "[]")));
            File dir = getBaseDir();
            if (!dir.exists()) dir.mkdirs();
            FileUtils.writeString(getFileManagerFile(), root.toString(2));
        }
        catch (Exception ignored) {}
    }

    private static void restoreFileManager(SharedPreferences prefs, File file) {
        try {
            String raw = FileUtils.readString(file);
            if (raw == null || raw.isEmpty()) return;
            JSONObject root = new JSONObject(raw);
            SharedPreferences.Editor editor = prefs.edit();
            JSONArray bookmarks = root.optJSONArray("files_bookmarks");
            if (bookmarks != null) editor.putString("files_bookmarks", bookmarks.toString());
            JSONArray recent = root.optJSONArray("files_recent");
            if (recent != null) editor.putString("files_recent", recent.toString());
            editor.commit();
        }
        catch (Exception ignored) {}
    }
}
