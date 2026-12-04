package com.winlator.krkr2;

import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.RelativeLayout;
import android.widget.TextView;

import androidx.preference.PreferenceManager;

import com.winlator.R;
import com.winlator.core.AppUtils;
import com.winlator.core.UnitUtils;
import com.winlator.inputcontrols.ControlsProfile;
import com.winlator.inputcontrols.InputControlsManager;
import com.winlator.mkxp.MkxpRtpManager;
import com.winlator.widget.InputControlsView;
import com.winlator.widget.LogView;

import org.libsdl3.app.SDLActivity;
import org.libsdl3.app.SDLSurface;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;

/**
 * Runs a KiriKiri2 / KiriKiriZ visual novel natively via 2468785842/krkr2 (SDL3 + OpenGL ES).
 * Lives in its own isolated process (":krkr2") so process-global TJS/TVP state is cleanly
 * torn down on exit.
 */
public class KrkrGameActivity extends SDLActivity {
    public static final String EXTRA_GAME_ID = "game_id";
    private static final String TAG = "WinlatorKrkr2";

    private static final int DIALOG_MESSAGE = 0;
    private static final int DIALOG_TEXT = 1;
    private static final int DIALOG_MENU = 2;
    private static final int DIALOG_OPEN = 3;
    private static final int DIALOG_SAVE = 4;

    private static final int MENU_CONTROLS = 1;
    private static final int MENU_CONTROLS_PROFILE = 2;
    private static final int MENU_TOUCH_INPUT = 3;
    private static final int MENU_VIRTUAL_MOUSE = 4;
    private static final int MENU_SHOW_FPS = 5;
    private static final int MENU_FORCE_FONT = 6;
    private static final int MENU_EXIT = 7;

    private KrkrGame game;
    private String[] launchArgs = new String[0];
    private InputControlsView inputControlsView;
    private InputControlsManager inputControlsManager;
    private KrkrCursorView cursorView;
    private KrkrGameInput gameInput;
    private PrintStream logStream;
    private Process logcatProcess;
    private Thread logcatThread;

    private DialogSession activeDialog;
    private boolean resumed;

    private static final class DialogSession {
        final CountDownLatch dismissed = new CountDownLatch(1);
        String[] result;
        AlertDialog dialog;
    }

    private static native boolean requestGameClose();

    public static void start(Context context, KrkrGame game) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            AppUtils.showToast(context, R.string.krkr_requires_android_9);
            return;
        }
        Intent intent = new Intent(context, KrkrGameActivity.class);
        intent.putExtra(EXTRA_GAME_ID, game.id);
        if (killStaleKrkrProcess(context)) {
            new Handler(Looper.getMainLooper()).postDelayed(() -> context.startActivity(intent), 120);
        }
        else {
            context.startActivity(intent);
        }
    }

    /** Ensure no lingering/deadlocked :krkr2 process from a previous session blocks a fresh launch. */
    private static boolean killStaleKrkrProcess(Context context) {
        boolean killed = false;
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            if (procs == null) return false;
            String targetName = context.getPackageName() + ":krkr2";
            int myPid = android.os.Process.myPid();
            for (ActivityManager.RunningAppProcessInfo proc : procs) {
                if (targetName.equals(proc.processName) && proc.pid != myPid) {
                    android.os.Process.killProcess(proc.pid);
                    killed = true;
                }
            }
        }
        catch (Exception ignored) {}
        return killed;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        openLog();

        String gameId = getIntent().getStringExtra(EXTRA_GAME_ID);
        game = gameId != null ? KrkrGame.findById(this, gameId) : null;
        if (game == null || !game.exists()) {
            log("ERROR: KiriKiri2 game not found (id=" + gameId + ", dir=" + (game != null ? game.gameDir : null) + ")");
            super.onCreate(savedInstanceState);
            AppUtils.showToast(this, R.string.html5_game_not_found);
            finish();
            android.os.Process.killProcess(android.os.Process.myPid());
            return;
        }

        // Auto-repair stale entry (e.g. sound.xp3 picked before XP3 index scanning, or a partial
        // data/ folder picked when a primary data.xp3 with startup.tjs exists in the game root).
        File launchTarget = game.getLaunchTarget();
        boolean manualExists = game.manualEntry && launchTarget != null && launchTarget.exists();
        if (!manualExists && !KrkrGameScanner.isValidLaunchTarget(launchTarget)) {
            KrkrGameScanner.Candidate repaired = KrkrGameScanner.detect(game.gameDir, null);
            if (repaired != null) {
                log("Auto-repaired launch target: " + game.entry + " -> " + repaired.entry);
                game.entry = repaired.entry != null ? repaired.entry : "";
                game.manualEntry = false;
                game.save(this);
            }
        }
        else if (!game.manualEntry && launchTarget != null && launchTarget.isDirectory() &&
                 !launchTarget.equals(game.gameDir)) {
            File primaryXp3 = KrkrGameScanner.pickPrimaryXp3(game.gameDir);
            if (primaryXp3 != null) {
                log("Auto-upgraded launch target: " + game.entry + " -> " + primaryXp3.getName());
                game.entry = primaryXp3.getName();
                game.save(this);
            }
        }

        launchArgs = buildLaunchArguments(game);
        log("krkr2 runtime: " + game.name + " args=" + Arrays.toString(launchArgs));

        if ("portrait".equals(game.orientation)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        }
        else if ("landscape".equals(game.orientation)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        super.onCreate(savedInstanceState);

        if (mLayout == null || mSurface == null) {
            log("ERROR: SDL3 initialization failed (mBrokenLibraries=" + SDLActivity.mBrokenLibraries + ")");
            return;
        }

        cursorView = new KrkrCursorView(this);
        mLayout.addView(cursorView, new RelativeLayout.LayoutParams(
            RelativeLayout.LayoutParams.MATCH_PARENT,
            RelativeLayout.LayoutParams.MATCH_PARENT
        ));

        inputControlsManager = new InputControlsManager(this);
        inputControlsView = new InputControlsView(this);
        inputControlsView.setOverlayOpacity(
            PreferenceManager.getDefaultSharedPreferences(this).getFloat("overlay_opacity", InputControlsView.DEFAULT_OVERLAY_OPACITY)
        );
        gameInput = new KrkrGameInput(mSurface, cursorView);
        gameInput.setTouchInputEnabled(game.touchInput);
        gameInput.setVirtualMouseEnabled(game.virtualMouse);
        inputControlsView.setInputTarget(gameInput);
        mSurface.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (gameInput != null) gameInput.onSurfaceResized(right - left, bottom - top);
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

    private String[] buildLaunchArguments(KrkrGame g) {
        ArrayList<String> args = new ArrayList<>();
        File target = g.getLaunchTarget();
        args.add("--game");
        args.add(target.getAbsolutePath());
        args.add("--set");
        args.add("user_language=en_us");

        File cjkFont = MkxpRtpManager.findPrimarySystemCjkFontFile();
        if (cjkFont != null && cjkFont.isFile()) {
            args.add("--set");
            args.add("default_font=" + cjkFont.getAbsolutePath());
        }
        if (g.forceDefaultFont) {
            args.add("--set");
            args.add("force_default_font=1");
        }
        if (g.showFps) {
            args.add("--set");
            args.add("showfps=1");
        }
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        if (prefs.getBoolean("save_logs_to_file", false)) {
            args.add("--set");
            args.add("outputlog=1");
        }
        return args.toArray(new String[0]);
    }

    @Override
    protected String[] getLibraries() {
        // SDL 3.4.8 is statically linked inside libkrkr2.so.
        return new String[]{"krkr2"};
    }

    @Override
    protected void main() {
        super.main();
        exitGame();
    }

    /** Called by platforms/android/cpp/main.cpp via JNI to fetch UTF-16 launch tokens cleanly. */
    @SuppressWarnings("unused")
    public String[] launchArguments() {
        return launchArgs != null ? launchArgs : new String[0];
    }

    @Override
    protected SDLSurface createSDLSurface(Context context) {
        return new SDLSurface(context) {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (game != null && !game.touchInput) return true;
                if (KrkrGameInput.isMouseEvent(event)) return super.onTouch(v, event);
                if (gameInput != null) {
                    gameInput.onTouch(event);
                    return true;
                }
                return super.onTouch(v, event);
            }
        };
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (activeDialog != null) {
            completeDialog(activeDialog, -1, "");
        }
        super.onPause();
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
        menu.add(0, MENU_VIRTUAL_MOUSE, 0, R.string.krkr_virtual_mouse).setCheckable(true).setChecked(game.virtualMouse);
        menu.add(0, MENU_SHOW_FPS, 0, R.string.krkr_show_fps).setCheckable(true).setChecked(game.showFps);
        menu.add(0, MENU_FORCE_FONT, 0, R.string.krkr_force_default_font).setCheckable(true).setChecked(game.forceDefaultFont);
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
                    if (gameInput != null) gameInput.setTouchInputEnabled(game.touchInput);
                    AppUtils.showToast(this, game.touchInput ? R.string.html5_touch_input_on : R.string.html5_touch_input_off);
                    break;
                case MENU_VIRTUAL_MOUSE:
                    game.virtualMouse = !game.virtualMouse;
                    game.save(this);
                    if (gameInput != null) gameInput.setVirtualMouseEnabled(game.virtualMouse);
                    AppUtils.showToast(this, game.virtualMouse ? R.string.krkr_virtual_mouse_on : R.string.krkr_virtual_mouse_off);
                    break;
                case MENU_SHOW_FPS:
                    game.showFps = !game.showFps;
                    game.save(this);
                    AppUtils.showToast(this, R.string.mkxp_restart_required);
                    break;
                case MENU_FORCE_FONT:
                    game.forceDefaultFont = !game.forceDefaultFont;
                    game.save(this);
                    AppUtils.showToast(this, R.string.mkxp_restart_required);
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
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && !event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setMessage(R.string.html5_exit_game)
                    .setPositiveButton(android.R.string.ok, (d, w) -> exitGame())
                    .setNegativeButton(android.R.string.cancel, (d, w) -> hideSystemUI())
                    .setOnCancelListener((d) -> hideSystemUI())
                    .show();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void exitGame() {
        closeLog();
        finish();
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    /**
     * Called synchronously on SDL3's native thread by NativeHost.cpp for engine alerts,
     * text prompts, popup menus, and file open/save dialogs.
     */
    @SuppressWarnings("unused")
    public String[] showEngineDialog(int mode, String title, String text, String initial, String[] buttons) {
        log("EngineDialog mode=" + mode + " title=" + title + " text=" + text);
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return null;
        }
        final DialogSession session = new DialogSession();
        runOnUiThread(() -> {
            if (!resumed || isFinishing() || isDestroyed() || activeDialog != null) {
                completeDialog(session, -1, "");
                return;
            }
            activeDialog = session;
            try {
                if (mode == DIALOG_OPEN || mode == DIALOG_SAVE) {
                    File named = (initial != null && !initial.isEmpty()) ? new File(initial) : null;
                    File folder = (named != null && named.isAbsolute()) ? named.getParentFile()
                        : ((text != null && !text.isEmpty()) ? new File(text) : game.gameDir);
                    if (folder == null || !folder.isDirectory()) folder = game.gameDir;
                    showFileDialog(session, title, folder, named != null ? named.getName() : "", mode == DIALOG_SAVE);
                }
                else {
                    showPromptDialog(session, mode, title, text, initial, buttons);
                }
            }
            catch (RuntimeException e) {
                Log.e(TAG, "Failed to show engine dialog", e);
                completeDialog(session, -1, "");
            }
        });

        try {
            session.dismissed.await();
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return session.result;
    }

    private void showPromptDialog(DialogSession session, int mode, String title, String text, String initial, String[] buttons) {
        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title != null && !title.isEmpty() ? title : "KiriKiri2")
            .setCancelable(true);

        if (mode == DIALOG_MENU && buttons != null && buttons.length > 0) {
            builder.setItems(buttons, (d, which) -> completeDialog(session, which, ""));
            builder.setNegativeButton(android.R.string.cancel, (d, w) -> completeDialog(session, -1, ""));
            showTrackedDialog(session, builder);
            return;
        }

        final EditText inputField;
        if (mode == DIALOG_TEXT) {
            int pad = (int) UnitUtils.dpToPx(16);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(pad, pad / 2, pad, 0);
            if (text != null && !text.isEmpty()) {
                TextView msg = new TextView(this);
                msg.setText(text);
                msg.setTextColor(0xFFFAFAFA);
                box.addView(msg);
            }
            inputField = new EditText(this);
            inputField.setSingleLine(true);
            inputField.setText(initial != null ? initial : "");
            inputField.setTextColor(0xFFFAFAFA);
            box.addView(inputField);
            builder.setView(box);
        }
        else {
            inputField = null;
            if (text != null && !text.isEmpty()) builder.setMessage(text);
        }

        String[] labels = (buttons != null && buttons.length > 0) ? buttons : new String[]{getString(android.R.string.ok)};
        if (labels.length >= 1) {
            builder.setPositiveButton(labels[0], (d, w) -> completeDialog(session, 0, inputField != null ? inputField.getText().toString() : ""));
        }
        if (labels.length >= 2) {
            builder.setNegativeButton(labels[1], (d, w) -> completeDialog(session, 1, inputField != null ? inputField.getText().toString() : ""));
        }
        if (labels.length >= 3) {
            builder.setNeutralButton(labels[2], (d, w) -> completeDialog(session, 2, inputField != null ? inputField.getText().toString() : ""));
        }
        showTrackedDialog(session, builder);
    }

    private void showFileDialog(DialogSession session, String title, File folder, String initialName, boolean save) {
        ArrayList<File> entries = new ArrayList<>();
        ArrayList<String> labels = new ArrayList<>();
        File parent = folder.getParentFile();
        if (parent != null && parent.canRead()) {
            entries.add(parent);
            labels.add(".. (Parent)");
        }
        File[] files = folder.listFiles();
        if (files != null) {
            Arrays.sort(files, Comparator.comparing(File::isFile).thenComparing(File::getName, String.CASE_INSENSITIVE_ORDER));
            for (File f : files) {
                entries.add(f);
                labels.add(f.isDirectory() ? f.getName() + "/" : f.getName());
            }
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title != null && !title.isEmpty() ? title : folder.getName())
            .setNegativeButton(android.R.string.cancel, (d, w) -> completeDialog(session, -1, ""));

        final EditText nameInput;
        if (save) {
            nameInput = new EditText(this);
            nameInput.setSingleLine(true);
            nameInput.setText(initialName != null ? initialName : "");
            nameInput.setTextColor(0xFFFAFAFA);
            builder.setView(nameInput);
            builder.setPositiveButton(android.R.string.ok, (d, w) -> {
                String val = nameInput.getText().toString().trim();
                if (!val.isEmpty() && !val.contains("/") && !val.equals(".") && !val.equals("..")) {
                    completeDialog(session, 0, new File(folder, val).getAbsolutePath());
                }
                else {
                    completeDialog(session, -1, "");
                }
            });
        }
        else {
            nameInput = null;
        }

        builder.setItems(labels.toArray(new String[0]), (d, which) -> {
            File chosen = entries.get(which);
            if (chosen.isDirectory()) {
                if (session.dialog != null) {
                    session.dialog.setOnDismissListener(null);
                    session.dialog.dismiss();
                }
                showFileDialog(session, title, chosen, nameInput != null ? nameInput.getText().toString() : initialName, save);
            }
            else {
                completeDialog(session, 0, chosen.getAbsolutePath());
            }
        });
        showTrackedDialog(session, builder);
    }

    private void showTrackedDialog(DialogSession session, AlertDialog.Builder builder) {
        AlertDialog dialog = builder.create();
        dialog.setOnDismissListener(d -> {
            if (session.result == null) completeDialog(session, -1, "");
            hideSystemUI();
        });
        session.dialog = dialog;
        dialog.show();
    }

    private void completeDialog(DialogSession session, int button, String value) {
        if (session.result == null) {
            session.result = new String[]{String.valueOf(button), value != null ? value : ""};
        }
        if (activeDialog == session) activeDialog = null;
        if (session.dialog != null) {
            AlertDialog d = session.dialog;
            session.dialog = null;
            runOnUiThread(() -> {
                try {
                    d.setOnDismissListener(null);
                    if (d.isShowing()) d.dismiss();
                }
                catch (Exception ignored) {}
            });
        }
        session.dismissed.countDown();
    }

    @Override
    protected void onDestroy() {
        if (activeDialog != null) completeDialog(activeDialog, -1, "");
        if (gameInput != null) {
            gameInput.destroy();
            gameInput = null;
        }
        closeLog();
        android.os.Process.killProcess(android.os.Process.myPid());
        super.onDestroy();
    }

    private void openLog() {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        if (!prefs.getBoolean("save_logs_to_file", false)) return;
        try {
            String path = prefs.getString("log_file", LogView.getLogFile().getPath());
            if (path == null || path.trim().isEmpty()) path = LogView.getLogFile().getPath();
            File logFile = new File(path);
            logStream = new PrintStream(new FileOutputStream(logFile), true, "UTF-8");
            startLogcatCapture();
        }
        catch (Exception e) {
            logStream = null;
        }
    }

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
                        PrintStream out = logStream;
                        if (out == null) break;
                        synchronized (KrkrGameActivity.this) {
                            if (logStream != null) logStream.println(line);
                        }
                    }
                }
            }
            catch (Exception ignored) {}
        }, "KrkrLogcat");
        logcatThread.setDaemon(true);
        logcatThread.start();
    }

    private synchronized void log(String line) {
        if (logStream == null) return;
        String time = new SimpleDateFormat("HH:mm:ss", Locale.ENGLISH).format(new Date());
        logStream.println("[" + time + "]  " + line);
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
            logStream.close();
            logStream = null;
        }
    }
}
