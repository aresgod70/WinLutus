package com.winlator.mkxp;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import androidx.preference.PreferenceManager;

import com.winlator.R;
import com.winlator.core.AppUtils;
import com.winlator.core.FileUtils;
import com.winlator.runtime.controls.ControlsOverlay;
import com.winlator.widget.LogView;

import org.libsdl.app.SDLActivity;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * Runs an RPG Maker XP / VX / VX Ace game natively with mkxp-z (OpenGL ES + CRuby 3.1).
 * Lives in its own isolated process (":mkxp") so CRuby's process-global state is torn
 * down cleanly via System.exit(0) when exiting.
 */
public class MkxpGameActivity extends SDLActivity {
    public static final String EXTRA_GAME_ID = "game_id";
    public static final int RESULT_RESTART = 1001;
    private static final String TAG = "WinlatorMkxp";

    /* profile used the first time a game starts: Keyboard */
    private static final int DEFAULT_PROFILE_ID = 103;

    /** Read natively by mkxp-z src/main.cpp via JNI before reading Game.ini / mkxp.json. */
    @SuppressWarnings("unused")
    private static String GAME_PATH = "";
    private static String CONFIG_PATH = null;

    private MkxpGame game;
    private ControlsOverlay controlsOverlay;
    private boolean paused;
    private MkxpGameInput gameInput;
    private PrintStream logStream;
    private Process logcatProcess;
    private Thread logcatThread;

    private static native void nativeRequestQuit();
    private static native void nativeSetStretch(boolean stretch);
    private static native void nativeSetPaused(boolean paused);

    public static Intent createIntent(Context context, MkxpGame game) {
        Intent intent = new Intent(context, MkxpGameActivity.class);
        intent.putExtra(EXTRA_GAME_ID, game.id);
        return intent;
    }

    public static void start(Context context, MkxpGame game) {
        context.startActivity(createIntent(context, game));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        openLog();

        String gameId = getIntent().getStringExtra(EXTRA_GAME_ID);
        game = gameId != null ? MkxpGame.findById(this, gameId) : null;
        if (game == null || !game.exists()) {
            log("ERROR: mkxp-z game not found (id=" + gameId + ", dir=" + (game != null ? game.gameDir : null) + ")");
            super.onCreate(savedInstanceState);
            AppUtils.showToast(this, R.string.html5_game_not_found);
            finish();
            System.exit(0);
            return;
        }

        if (game.isZipArchive()) {
            File workDir = prepareZipWorkDir(game);
            GAME_PATH = workDir.getAbsolutePath();
        }
        else {
            GAME_PATH = game.gameDir.getAbsolutePath();
        }
        try {
            File confFile = MkxpConfigWriter.write(this, game);
            CONFIG_PATH = confFile.getAbsolutePath();
            log("mkxp-z runtime: " + game.name + " (" + game.engine.title + ") dir=" + GAME_PATH + " conf=" + CONFIG_PATH);
            String confText = FileUtils.readString(confFile);
            if (confText != null) log("mkxp.json:\n" + confText);
        }
        catch (Exception e) {
            Log.e(TAG, "Failed to prepare mkxp-z runtime config", e);
            log("ERROR: Failed to prepare mkxp-z runtime config: " + Log.getStackTraceString(e));
            super.onCreate(savedInstanceState);
            AppUtils.showToast(this, R.string.mkxp_launch_error);
            finish();
            System.exit(0);
            return;
        }

        if ("portrait".equals(game.orientation)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        }
        else if ("landscape".equals(game.orientation)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        super.onCreate(savedInstanceState);

        if (mLayout == null || mSurface == null) {
            log("ERROR: SDL initialization failed (mBrokenLibraries=" + SDLActivity.mBrokenLibraries + ", mLayout=" + mLayout + ", mSurface=" + mSurface + ")");
            return;
        }

        gameInput = new MkxpGameInput(mSurface);

        // Route bare-screen touches through MkxpGameInput so touchInput toggle and
        // two-finger tap (Escape/Cancel) work consistently with or without on-screen controls.
        mSurface.setOnTouchListener((v, event) -> {
            if (!game.touchInput) return true;
            gameInput.onTouch(event);
            return true;
        });

        // touches that miss the on-screen controls reach mSurface
        controlsOverlay = ControlsOverlay.attach(this, gameInput, createControlsOptions());
        hideSystemUI();
    }

    @Override
    public void setOrientationBis(int w, int h, boolean resizable, String hint) {
        if (game != null && "landscape".equals(game.orientation)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            return;
        }
        if (game != null && "portrait".equals(game.orientation)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
            return;
        }
        super.setOrientationBis(w, h, resizable, hint);
    }

    /* the same side buttons, editor, keyboard and menu as the other native games,
     * plus this engine's own settings */
    private ControlsOverlay.Options createControlsOptions() {
        ControlsOverlay.Options options = new ControlsOverlay.Options();
        options.gameKey = game.id;
        options.translatorGamePath = game.gameDir != null ? game.gameDir.getAbsolutePath() : game.name;
        options.defaultProfileId = DEFAULT_PROFILE_ID;
        options.startHidden = !game.showControls;
        options.onExit = this::exitGame;
        options.menuItemsTitle = game.engine.title;
        options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.html5_touch_input), () -> game.touchInput, () -> {
            game.touchInput = !game.touchInput;
            game.save(this);
            AppUtils.showToast(this, game.touchInput ? R.string.html5_touch_input_on : R.string.html5_touch_input_off);
        }));
        options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.stretch_to_screen), () -> game.stretch, () -> {
            game.stretch = !game.stretch;
            game.save(this);
            try {
                nativeSetStretch(game.stretch);
            }
            catch (UnsatisfiedLinkError e) {
                AppUtils.showToast(this, R.string.mkxp_restart_required);
            }
        }));
        options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.mkxp_smooth_scaling), () -> game.smoothScaling, () -> {
            game.smoothScaling = !game.smoothScaling;
            game.save(this);
            AppUtils.showToast(this, R.string.mkxp_restart_required);
        }));
        options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.mkxp_vsync), () -> game.vsync, () -> {
            game.vsync = !game.vsync;
            game.save(this);
            AppUtils.showToast(this, R.string.mkxp_restart_required);
        }));
        // stops the game and its sound, e.g. to read or translate a text
        options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.mkxp_pause), () -> paused, this::togglePause));
        options.onPauseAction = this::togglePause;
        options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.mkxp_soft_reset), null, () -> {
            if (gameInput != null) gameInput.sendTapKey(KeyEvent.KEYCODE_F12);
        }));
        return options;
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (mHasMultiWindow && game != null) {
            resumeNativeThread();
        }
    }

    @Override
    protected String[] getLibraries() {
        return new String[] {
            "SDL2",
            "SDL2_image",
            "SDL2_ttf",
            "SDL2_sound",
            "openal",
            "ruby",
            "mkxp-z"
        };
    }

    @Override
    protected String[] getArguments() {
        ArrayList<String> args = new ArrayList<>();
        if (CONFIG_PATH != null && !CONFIG_PATH.isEmpty()) {
            args.add("--conf=" + CONFIG_PATH);
        }
        return args.toArray(new String[0]);
    }

    private void hideSystemUI() {
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
        );
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUI();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setMessage(R.string.html5_exit_game)
                    .setPositiveButton("OK", (d, w) -> exitGame())
                    .setNegativeButton("Cancel", (d, w) -> hideSystemUI())
                    .setOnDismissListener((d) -> hideSystemUI())
                    .show();
            }
            return true;
        }
        // controller buttons mapped in the controls profile (Controller buttons...)
        if (controlsOverlay != null && controlsOverlay.onKeyEvent(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (controlsOverlay != null && controlsOverlay.onGenericMotionEvent(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }

    private void restartGame() {
        if (game != null) {
            Intent data = new Intent();
            data.putExtra(EXTRA_GAME_ID, game.id);
            setResult(RESULT_RESTART, data);
        }
        closeLog();
        finish();
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    private void togglePause() {
        try {
            nativeSetPaused(!paused);
            paused = !paused;
            AppUtils.showToast(this, paused ? R.string.mkxp_paused : R.string.mkxp_resumed);
        }
        catch (UnsatisfiedLinkError ignored) {}
    }

    private void exitGame() {
        closeLog();
        finish();
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    @Override
    public int messageboxShowMessageBox(
            final int flags, final String title, final String message,
            final int[] buttonFlags, final int[] buttonIds, final String[] buttonTexts, final int[] colors) {
        log("SDL MessageBox [" + title + "]: " + message);

        // Render SDL message boxes with a dark system dialog theme so text is always readable
        // (AppThemeFullscreenDark inherits Theme.AppCompat.Light which renders white text on white).
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return -1;
        }
        final int[] result = {-1};
        final boolean[] done = {false};
        final Object lock = new Object();
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) {
                synchronized (lock) {
                    done[0] = true;
                    lock.notifyAll();
                }
                return;
            }
            AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title != null && !title.isEmpty() ? title : "mkxp-z")
                .setMessage(message != null ? message : "")
                .setCancelable(true)
                .setOnCancelListener(d -> {
                    synchronized (lock) {
                        done[0] = true;
                        lock.notifyAll();
                    }
                });

            if (buttonTexts != null && buttonTexts.length > 0 && buttonIds != null && buttonIds.length == buttonTexts.length) {
                for (int i = 0; i < Math.min(buttonTexts.length, 3); i++) {
                    final int btnId = buttonIds[i];
                    String label = buttonTexts[i];
                    if (i == 0) {
                        builder.setPositiveButton(label, (d, w) -> {
                            synchronized (lock) {
                                result[0] = btnId;
                                done[0] = true;
                                lock.notifyAll();
                            }
                        });
                    }
                    else if (i == 1) {
                        builder.setNegativeButton(label, (d, w) -> {
                            synchronized (lock) {
                                result[0] = btnId;
                                done[0] = true;
                                lock.notifyAll();
                            }
                        });
                    }
                    else {
                        builder.setNeutralButton(label, (d, w) -> {
                            synchronized (lock) {
                                result[0] = btnId;
                                done[0] = true;
                                lock.notifyAll();
                            }
                        });
                    }
                }
            }
            else {
                builder.setPositiveButton("OK", (d, w) -> {
                    synchronized (lock) {
                        result[0] = 0;
                        done[0] = true;
                        lock.notifyAll();
                    }
                });
            }

            try {
                builder.show();
            }
            catch (Exception e) {
                synchronized (lock) {
                    done[0] = true;
                    lock.notifyAll();
                }
            }
        });

        synchronized (lock) {
            while (!done[0]) {
                try {
                    lock.wait();
                }
                catch (InterruptedException ignored) {}
            }
        }
        return result[0];
    }

    @Override
    protected void onDestroy() {
        if (gameInput != null) {
            gameInput.destroy();
            gameInput = null;
        }
        closeLog();
        // Terminate the isolated :mkxp process immediately so SDLActivity.onDestroy() never deadlocks.
        android.os.Process.killProcess(android.os.Process.myPid());
        super.onDestroy();
    }

    /**
     * Creates a persistent writable directory for a .zip-backed RPG Maker game right
     * next to the .zip (named like the .zip, matching HTML5 zipped games) so Game.ini
     * and save files (Save*.rxdata / Save*.rvdata2) stay accessible and survive reinstalls,
     * while assets stream directly from the .zip mounted via PhysFS.
     */
    private File prepareZipWorkDir(MkxpGame mkxpGame) {
        File legacyDir = new File(new File(MkxpRtpManager.getMkxpRootDir(this), "saves"), mkxpGame.id);
        File workDir = null;
        if (mkxpGame.gameDir != null && mkxpGame.gameDir.getParentFile() != null) {
            String baseName = mkxpGame.gameDir.getName().replaceAll("(?i)\\.zip$", "");
            if (!baseName.isEmpty()) {
                File siblingDir = new File(mkxpGame.gameDir.getParentFile(), baseName);
                if (siblingDir.isDirectory() || siblingDir.mkdirs()) {
                    workDir = siblingDir;
                }
            }
        }
        if (workDir == null) {
            workDir = legacyDir;
            if (!workDir.isDirectory()) workDir.mkdirs();
        }
        else if (legacyDir.isDirectory() && !legacyDir.equals(workDir)) {
            migrateLegacySaves(legacyDir, workDir);
        }

        File gameIni = new File(workDir, "Game.ini");
        if (!gameIni.isFile()) {
            boolean extracted = false;
            try (ZipNames.Reader zr = ZipNames.openReader(mkxpGame.gameDir)) {
                ZipNames.Entry iniEntry = null;
                for (ZipNames.Entry entry : zr.entries) {
                    if (entry.isDirectory || entry.name == null) continue;
                    String norm = entry.name.replace('\\', '/');
                    while (norm.startsWith("./")) norm = norm.substring(2);
                    while (norm.startsWith("/")) norm = norm.substring(1);
                    if (norm.equalsIgnoreCase("game.ini")) {
                        iniEntry = entry;
                        break;
                    }
                    int slash = norm.indexOf('/');
                    if (iniEntry == null && slash > 0 && norm.substring(slash + 1).equalsIgnoreCase("game.ini")) {
                        iniEntry = entry;
                    }
                }
                if (iniEntry != null) {
                    try (java.io.InputStream in = zr.openStream(iniEntry);
                         FileOutputStream out = new FileOutputStream(gameIni)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    extracted = true;
                }
            }
            catch (Exception ignored) {}

            if (!extracted) {
                int ver = mkxpGame.getEffectiveRgssVersion();
                String scripts = ver == 1 ? "Data\\Scripts.rxdata" : (ver == 2 ? "Data\\Scripts.rvdata" : "Data\\Scripts.rvdata2");
                String lib = ver == 1 ? "RGSS104E.dll" : (ver == 2 ? "RGSS202E.dll" : "System\\RGSS301.dll");
                FileUtils.writeString(gameIni, "[Game]\nLibrary=" + lib + "\nScripts=" + scripts + "\nTitle=" + mkxpGame.name + "\n");
            }
        }
        return workDir;
    }

    private static void migrateLegacySaves(File srcDir, File dstDir) {
        File[] children = srcDir.listFiles();
        if (children == null) return;
        for (File child : children) {
            File target = new File(dstDir, child.getName());
            if (child.isDirectory()) {
                if (!target.isDirectory()) target.mkdirs();
                migrateLegacySaves(child, target);
            }
            else if (child.isFile() && !target.exists()) {
                FileUtils.copy(child, target);
            }
        }
    }

    private void openLog() {
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(this);
        if (!preferences.getBoolean("save_logs_to_file", false)) return;
        try {
            String path = preferences.getString("log_file", LogView.getLogFile().getPath());
            if (path == null || path.trim().isEmpty()) path = LogView.getLogFile().getPath();
            File logFile = new File(path);
            File parent = logFile.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            logStream = new PrintStream(new FileOutputStream(logFile, false), true, "UTF-8");

            final Thread.UncaughtExceptionHandler previousHandler = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
                log("UNCAUGHT EXCEPTION on " + thread.getName() + ":\n" + Log.getStackTraceString(throwable));
                if (previousHandler != null) previousHandler.uncaughtException(thread, throwable);
            });

            startLogcatCapture();
        }
        catch (Exception e) {
            Log.e(TAG, "Failed to open log file", e);
            logStream = null;
        }
    }

    /** Captures native mkxp-z / SDL / OpenAL / Ruby logcat output for this :mkxp process into logs.txt. */
    private void startLogcatCapture() {
        final int pid = android.os.Process.myPid();
        logcatThread = new Thread(() -> {
            try {
                logcatProcess = new ProcessBuilder("logcat", "-v", "time", "--pid=" + pid)
                    .redirectErrorStream(true)
                    .start();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(logcatProcess.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        writeRawLog(line);
                    }
                }
            }
            catch (Exception e) {
                log("logcat capture stopped: " + e.getMessage());
            }
        }, "MkxpLogcatCapture");
        logcatThread.setDaemon(true);
        logcatThread.start();
    }

    private synchronized void closeLog() {
        if (logcatProcess != null) {
            logcatProcess.destroy();
            logcatProcess = null;
        }
        if (logcatThread != null) {
            logcatThread.interrupt();
            logcatThread = null;
        }
        if (logStream != null) {
            logStream.flush();
            logStream.close();
            logStream = null;
        }
    }

    private synchronized void writeRawLog(String line) {
        if (logStream == null) return;
        logStream.println(line);
        logStream.flush();
    }

    private synchronized void log(String line) {
        if (logStream == null) return;
        String time = new SimpleDateFormat("HH:mm:ss", Locale.ENGLISH).format(new Date());
        logStream.println("[" + time + "]  " + line);
        logStream.flush();
    }

    // ---------------------------------------------------------------------
    // Static JNI callbacks invoked by mkxp-z (systemImpl.cpp / android-binding.cpp)
    // ---------------------------------------------------------------------

    @SuppressWarnings("unused")
    private static String getSystemLanguage() {
        return Locale.getDefault().toString();
    }

    @SuppressWarnings("unused")
    public static String getUserName() {
        return "Winlator";
    }

    @SuppressWarnings("unused")
    public static byte[] bridge(String cmd, byte[] arg) {
        return new byte[0];
    }

    @SuppressWarnings("unused")
    private static boolean hasVibrator() {
        Context ctx = getContext();
        if (ctx == null) return false;
        Vibrator vib = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
        return vib != null && vib.hasVibrator();
    }

    @SuppressWarnings({"unused", "deprecation"})
    public static void vibrate(int duration) {
        Context ctx = getContext();
        if (ctx == null) return;
        Vibrator vib = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
        if (vib == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            vib.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE));
        }
        else {
            vib.vibrate(duration);
        }
    }
}
