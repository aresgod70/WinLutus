package com.winlator.krkr2;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.SparseArray;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.RelativeLayout;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Flash movies opened by a KiriKiri VideoOverlay (krflash.dll on Windows), played by the
 * bundled Ruffle in a WebView placed over the game at the overlay rectangle.
 * The engine side is FlashOverlay.cpp in libkrkr2, which calls the flash* methods of
 * KrkrGameActivity on the engine thread; the movie's fscommand() calls go back to it
 * through {@link #fsCommand}.
 */
final class KrkrFlashOverlay {
    private static final String TAG = "KrkrFlash";
    private static final String HOST = "krkr2-flash.local";
    private static final String MOVIE_PATH = "/movie.swf";
    private static final String RUFFLE_PREFIX = "/ruffle/";

    /** Posts the command to the engine thread, which fires VideoOverlay.onCallbackCommand. */
    static native void fsCommand(int id, String command, String argument);

    private static boolean dataDirectorySet;

    private final Context context;
    private final ViewGroup layout;
    private final View surface;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicInteger nextId = new AtomicInteger(1);
    /* only touched on the UI thread */
    private final SparseArray<Movie> movies = new SparseArray<>();

    private static final class Movie {
        final int id;
        final byte[] swf;
        final String parameters;
        int left, top, right, bottom;
        boolean visible;
        volatile boolean playing;
        WebView view;

        Movie(int id, byte[] swf, String parameters) {
            this.id = id;
            this.swf = swf;
            this.parameters = parameters;
        }
    }

    KrkrFlashOverlay(Context context, ViewGroup layout, View surface) {
        this.context = context;
        this.layout = layout;
        this.surface = surface;
    }

    int create(byte[] swf, String parameters) {
        if (swf == null || swf.length == 0) return -1;
        Movie movie = new Movie(nextId.getAndIncrement(), swf, parameters != null ? parameters : "");
        ui.post(() -> movies.put(movie.id, movie));
        Log.i(TAG, "open #" + movie.id + " (" + swf.length + " bytes) ?" + movie.parameters);
        return movie.id;
    }

    void setRect(int id, int left, int top, int right, int bottom) {
        ui.post(() -> {
            Movie movie = movies.get(id);
            if (movie == null) return;
            movie.left = left;
            movie.top = top;
            movie.right = right;
            movie.bottom = bottom;
            Log.i(TAG, "rect #" + id + " " + left + "," + top + "-" + right + "," + bottom +
                " surface " + surface.getWidth() + "x" + surface.getHeight());
            applyBounds(movie);
        });
    }

    void setVisible(int id, boolean visible) {
        ui.post(() -> {
            Movie movie = movies.get(id);
            if (movie == null) return;
            movie.visible = visible;
            if (movie.view != null) movie.view.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (!visible) surface.requestFocus();
        });
    }

    void play(int id) {
        ui.post(() -> {
            Movie movie = movies.get(id);
            if (movie == null) return;
            movie.playing = true;
            if (movie.view == null) createView(movie);
            else movie.view.evaluateJavascript("window.krkrResume&&krkrResume()", null);
        });
    }

    void pause(int id) {
        ui.post(() -> {
            Movie movie = movies.get(id);
            if (movie == null) return;
            movie.playing = false;
            if (movie.view != null) movie.view.evaluateJavascript("window.krkrPause&&krkrPause()", null);
        });
    }

    /** Starts the movie over, like loading it again into the Flash control. */
    void rewind(int id) {
        ui.post(() -> {
            Movie movie = movies.get(id);
            if (movie != null && movie.view != null) movie.view.reload();
        });
    }

    void destroy(int id) {
        ui.post(() -> {
            Movie movie = movies.get(id);
            if (movie == null) return;
            movies.remove(id);
            destroyView(movie);
        });
    }

    void destroyAll() {
        for (int i = 0; i < movies.size(); i++) destroyView(movies.valueAt(i));
        movies.clear();
    }

    private void destroyView(Movie movie) {
        if (movie.view == null) return;
        WebView view = movie.view;
        movie.view = null;
        layout.removeView(view);
        view.destroy();
        surface.requestFocus();
    }

    private void applyBounds(Movie movie) {
        if (movie.view == null) return;
        RelativeLayout.LayoutParams params = new RelativeLayout.LayoutParams(
            Math.max(1, movie.right - movie.left), Math.max(1, movie.bottom - movie.top));
        params.leftMargin = surface.getLeft() + movie.left;
        params.topMargin = surface.getTop() + movie.top;
        movie.view.setLayoutParams(params);
    }

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    private void createView(Movie movie) {
        if (!dataDirectorySet) {
            dataDirectorySet = true;
            // this process must not share the WebView data directory with the others
            try {
                WebView.setDataDirectorySuffix("krkr2");
            }
            catch (RuntimeException e) {
                Log.w(TAG, "WebView data directory: " + e);
            }
        }

        WebView view = new WebView(context);
        view.setBackgroundColor(Color.BLACK);
        WebSettings settings = view.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        view.addJavascriptInterface(new Bridge(movie), "krkrFlash");
        view.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
                return serve(movie, request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                // a movie's getURL() to a web page must not replace the player
                return !HOST.equals(request.getUrl().getHost());
            }
        });
        view.setVisibility(movie.visible ? View.VISIBLE : View.GONE);
        movie.view = view;

        // above the game surface, below the cursor and the on-screen controls
        int index = layout.indexOfChild(surface);
        layout.addView(view, index >= 0 ? index + 1 : layout.getChildCount());
        applyBounds(movie);
        view.loadUrl("https://" + HOST + "/");
    }

    private final class Bridge {
        private final Movie movie;

        Bridge(Movie movie) {
            this.movie = movie;
        }

        @JavascriptInterface
        public void fsCommand(String command, String argument) {
            Log.i(TAG, "fscommand #" + movie.id + " " + command + " " + argument);
            KrkrFlashOverlay.fsCommand(movie.id, command != null ? command : "", argument != null ? argument : "");
        }

        @JavascriptInterface
        public boolean isPlaying() {
            return movie.playing;
        }
    }

    private WebResourceResponse serve(Movie movie, Uri url) {
        if (!HOST.equals(url.getHost())) return null;
        String path = url.getPath();
        if (path == null || path.isEmpty() || path.equals("/")) {
            return response("text/html", "UTF-8", playerPage(movie).getBytes(StandardCharsets.UTF_8));
        }
        if (path.equals(MOVIE_PATH)) {
            return response("application/x-shockwave-flash", null, movie.swf);
        }
        if (path.startsWith(RUFFLE_PREFIX)) {
            String name = path.substring(RUFFLE_PREFIX.length());
            if (!name.isEmpty() && !name.contains("/") && !name.contains("..")) {
                try {
                    String type = name.endsWith(".wasm") ? "application/wasm" :
                        name.endsWith(".js") ? "text/javascript" : "application/octet-stream";
                    return new WebResourceResponse(type, type.startsWith("text/") ? "UTF-8" : null, 200, "OK",
                        headers(), context.getAssets().open("ruffle/" + name));
                }
                catch (IOException ignored) {}
            }
        }
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", headers(),
            new ByteArrayInputStream(new byte[0]));
    }

    private static WebResourceResponse response(String type, String encoding, byte[] data) {
        return new WebResourceResponse(type, encoding, 200, "OK", headers(), new ByteArrayInputStream(data));
    }

    private static Map<String, String> headers() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Cache-Control", "no-cache");
        return headers;
    }

    private static String playerPage(Movie movie) {
        JSONObject config = new JSONObject();
        try {
            config.put("publicPath", RUFFLE_PREFIX);
            config.put("autoplay", "on");
            config.put("unmuteOverlay", "hidden");
            config.put("splashScreen", false);
            config.put("contextMenu", "off");
            config.put("preferredRenderer", "wgpu-webgl");
            // the Flash control's default scale mode
            config.put("scale", "showAll");
            config.put("letterbox", "on");
            config.put("quality", "high");
            config.put("allowScriptAccess", true);
            config.put("wmode", "opaque");
            config.put("deviceFontRenderer", "canvas");
        }
        catch (Exception ignored) {}

        return "<!DOCTYPE html><html><head><meta charset=\"UTF-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no\">" +
            "<style>html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:#000;touch-action:none;}" +
            "ruffle-player{display:block;width:100%;height:100%;}</style>" +
            "<script>window.RufflePlayer=window.RufflePlayer||{};window.RufflePlayer.config=" + config + ";</script>" +
            "<script src=\"" + RUFFLE_PREFIX + "ruffle.js\"></script>" +
            "</head><body><script>(function(){" +
            "var player=null;" +
            "function api(){try{return player&&player.ruffle();}catch(e){return null;}}" +
            "window.krkrPause=function(){var r=api();if(r)r.suspend();};" +
            "window.krkrResume=function(){var r=api();if(r)r.resume();};" +
            "document.addEventListener('contextmenu',function(e){e.preventDefault();});" +
            "window.addEventListener('load',function(){" +
            "var ruffle=window.RufflePlayer&&window.RufflePlayer.newest();" +
            "if(!ruffle){console.error('Ruffle failed to initialize');return;}" +
            "player=ruffle.createPlayer();" +
            "player.style.width='100%';player.style.height='100%';" +
            "document.body.appendChild(player);" +
            "api().addFSCommandHandler(function(c,a){krkrFlash.fsCommand(String(c),a==null?'':String(a));});" +
            "player.addEventListener('pointerdown',function(){try{player.focus();}catch(e){}});" +
            "player.load({url:" + JSONObject.quote(MOVIE_PATH) + ",parameters:" + JSONObject.quote(movie.parameters) + "})" +
            ".then(function(){if(!krkrFlash.isPlaying())krkrPause();try{player.focus();}catch(e){}}," +
            "function(err){console.error('Ruffle load error:',err);});" +
            "});})();</script></body></html>";
    }
}
