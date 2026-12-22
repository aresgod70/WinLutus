package com.winlator.html5;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.PreferenceManager;

import com.winlator.R;
import com.winlator.contentdialog.ContentDialog;
import com.winlator.core.AppUtils;
import com.winlator.krkr2.KrkrCursorView;
import com.winlator.runtime.controls.ControlsOverlay;
import com.winlator.widget.LogView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Runs an HTML5 game (RPG Maker MV/MZ, NW.js) in a WebView, without Wine.
 * The game's folder is served at https://<id>.game.winlator/ and our shim
 * (assets/html5/shim.js) gives it the NW.js pieces it expects.
 */
public class Html5GameActivity extends AppCompatActivity {
    public static final String EXTRA_GAME_ID = "game_id";
    /* profile used the first time a game starts: Keyboard */
    private static final int DEFAULT_PROFILE_ID = 103;
    private ControlsOverlay controlsOverlay;
    private Html5VirtualMouse virtualMouse;
    private Html5GameInput gameInput;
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

        applyOrientation();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout rootView = new FrameLayout(this);
        rootView.setBackgroundColor(0xff000000);
        setContentView(rootView);

        webView = new WebView(this);
        webView.setBackgroundColor(0xff000000);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }
        rootView.addView(webView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        gameInput = new Html5GameInput(webView, game.engine == Html5Engine.TYRANOSCRIPT);
        KrkrCursorView cursorView = new KrkrCursorView(this);
        rootView.addView(cursorView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        virtualMouse = new Html5VirtualMouse(webView, cursorView);
        webView.post(this::applyVirtualMouse);
        // touches that miss the on-screen controls reach the WebView; with touch input off the game gets none.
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
        controlsOverlay = ControlsOverlay.attach(this, gameInput, createControlsOptions());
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
        Html5FileBridge fileBridge = new Html5FileBridge(this, game);
        fileBridge.setUnpacker(server::extractEntry);
        webView.addJavascriptInterface(fileBridge, "WinlatorFS");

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

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && request != null && error != null) {
                    log("webview error: " + error.getErrorCode() + " " + error.getDescription() + " (" + request.getUrl() + ")");
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                boolean didCrash = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail != null && detail.didCrash();
                int priority = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail != null ? detail.rendererPriorityAtExit() : -1;
                log("WebView renderer gone: didCrash=" + didCrash + " priority=" + priority);
                if (webView != null) {
                    ViewGroup parent = (ViewGroup) webView.getParent();
                    if (parent != null) parent.removeView(webView);
                    webView.destroy();
                    webView = null;
                }
                AppUtils.showToast(Html5GameActivity.this,
                    didCrash ? "WebView renderer crashed (check logs.txt)" : "WebView closed due to low memory");
                finish();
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

            // alert/confirm/prompt: WebView's own dialogs can show dark text on a dark background
            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                showJsDialog(message, false, null, result);
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                showJsDialog(message, true, null, result);
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, JsPromptResult result) {
                showJsDialog(message, true, defaultValue != null ? defaultValue : "", result);
                return true;
            }

            // WebView draws a grey play icon on a <video> until its first frame is ready
            @Override
            public Bitmap getDefaultVideoPoster() {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            }
        });

        entryUrl = server.getEntryUrl();
        webView.loadUrl(entryUrl);
        webView.requestFocus();
    }

    /* the same side buttons, editor, keyboard and menu as the Ren'Py and Godot runtimes,
     * plus this runtime's own menu entries */
    private ControlsOverlay.Options createControlsOptions() {
        ControlsOverlay.Options options = new ControlsOverlay.Options();
        options.gameKey = game.id;
        options.translatorGamePath = game.gameDir != null ? game.gameDir.getAbsolutePath() : game.name;
        options.defaultProfileId = DEFAULT_PROFILE_ID;
        options.startHidden = !game.showControls;
        options.onExit = this::finish;
        options.menuItemsTitle = game.engine.title;
        options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.html5_touch_input), () -> game.touchInput, () -> {
            game.touchInput = !game.touchInput;
            game.save(this);
            AppUtils.showToast(this, game.touchInput ? R.string.html5_touch_input_on : R.string.html5_touch_input_off);
        }));
        options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.krkr_virtual_mouse), () -> game.virtualMouse, () -> {
            game.virtualMouse = !game.virtualMouse;
            game.save(this);
            applyVirtualMouse();
            AppUtils.showToast(this, game.virtualMouse ? R.string.krkr_virtual_mouse_on : R.string.krkr_virtual_mouse_off);
        }));
        options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.html5_fullscreen), () -> game.stretch, () -> {
            game.stretch = !game.stretch;
            game.save(this);
            applyStretch();
        }));
        if (game.engine == Html5Engine.RPGMAKER_MV || game.engine == Html5Engine.FLASH) {
            options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.html5_webgl_renderer), () -> !"canvas".equals(game.renderer), () -> {
                game.renderer = "canvas".equals(game.renderer) ? "webgl" : "canvas";
                game.save(this);
                reload(true);
            }));
        }
        options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.html5_portrait), () -> "portrait".equals(game.orientation), () -> setOrientation("portrait")));
        options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.html5_landscape), () -> "landscape".equals(game.orientation), () -> setOrientation("landscape")));
        options.menuItems.add(new ControlsOverlay.MenuItem(getString(R.string.html5_reset), null, () -> reload(false)));
        return options;
    }

    private void setOrientation(String orientation) {
        if (orientation.equals(game.orientation)) return;
        game.orientation = orientation;
        game.save(this);
        applyOrientation();
    }

    private void applyOrientation() {
        if ("portrait".equals(game.orientation)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        }
        else if ("landscape".equals(game.orientation)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        }
        else {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        }
    }

    private void reload(boolean newEntryUrl) {
        if (server == null || webView == null) return;
        if (newEntryUrl) entryUrl = server.getEntryUrl();
        if (entryUrl == null) return;
        webView.stopLoading();
        webView.clearHistory();
        webView.loadUrl(entryUrl);
    }

    private void applyVirtualMouse() {
        virtualMouse.setEnabled(game.virtualMouse);
        gameInput.setVirtualMouse(game.virtualMouse ? virtualMouse : null);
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
    public boolean dispatchKeyEvent(KeyEvent event) {
        // controller buttons mapped in the controls profile (Controller buttons...)
        if (controlsOverlay != null && controlsOverlay.onKeyEvent(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (controlsOverlay != null && controlsOverlay.onGenericMotionEvent(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }

    @Override
    public void onBackPressed() {
        ContentDialog.confirm(this, R.string.html5_exit_game, this::finish);
    }

    /** called by the game itself (nw.App.quit, window.close) */
    void exitGame() {
        log("HTML5 runtime: game requested exit");
        runOnUiThread(this::finish);
    }

    @Override
    protected void onDestroy() {
        if (controlsOverlay != null) {
            controlsOverlay.release();
            controlsOverlay = null;
        }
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

    /** a page's alert, confirm or prompt (promptText != null), in a dark dialog with light text */
    private void showJsDialog(String message, boolean canCancel, String promptText, final JsResult result) {
        if (isFinishing()) {
            result.cancel();
            return;
        }
        final boolean[] answered = {false};
        android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setMessage(message);
        final android.widget.EditText input;
        if (promptText != null) {
            input = new android.widget.EditText(this);
            input.setSingleLine(true);
            input.setText(promptText);
            input.setSelection(promptText.length());
            input.setTextColor(0xffffffff);
            input.setHintTextColor(0xff9e9e9e);
            input.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xffbdbdbd));
            int pad = (int)(20 * getResources().getDisplayMetrics().density);
            FrameLayout box = new FrameLayout(this);
            box.setPadding(pad, pad / 2, pad, 0);
            box.addView(input);
            builder.setView(box);
        }
        else input = null;
        builder.setPositiveButton(android.R.string.ok, (d, w) -> {
            answered[0] = true;
            if (input != null) ((JsPromptResult)result).confirm(input.getText().toString());
            else result.confirm();
        });
        if (canCancel) {
            builder.setNegativeButton(android.R.string.cancel, (d, w) -> {
                answered[0] = true;
                result.cancel();
            });
        }
        builder.setOnDismissListener(d -> {
            if (answered[0]) return;
            // an alert closed without OK still lets the page go on
            if (canCancel) result.cancel();
            else result.confirm();
        });
        android.app.AlertDialog dialog = builder.create();
        if (input != null && dialog.getWindow() != null)
            dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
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
