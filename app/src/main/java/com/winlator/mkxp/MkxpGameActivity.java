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
import android.view.Menu;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.RelativeLayout;

import androidx.preference.PreferenceManager;

import com.winlator.R;
import com.winlator.core.AppUtils;
import com.winlator.core.FileUtils;
import com.winlator.core.UnitUtils;
import com.winlator.inputcontrols.ControlsProfile;
import com.winlator.inputcontrols.InputControlsManager;
import com.winlator.widget.InputControlsView;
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

    private static final int MENU_CONTROLS = 1;
    private static final int MENU_CONTROLS_PROFILE = 2;
    private static final int MENU_TOUCH_INPUT = 3;
    private static final int MENU_STRETCH = 4;
    private static final int MENU_SMOOTH_SCALING = 5;
    private static final int MENU_VSYNC = 6;
    private static final int MENU_SOFT_RESET = 7;
    private static final int MENU_RESTART = 9;
    private static final int MENU_EXIT = 8;

    /** Read natively by mkxp-z src/main.cpp via JNI before reading Game.ini / mkxp.json. */
    @SuppressWarnings("unused")
    private static String GAME_PATH = "";
    private static String CONFIG_PATH = null;

    private MkxpGame game;
    private InputControlsView inputControlsView;
    private InputControlsManager inputControlsManager;
    private MkxpGameInput gameInput;
    private PrintStream logStream;
    private Process logcatProcess;
    private Thread logcatThread;

    private static native void nativeRequestQuit();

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

        GAME_PATH = game.gameDir.getAbsolutePath();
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

        inputControlsManager = new InputControlsManager(this);
        inputControlsView = new InputControlsView(this);
        inputControlsView.setOverlayOpacity(
            PreferenceManager.getDefaultSharedPreferences(this).getFloat("overlay_opacity", InputControlsView.DEFAULT_OVERLAY_OPACITY)
        );
        gameInput = new MkxpGameInput(mSurface);
        inputControlsView.setInputTarget(gameInput);

        // Route bare-screen touches through MkxpGameInput so touchInput toggle and
        // two-finger tap (Escape/Cancel) work consistently with or without on-screen controls.
        mSurface.setOnTouchListener((v, event) -> {
            if (!game.touchInput) return true;
            gameInput.onTouch(event);
            return true;
        });

        inputControlsView.setFocusable(false);
        inputControlsView.setFocusableInTouchMode(false);
        inputControlsView.setVisibility(View.GONE);
        mLayout.addView(inputControlsView, new RelativeLayout.LayoutParams(
            RelativeLayout.LayoutParams.MATCH_PARENT,
            RelativeLayout.LayoutParams.MATCH_PARENT
        ));

        mLayout.addView(createMenuButton());
        hideSystemUI();

        if (game.showControls) {
            showControls(inputControlsManager.getProfile(game.controlsProfile));
        }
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

    private View createMenuButton() {
        int size = (int) UnitUtils.dpToPx(40);
        int margin = (int) UnitUtils.dpToPx(8);
        ImageView button = new ImageView(this);
        button.setImageResource(R.drawable.icon_list_item_menu_white);
        button.setBackgroundResource(R.drawable.html5_floating_button_background);
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setPadding(margin, margin, margin, margin);
        button.setAlpha(0.6f);
        button.setFocusable(false);
        button.setContentDescription(getString(R.string.menu_button));
        button.setOnClickListener(this::showGameMenu);

        RelativeLayout.LayoutParams params = new RelativeLayout.LayoutParams(size, size);
        params.addRule(RelativeLayout.ALIGN_PARENT_TOP);
        params.addRule(RelativeLayout.ALIGN_PARENT_END);
        params.setMargins(margin, margin, margin, margin);
        button.setLayoutParams(params);
        return button;
    }

    private void showGameMenu(View anchor) {
        PopupMenu popupMenu = new PopupMenu(this, anchor);
        Menu menu = popupMenu.getMenu();
        boolean controlsVisible = inputControlsView.getVisibility() == View.VISIBLE;
        menu.add(0, MENU_CONTROLS, 0, controlsVisible ? R.string.html5_hide_gamepad : R.string.html5_show_gamepad);
        menu.add(0, MENU_CONTROLS_PROFILE, 0, R.string.html5_gamepad_profile);
        menu.add(0, MENU_TOUCH_INPUT, 0, R.string.html5_touch_input).setCheckable(true).setChecked(game.touchInput);
        menu.add(0, MENU_STRETCH, 0, R.string.html5_fullscreen).setCheckable(true).setChecked(game.stretch);
        menu.add(0, MENU_SMOOTH_SCALING, 0, R.string.mkxp_smooth_scaling).setCheckable(true).setChecked(game.smoothScaling);
        menu.add(0, MENU_VSYNC, 0, R.string.mkxp_vsync).setCheckable(true).setChecked(game.vsync);
        menu.add(0, MENU_SOFT_RESET, 0, R.string.mkxp_soft_reset);
        menu.add(0, MENU_RESTART, 0, R.string.restart);
        menu.add(0, MENU_EXIT, 0, R.string.exit);

        popupMenu.setOnMenuItemClickListener((item) -> {
            switch (item.getItemId()) {
                case MENU_CONTROLS:
                    if (controlsVisible) {
                        hideControls();
                    }
                    else {
                        ControlsProfile profile = inputControlsManager.getProfile(game.controlsProfile);
                        if (profile != null) showControls(profile);
                        else showProfileDialog();
                    }
                    break;
                case MENU_CONTROLS_PROFILE:
                    showProfileDialog();
                    break;
                case MENU_TOUCH_INPUT:
                    game.touchInput = !game.touchInput;
                    game.save(this);
                    AppUtils.showToast(this, game.touchInput ? R.string.html5_touch_input_on : R.string.html5_touch_input_off);
                    break;
                case MENU_STRETCH:
                    game.stretch = !game.stretch;
                    game.save(this);
                    AppUtils.showToast(this, R.string.mkxp_restart_required);
                    break;
                case MENU_SMOOTH_SCALING:
                    game.smoothScaling = !game.smoothScaling;
                    game.save(this);
                    AppUtils.showToast(this, R.string.mkxp_restart_required);
                    break;
                case MENU_VSYNC:
                    game.vsync = !game.vsync;
                    game.save(this);
                    AppUtils.showToast(this, R.string.mkxp_restart_required);
                    break;
                case MENU_SOFT_RESET:
                    if (gameInput != null) gameInput.sendTapKey(KeyEvent.KEYCODE_F12);
                    break;
                case MENU_RESTART:
                    restartGame();
                    break;
                case MENU_EXIT:
                    exitGame();
                    break;
            }
            return true;
        });
        popupMenu.setOnDismissListener((m) -> hideSystemUI());
        popupMenu.show();
    }

    private void showProfileDialog() {
        final ArrayList<ControlsProfile> profiles = inputControlsManager.getProfiles();
        if (profiles.isEmpty()) {
            AppUtils.showToast(this, R.string.html5_no_gamepad_profiles);
            return;
        }

        String[] names = new String[profiles.size()];
        int selected = -1;
        for (int i = 0; i < profiles.size(); i++) {
            names[i] = profiles.get(i).getName();
            if (profiles.get(i).id == game.controlsProfile) selected = i;
        }

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.html5_gamepad_profile)
            .setSingleChoiceItems(names, selected, (dialog, which) -> {
                dialog.dismiss();
                showControls(profiles.get(which));
            })
            .setOnDismissListener((d) -> hideSystemUI())
            .show();
    }

    private void showControls(ControlsProfile profile) {
        if (profile == null) return;
        inputControlsView.setProfile(profile);
        inputControlsView.setVisibility(View.VISIBLE);
        inputControlsView.invalidate();
        if (game.controlsProfile != profile.id || !game.showControls) {
            game.controlsProfile = profile.id;
            game.showControls = true;
            game.save(this);
        }
    }

    private void hideControls() {
        inputControlsView.setVisibility(View.GONE);
        inputControlsView.setProfile(null);
        game.showControls = false;
        game.save(this);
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
                    .setPositiveButton(android.R.string.ok, (d, w) -> exitGame())
                    .setNegativeButton(android.R.string.cancel, (d, w) -> hideSystemUI())
                    .setOnDismissListener((d) -> hideSystemUI())
                    .show();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void restartGame() {
        if (game != null) {
            Intent data = new Intent();
            data.putExtra(EXTRA_GAME_ID, game.id);
            setResult(RESULT_RESTART, data);
        }
        try {
            nativeRequestQuit();
        }
        catch (UnsatisfiedLinkError ignored) {}
        closeLog();
        finish();
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    private void exitGame() {
        try {
            nativeRequestQuit();
        }
        catch (UnsatisfiedLinkError ignored) {}
        try {
            SDLActivity.nativeSendQuit();
        }
        catch (UnsatisfiedLinkError ignored) {}
        finish();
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
                builder.setPositiveButton(android.R.string.ok, (d, w) -> {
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
        super.onDestroy();
        // Terminate the isolated :mkxp process cleanly so CRuby static state is never reused.
        System.exit(0);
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
