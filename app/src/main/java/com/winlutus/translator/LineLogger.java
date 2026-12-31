package com.winlutus.translator;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Sends lines translated on the phone (source + result) to the user's own translation server, so they
 * can be fixed and used for training later. Only when the OpenAI-compatible URL points at a LAN or
 * local address (never a cloud API), in the background, and paused for a minute when the server
 * does not answer.
 *
 * Live mode reads typewriter text whenever the game pauses (after 、 or 。), so the same line arrives cut
 * off first ("「いやいや、") and whole later. Each line is held for a few seconds and dropped when a longer
 * line starting with it comes in, so only the finished line reaches the server.
 */
final class LineLogger {
    private static final long RETRY_MS = 60_000;
    private static final long HOLD_MS = 8_000;
    private static final int MAX_PENDING = 32;
    private static final int RECENT = 32;
    private static final ScheduledThreadPoolExecutor EXECUTOR = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "translator-line-log");
        t.setDaemon(true);
        return t;
    });
    static {
        EXECUTOR.setRemoveOnCancelPolicy(true);
    }

    private static final class Pending {
        final String src;
        final String apiUrl;
        final JSONObject body;
        Pending(String src, String apiUrl, JSONObject body) {
            this.src = src;
            this.apiUrl = apiUrl;
            this.body = body;
        }
    }

    private static final List<Pending> PENDING = new ArrayList<>();
    private static final ArrayDeque<String> SENT = new ArrayDeque<>();
    private static volatile long downUntil;
    private static volatile String checkedUrl;
    private static volatile String linesUrl;
    private static volatile String deviceName = Build.MODEL;

    private LineLogger() {}

    /** Reads the device's name from the Android settings, to tell a phone's lines from a tablet's. */
    static void initDeviceName(Context context) {
        String name = null;
        try {
            name = Settings.Global.getString(context.getContentResolver(), Settings.Global.DEVICE_NAME);
        }
        catch (Exception ignored) {
        }
        name = name != null ? name.trim() : "";
        String model = Build.MODEL != null ? Build.MODEL : "";
        if (name.isEmpty()) name = model;
        else if (!model.isEmpty() && !name.contains(model)) name += " (" + model + ")";
        deviceName = name;
    }

    /** The device's name for a LAN/local server, or null for any other address (it stays private). */
    static String deviceNameFor(String apiUrl) {
        String name = deviceName;
        return name != null && !name.isEmpty() && apiUrl != null && linesUrlFor(apiUrl) != null ? name : null;
    }

    static void offer(TranslatorConfig config, String backend, String src, String out, Map<String, String> names) {
        if (config == null || !config.sendLines || src == null || out == null || src.isEmpty() || out.isEmpty()) return;
        if (System.currentTimeMillis() < downUntil) return;
        final String apiUrl = config.apiUrl;
        if (apiUrl == null || apiUrl.isEmpty()) return;
        final JSONObject body = new JSONObject();
        try {
            body.put("src", src);
            body.put("out", out);
            body.put("backend", backend);
            String device = deviceNameFor(apiUrl);
            if (device != null) body.put("device", device);
            if (names != null && !names.isEmpty()) body.put("names", new JSONObject(names));
        }
        catch (Exception e) {
            return;
        }
        final Pending p = new Pending(src, apiUrl, body);
        synchronized (PENDING) {
            // A cut-off copy of a line already held or sent: nothing new.
            for (Pending q : PENDING) if (q.src.startsWith(src)) return;
            for (String q : SENT) if (q.startsWith(src)) return;
            // Earlier cut-off copies of this line: drop them.
            for (Iterator<Pending> it = PENDING.iterator(); it.hasNext(); ) {
                if (src.startsWith(it.next().src)) it.remove();
            }
            if (PENDING.size() >= MAX_PENDING) return;
            PENDING.add(p);
        }
        EXECUTOR.schedule(() -> {
            synchronized (PENDING) {
                if (!PENDING.remove(p)) return;
                SENT.addLast(p.src);
                while (SENT.size() > RECENT) SENT.removeFirst();
            }
            if (System.currentTimeMillis() >= downUntil) send(p.apiUrl, p.body);
        }, HOLD_MS, TimeUnit.MILLISECONDS);
    }

    private static void send(String apiUrl, JSONObject body) {
        HttpURLConnection conn = null;
        try {
            String url = linesUrlFor(apiUrl);
            if (url == null) return;
            byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(3000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(data);
            }
            int code = conn.getResponseCode();
            // 404: a server without the lines endpoint (or not ours); stop trying for a while.
            if (code != 200) downUntil = System.currentTimeMillis() + RETRY_MS;
        }
        catch (Exception e) {
            downUntil = System.currentTimeMillis() + RETRY_MS;
        }
        finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** ".../v1/lines" on the same server, or null when the API URL is not a LAN/local address. */
    private static synchronized String linesUrlFor(String apiUrl) {
        if (apiUrl.equals(checkedUrl)) return linesUrl;
        String result = null;
        try {
            URL u = new URL(apiUrl);
            if (isLocalHost(u.getHost())) {
                String path = u.getPath();
                int v1 = path.indexOf("/v1/");
                String prefix = v1 >= 0 ? path.substring(0, v1) : "";
                result = new URL(u.getProtocol(), u.getHost(), u.getPort(), prefix + "/v1/lines").toString();
            }
        }
        catch (Exception ignored) {
        }
        linesUrl = result;
        checkedUrl = apiUrl;
        return result;
    }

    private static boolean isLocalHost(String host) throws Exception {
        if (host == null || host.isEmpty()) return false;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        if (h.equals("localhost") || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home.arpa")) return true;
        // Only literal addresses: no DNS lookup for names like api.openai.com.
        if (!h.matches("[0-9.]+") && !h.contains(":")) return false;
        InetAddress a = InetAddress.getByName(h);
        return a.isSiteLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress();
    }
}
