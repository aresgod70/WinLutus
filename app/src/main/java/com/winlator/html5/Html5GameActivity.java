package com.winlator.html5;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.PreferenceManager;

import com.winlator.R;
import com.winlator.contentdialog.ContentDialog;
import com.winlator.core.AppUtils;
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
    private WebView webView;
    private Html5Game game;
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

        webView = new WebView(this);
        webView.setBackgroundColor(0xff000000);
        setContentView(webView);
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

        final Html5GameServer server = new Html5GameServer(this, game, this::log);
        webView.addJavascriptInterface(new Html5FileBridge(this, game), "WinlatorFS");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return server.handle(request);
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

        webView.loadUrl(server.getEntryUrl());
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
