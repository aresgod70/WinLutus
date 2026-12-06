package com.winlator.runtime;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.widget.Button;

import com.winlator.R;
import com.winlator.contentdialog.ContentDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.FileUtils;

import org.json.JSONObject;

import java.io.File;

/**
 * Resolves installed companion runtime APKs (preferring our own com.winlutus.runtime.*
 * packages, with automatic fallback to compatible installed Tyranor/JoiPlay runtimes)
 * and launches Ren'Py, Godot or YU-RIS games via Intent.
 */
public final class ExternalRuntimeLauncher {
    // Winlator companion runtime v1 contract
    public static final String ACTION_WINLATOR_LAUNCH = "com.winlutus.runtime.action.LAUNCH";
    public static final String EXTRA_WINLATOR_PROTOCOL_VERSION = "com.winlutus.runtime.extra.PROTOCOL_VERSION";
    public static final String EXTRA_WINLATOR_FOLDER_PATH = "com.winlutus.runtime.extra.FOLDER_PATH";
    public static final String EXTRA_WINLATOR_ENTRY_FILE = "com.winlutus.runtime.extra.ENTRY_FILE";
    public static final String EXTRA_WINLATOR_GAME_TITLE = "com.winlutus.runtime.extra.GAME_TITLE";
    public static final String EXTRA_WINLATOR_ORIENTATION = "com.winlutus.runtime.extra.ORIENTATION";
    public static final String EXTRA_WINLATOR_SETTINGS = "com.winlutus.runtime.extra.SETTINGS";
    public static final int WINLATOR_PROTOCOL_VERSION = 1;

    // Tyranor v1 contract (com.tyranor.runtime.renpy86 fallback)
    private static final String EXTRA_TYRANOR_FOLDER_PATH = "com.tyranor.runtime.extra.FOLDER_PATH";
    private static final String EXTRA_TYRANOR_GAME_TITLE = "com.tyranor.runtime.extra.GAME_TITLE";
    private static final String EXTRA_TYRANOR_PROTOCOL_VERSION = "com.tyranor.runtime.extra.PROTOCOL_VERSION";
    private static final String EXTRA_TYRANOR_SETTINGS = "com.tyranor.runtime.extra.SETTINGS";

    // Tyranor-Next YU-RIS host contract (com.tyranor.next.yuris fallback)
    private static final String TYRANOR_YURIS_ACTIVITY = "com.tyranor.next.yuris.YurisLaunchActivity";
    private static final String EXTRA_TYRANOR_YURIS_GAME_DIR = "com.tyranor.next.yuris.extra.GAME_DIR";
    private static final String EXTRA_TYRANOR_YURIS_TITLE = "com.tyranor.next.yuris.extra.TITLE";

    // JoiPlay contract fallback
    private static final String EXTRA_JOIPLAY_GAME = "game";
    private static final String EXTRA_JOIPLAY_SETTINGS = "settings";
    private static final String EXTRA_JOIPLAY_ORIENTATION = "orientation";

    public static final class ModuleStatus {
        public final ExternalEngineType engine;
        public final boolean installed;
        public final boolean isPrimary;
        public final boolean outdated;
        public final String packageName;
        public final String versionName;
        public final long versionCode;

        ModuleStatus(
            ExternalEngineType engine,
            boolean installed,
            boolean isPrimary,
            boolean outdated,
            String packageName,
            String versionName,
            long versionCode
        ) {
            this.engine = engine;
            this.installed = installed;
            this.isPrimary = isPrimary;
            this.outdated = outdated;
            this.packageName = packageName;
            this.versionName = versionName;
            this.versionCode = versionCode;
        }

        public boolean isReady() {
            return installed && !outdated;
        }
    }

    private ExternalRuntimeLauncher() {}

    public static ModuleStatus getModuleStatus(Context context, ExternalEngineType engine) {
        if (context == null || engine == null) {
            return new ModuleStatus(engine, false, false, false, "", "", 0L);
        }

        PackageInfo primary = getPackageInfo(context, engine.primaryPackage);
        if (primary != null) {
            long vc = getVersionCode(primary);
            boolean outdated = engine.primaryMinVersionCode > 0 && vc < engine.primaryMinVersionCode;
            return new ModuleStatus(
                engine, true, true, outdated,
                engine.primaryPackage,
                primary.versionName != null ? primary.versionName : String.valueOf(vc),
                vc
            );
        }

        if (engine.fallbackPackage != null && !engine.fallbackPackage.isEmpty()) {
            PackageInfo fallback = getPackageInfo(context, engine.fallbackPackage);
            if (fallback != null) {
                long vc = getVersionCode(fallback);
                boolean outdated = engine.fallbackMinVersionCode > 0 && vc < engine.fallbackMinVersionCode;
                return new ModuleStatus(
                    engine, true, false, outdated,
                    engine.fallbackPackage,
                    fallback.versionName != null ? fallback.versionName : String.valueOf(vc),
                    vc
                );
            }
        }

        return new ModuleStatus(engine, false, false, false, engine.primaryPackage, "", 0L);
    }

    public static void launch(Context context, ExternalRuntimeGame game) {
        if (context == null || game == null) return;
        if (!game.exists()) {
            AppUtils.showToast(context, R.string.html5_game_not_found);
            return;
        }

        ExternalEngineType engine = game.getEffectiveEngine();
        ModuleStatus status = getModuleStatus(context, engine);
        // If a Ren'Py 8.5 game has no 8.5 runtime installed, automatically fall back to Ren'Py 8.6 if ready.
        if (!status.isReady() && engine == ExternalEngineType.RENPY_85 && game.runtimeOverride == null) {
            ModuleStatus fallback86 = getModuleStatus(context, ExternalEngineType.RENPY_86);
            if (fallback86.isReady()) {
                engine = ExternalEngineType.RENPY_86;
                status = fallback86;
            }
        }
        if (!status.isReady()) {
            showInstallPrompt(context, game, status);
            return;
        }

        Intent intent;
        if (status.isPrimary) {
            intent = buildWinlatorIntent(game, engine);
        }
        else if (engine.fallbackProtocol == ExternalEngineType.FallbackProtocol.TYRANOR_RENPY86) {
            intent = buildTyranorRenPy86Intent(game, engine);
        }
        else if (engine.fallbackProtocol == ExternalEngineType.FallbackProtocol.TYRANOR_YURIS) {
            intent = buildTyranorYurisIntent(game, engine);
        }
        else if (engine.fallbackProtocol == ExternalEngineType.FallbackProtocol.JOIPLAY_RENPY) {
            syncJoiPlayRenPyConfig(game);
            intent = buildJoiPlayRenPyIntent(game, engine);
        }
        else {
            if (game.entry != null && game.entry.toLowerCase().endsWith(".exe")) {
                AppUtils.showToast(context, R.string.external_godot_embedded_pck_unsupported);
                return;
            }
            intent = buildJoiPlayGodotIntent(game, engine);
        }

        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK |
            Intent.FLAG_GRANT_READ_URI_PERMISSION |
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        );

        try {
            context.startActivity(intent);
        }
        catch (ActivityNotFoundException e) {
            showInstallPrompt(context, game, status);
        }
        catch (Exception e) {
            AppUtils.showToast(context, context.getString(R.string.external_runtime_launch_failed, e.getMessage()));
        }
    }

    public static boolean openDownloadPage(Context context, ExternalEngineType engine) {
        if (context == null || engine == null || engine.downloadUrl == null || engine.downloadUrl.isEmpty()) {
            return false;
        }
        try {
            Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(engine.downloadUrl));
            view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(view);
            return true;
        }
        catch (Exception e) {
            return false;
        }
    }

    private static void showInstallPrompt(Context context, ExternalRuntimeGame game, ModuleStatus status) {
        ExternalEngineType engine = status.engine;
        String msg = status.outdated
            ? context.getString(R.string.external_runtime_outdated_msg, engine.title, status.versionName)
            : context.getString(R.string.external_runtime_missing_msg, engine.title);

        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(R.string.external_runtime_required_title);
        dialog.setMessage(msg);
        Button btConfirm = dialog.findViewById(R.id.BTConfirm);
        btConfirm.setText(R.string.download);
        dialog.setOnConfirmCallback(() -> openDownloadPage(context, engine));
        dialog.show();
    }

    private static Intent buildWinlatorIntent(ExternalRuntimeGame game, ExternalEngineType engine) {
        String folder = normalizeDirPath(game.gameDir);
        Intent intent = new Intent(ACTION_WINLATOR_LAUNCH).setPackage(engine.primaryPackage);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.putExtra(EXTRA_WINLATOR_PROTOCOL_VERSION, WINLATOR_PROTOCOL_VERSION);
        intent.putExtra(EXTRA_WINLATOR_FOLDER_PATH, folder);
        intent.putExtra(EXTRA_WINLATOR_ENTRY_FILE, game.entry != null ? game.entry : "");
        intent.putExtra(EXTRA_WINLATOR_GAME_TITLE, game.name != null ? game.name : engine.title);
        intent.putExtra(EXTRA_WINLATOR_ORIENTATION, mapOrientation(game.orientation));
        intent.putExtra(EXTRA_WINLATOR_SETTINGS, buildWinlatorSettingsJson(game, engine));
        return intent;
    }

    private static String buildWinlatorSettingsJson(ExternalRuntimeGame game, ExternalEngineType engine) {
        try {
            JSONObject values = new JSONObject();
            if (engine.isRenPy()) {
                values.put("hw_video", game.hwVideo ? "on" : "off");
                values.put("autosave", game.autosave ? "on" : "off");
                values.put("phone_small_variant", game.phoneSmallVariant);
                values.put("vsync", game.vsync);
                values.put("less_memory", game.lessMemory);
                values.put("less_updates", game.lessUpdates);
                values.put("dont_use_gl2", game.dontUseGl2);
                values.put("recompile", game.recompile);
                values.put("cheats", game.cheats);
            }
            else if (engine.isGodot()) {
                values.put("rendering_method", game.compatibilityRenderer ? "gl_compatibility" : "auto");
                values.put("hide_gamepad", game.hideGamepad);
                values.put("diagonal_movement", game.diagonalMovement);
                values.put("haptic_feedback", game.hapticFeedback);
            }
            return new JSONObject()
                .put("version", WINLATOR_PROTOCOL_VERSION)
                .put("values", values)
                .toString();
        }
        catch (Exception e) {
            return "{}";
        }
    }

    private static Intent buildTyranorRenPy86Intent(ExternalRuntimeGame game, ExternalEngineType engine) {
        String folder = normalizeDirPath(game.gameDir);
        Intent intent = new Intent(engine.fallbackAction).setPackage(engine.fallbackPackage);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.putExtra(EXTRA_TYRANOR_FOLDER_PATH, folder);
        intent.putExtra(EXTRA_TYRANOR_GAME_TITLE, game.name != null ? game.name : engine.title);
        intent.putExtra(EXTRA_TYRANOR_PROTOCOL_VERSION, 1);
        try {
            JSONObject values = new JSONObject()
                .put("hw_video", game.hwVideo ? "on" : "off")
                .put("autosave", game.autosave ? "on" : "off")
                .put("phone_small_variant", game.phoneSmallVariant)
                .put("vsync", game.vsync)
                .put("less_memory", game.lessMemory)
                .put("less_updates", game.lessUpdates)
                .put("recompile", game.recompile)
                .put("virtual_keys", true)
                .put("gamepad", true)
                .put("update_check", false);
            String settings = new JSONObject()
                .put("version", 1)
                .put("values", values)
                .toString();
            intent.putExtra(EXTRA_TYRANOR_SETTINGS, settings);
        }
        catch (Exception ignored) {}
        return intent;
    }

    /* The host validates the folder itself and keeps its own defaults when no settings are sent. */
    private static Intent buildTyranorYurisIntent(ExternalRuntimeGame game, ExternalEngineType engine) {
        Intent intent = new Intent(engine.fallbackAction);
        intent.setClassName(engine.fallbackPackage, TYRANOR_YURIS_ACTIVITY);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.putExtra(EXTRA_TYRANOR_YURIS_GAME_DIR, normalizeDirPath(game.gameDir));
        intent.putExtra(EXTRA_TYRANOR_YURIS_TITLE, game.name != null ? game.name : engine.title);
        return intent;
    }

    private static Intent buildJoiPlayRenPyIntent(ExternalRuntimeGame game, ExternalEngineType engine) {
        String folder = normalizeDirPath(game.gameDir);
        String gameId = Integer.toHexString(folder.hashCode());
        Intent intent = new Intent(engine.fallbackAction).setPackage(engine.fallbackPackage);
        try {
            JSONObject gameJson = new JSONObject()
                .put("title", game.name != null && !game.name.isEmpty() ? game.name : engine.title)
                .put("id", gameId)
                .put("folder", folder)
                .put("execFile", "")
                .put("type", "renpy");
            JSONObject app = new JSONObject()
                .put("cheats", new JSONObject().put("boolean", game.cheats));
            JSONObject renpy = new JSONObject()
                .put("renpy_hw_video", new JSONObject().put("boolean", game.hwVideo))
                .put("renpy_autosave", new JSONObject().put("boolean", game.autosave))
                .put("renpy_phonesmallvariant", new JSONObject().put("boolean", game.phoneSmallVariant))
                .put("renpy_vsync", new JSONObject().put("boolean", game.vsync))
                .put("renpy_less_memory", new JSONObject().put("boolean", game.lessMemory))
                .put("renpy_less_updates", new JSONObject().put("boolean", game.lessUpdates))
                .put("renpy_dont_use_gl2", new JSONObject().put("boolean", game.dontUseGl2))
                .put("renpy_recompile", new JSONObject().put("boolean", game.recompile));
            JSONObject settingsJson = new JSONObject()
                .put("app", app)
                .put("renpy", renpy);

            intent.putExtra(EXTRA_JOIPLAY_GAME, gameJson.toString());
            intent.putExtra(EXTRA_JOIPLAY_SETTINGS, settingsJson.toString());
            intent.putExtra(EXTRA_JOIPLAY_ORIENTATION, mapOrientation(game.orientation));
        }
        catch (Exception ignored) {}
        return intent;
    }

    private static void syncJoiPlayRenPyConfig(ExternalRuntimeGame game) {
        try {
            String folder = normalizeDirPath(game.gameDir);
            String gameId = Integer.toHexString(folder.hashCode());
            File extRoot = Environment.getExternalStorageDirectory();
            File cfg = folder.startsWith(extRoot.getAbsolutePath())
                ? new File(folder, "configuration.json")
                : new File(extRoot, "JoiPlay/games/" + gameId + "/configuration.json");
            if (!cfg.isFile()) return;
            String raw = FileUtils.readString(cfg);
            if (raw == null || raw.isEmpty()) return;
            JSONObject json = new JSONObject(raw);
            json.put("cheats", game.cheats);
            json.put("renpy_hw_video", game.hwVideo);
            json.put("renpy_autosave", game.autosave);
            json.put("renpy_phonesmallvariant", game.phoneSmallVariant);
            json.put("renpy_vsync", game.vsync);
            json.put("renpy_less_memory", game.lessMemory);
            json.put("renpy_less_updates", game.lessUpdates);
            json.put("renpy_dont_use_gl2", game.dontUseGl2);
            json.put("renpy_recompile", game.recompile);
            FileUtils.writeString(cfg, json.toString());
        }
        catch (Exception ignored) {}
    }

    private static Intent buildJoiPlayGodotIntent(ExternalRuntimeGame game, ExternalEngineType engine) {
        String folder = normalizeDirPath(game.gameDir);
        String gameId = Integer.toHexString(folder.hashCode());
        Intent intent = new Intent(engine.fallbackAction).setPackage(engine.fallbackPackage);
        try {
            JSONObject gameJson = new JSONObject()
                .put("title", game.name != null && !game.name.isEmpty() ? game.name : engine.title)
                .put("id", gameId)
                .put("folder", folder)
                .put("execFile", game.entry != null ? game.entry : "")
                .put("type", engine.id);
            JSONObject others = new JSONObject()
                .put("diagonalMovement", new JSONObject().put("boolean", game.diagonalMovement))
                .put("hideGamepad", new JSONObject().put("boolean", game.hideGamepad))
                .put("hapticFeedback", new JSONObject().put("boolean", game.hapticFeedback));
            JSONObject settingsJson = new JSONObject().put("others", others);

            intent.putExtra(EXTRA_JOIPLAY_GAME, gameJson.toString());
            intent.putExtra(EXTRA_JOIPLAY_SETTINGS, settingsJson.toString());
            intent.putExtra(EXTRA_JOIPLAY_ORIENTATION, mapOrientation(game.orientation));
        }
        catch (Exception ignored) {}
        return intent;
    }

    private static String normalizeDirPath(File dir) {
        if (dir == null) return "";
        String path = dir.getAbsolutePath();
        if (!new File(path).isDirectory()) {
            try {
                String canon = dir.getCanonicalPath();
                if (new File(canon).isDirectory()) path = canon;
            }
            catch (Exception ignored) {}
        }
        if (!new File(path).isDirectory()) {
            if (path.startsWith("/mnt/media_rw/")) {
                String alt = "/storage/" + path.substring("/mnt/media_rw/".length());
                if (new File(alt).isDirectory()) path = alt;
            }
            else if (path.startsWith("/storage/")) {
                String alt = "/mnt/media_rw/" + path.substring("/storage/".length());
                if (new File(alt).isDirectory()) path = alt;
            }
        }
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    private static int mapOrientation(String orientation) {
        if ("portrait".equals(orientation)) return ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        if ("auto".equals(orientation)) return ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        return ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
    }

    private static PackageInfo getPackageInfo(Context context, String packageName) {
        if (packageName == null || packageName.isEmpty()) return null;
        try {
            PackageManager pm = context.getApplicationContext().getPackageManager();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0));
            }
            return pm.getPackageInfo(packageName, 0);
        }
        catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    private static long getVersionCode(PackageInfo info) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return info.getLongVersionCode();
        }
        return info.versionCode;
    }
}
