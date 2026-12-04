package com.winlator.html5;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.Menu;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.PopupMenu;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.PreferenceManager;

import com.winlator.R;
import com.winlator.contentdialog.ContentDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.UnitUtils;
import com.winlator.inputcontrols.ControlsProfile;
import com.winlator.inputcontrols.InputControlsManager;
import com.winlator.widget.InputControlsView;
import com.winlator.widget.LogView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * Runs an HTML5 game (RPG Maker MV/MZ, NW.js) in a WebView, without Wine.
 * The game's folder is served at https://<id>.game.winlator/ and our shim
 * (assets/html5/shim.js) gives it the NW.js pieces it expects.
 */
public class Html5GameActivity extends AppCompatActivity {
    public static final String EXTRA_GAME_ID = "game_id";
    private static final int MENU_CONTROLS = 1;
    private static final int MENU_CONTROLS_PROFILE = 2;
    private static final int MENU_STRETCH = 3;
    private static final int MENU_EXIT = 4;
    private static final int MENU_TOUCH_INPUT = 5;
    private static final int MENU_RESET = 6;
    private static final int MENU_RENDERER = 7;
    private InputControlsView inputControlsView;
    private InputControlsManager inputControlsManager;
    private WebView webView;
    private Html5Game game;
    private Html5GameServer server;
    private String entryUrl;
    private PrintStream logStream;

    public static void start(Context context, Html5Game game) {
        Intent intent = new Intent(context, Html5GameActivity.class);
        intent.putExtra(EXTRA_GAME_ID, game.id);
        context.startActivity(intent);
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        String gameId = getIntent().getStringExtra(EXTRA_GAME_ID);
        game = gameId != null ? Html5Game.findById(this, gameId) : null;
        if (game == null || !game.exists()) {
            AppUtils.showToast(this, R.string.html5_game_not_found);
            finish();
            return;
        }

        openLog();
        log("HTML5 runtime: " + game.name + " (" + game.engine.title + ") " + new File(game.gameDir, game.entry));

        if ("portrait".equals(game.orientation)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        }
        else if ("landscape".equals(game.orientation)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout rootView = new FrameLayout(this);
        rootView.setBackgroundColor(0xff000000);
        setContentView(rootView);

        webView = new WebView(this);
        webView.setBackgroundColor(0xff000000);
        rootView.addView(webView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        inputControlsManager = new InputControlsManager(this);
        inputControlsView = new InputControlsView(this);
        inputControlsView.setOverlayOpacity(PreferenceManager.getDefaultSharedPreferences(this).getFloat("overlay_opacity", InputControlsView.DEFAULT_OVERLAY_OPACITY));
        final Html5GameInput gameInput = new Html5GameInput(webView);
        inputControlsView.setInputTarget(gameInput);
        // with touch input off the game gets no touches, from the screen or passed on by the controls.
        // Touches on the bare screen take the same way as those the controls pass on, so a
        // two-finger tap is a right click with or without the controls
        webView.setOnTouchListener((v, event) -> {
            if (!game.touchInput) return true;
            if (gameInput.isSending()) return false;
            // Let physical mouse events reach WebView directly with their real button state
            // instead of rewriting them as touchscreen finger events.
            if (Html5GameInput.isMouseEvent(event)) return false;
            gameInput.onTouch(event);
            return true;
        });
        // keys from a physical keyboard or controller keep going to the game
        inputControlsView.setFocusable(false);
        inputControlsView.setFocusableInTouchMode(false);
        inputControlsView.setVisibility(View.GONE);
        rootView.addView(inputControlsView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        rootView.addView(createMenuButton());
        hideSystemUI();

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        if (game.engine == Html5Engine.TYRANOSCRIPT) {
            // TyranoScript switches to its phone mode when it sees Android:
            // taps replace clicks and miss when the finger moves. Look like
            // the Windows build, which takes plain mouse clicks.
            settings.setUserAgentString(settings.getUserAgentString()
                .replaceFirst("\\([^)]*Android[^)]*\\)", "(Windows NT 10.0; Win64; x64)")
                .replace("Version/4.0 ", "").replace(" Mobile ", " "));
        }

        server = new Html5GameServer(this, game, this::log);
        webView.addJavascriptInterface(new Html5FileBridge(this, game), "WinlatorFS");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return server.handle(request);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (game.stretch) applyStretch();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (server.isGameUrl(url)) return false;
                // links to websites open in the browser, never inside the game
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, url));
                }
                catch (Exception e) {}
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                log("console." + message.messageLevel().name().toLowerCase(Locale.ENGLISH) + ": " + message.message() +
                    " (" + message.sourceId() + ":" + message.lineNumber() + ")");
                return true;
            }
        });

        entryUrl = server.getEntryUrl();
        webView.loadUrl(entryUrl);
        webView.requestFocus();
        if (game.showControls) showControls(inputControlsManager.getProfile(game.controlsProfile));
    }

    private View createMenuButton() {
        int size = (int)UnitUtils.dpToPx(40);
        int margin = (int)UnitUtils.dpToPx(8);
        ImageView button = new ImageView(this);
        button.setImageResource(R.drawable.icon_list_item_menu_white);
        button.setBackgroundResource(R.drawable.html5_floating_button_background);
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setPadding(margin, margin, margin, margin);
        button.setAlpha(0.6f);
        button.setFocusable(false);
        button.setContentDescription(getString(R.string.menu_button));
        button.setOnClickListener(this::showGameMenu);

        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(size, size, Gravity.TOP | Gravity.END);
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
        if (game.engine == Html5Engine.RPGMAKER_MV || game.engine == Html5Engine.FLASH) {
            menu.add(0, MENU_RENDERER, 0, R.string.html5_webgl_renderer).setCheckable(true).setChecked(!"canvas".equals(game.renderer));
        }
        menu.add(0, MENU_RESET, 0, R.string.html5_reset);
        menu.add(0, MENU_EXIT, 0, R.string.exit);

        popupMenu.setOnMenuItemClickListener((item) -> {
            switch (item.getItemId()) {
                case MENU_CONTROLS:
                    if (controlsVisible) {
                        hideControls();
                    }
                    else {
                        ControlsProfile profile = inputControlsManager.getProfile(game.controlsProfile);
                        if (profile != null) {
                            showControls(profile);
                        }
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
                    applyStretch();
                    break;
                case MENU_RENDERER:
                    game.renderer = "canvas".equals(game.renderer) ? "webgl" : "canvas";
                    game.save(this);
                    if (server != null && webView != null) {
                        entryUrl = server.getEntryUrl();
                        webView.stopLoading();
                        webView.clearHistory();
                        webView.loadUrl(entryUrl);
                    }
                    break;
                case MENU_RESET:
                    if (webView != null && entryUrl != null) {
                        webView.stopLoading();
                        webView.clearHistory();
                        webView.loadUrl(entryUrl);
                    }
                    break;
                case MENU_EXIT:
                    finish();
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

        new AlertDialog.Builder(this)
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

    private void applyStretch() {
        webView.evaluateJavascript("window.__winlatorStretch&&__winlatorStretch(" + game.stretch + ")", null);
    }

    private void hideSystemUI() {
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUI();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (webView != null) {
            webView.onPause();
            webView.pauseTimers();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.resumeTimers();
            webView.onResume();
        }
    }

    @Override
    public void onBackPressed() {
        ContentDialog.confirm(this, R.string.html5_exit_game, this::finish);
    }

    /** called by the game itself (nw.App.quit, window.close) */
    void exitGame() {
        runOnUiThread(this::finish);
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.stopLoading();
            webView.destroy();
            webView = null;
        }
        if (logStream != null) {
            logStream.close();
            logStream = null;
        }
        super.onDestroy();
    }

    private void openLog() {
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(this);
        if (!preferences.getBoolean("save_logs_to_file", false)) return;
        try {
            File logFile = new File(preferences.getString("log_file", LogView.getLogFile().getPath()));
            logStream = new PrintStream(new FileOutputStream(logFile), true, "UTF-8");
        }
        catch (Exception e) {
            logStream = null;
        }
    }

    synchronized void log(String line) {
        if (logStream == null) return;
        String time = new SimpleDateFormat("HH:mm:ss", Locale.ENGLISH).format(new Date());
        logStream.println("[" + time + "]  " + line);
    }
}
