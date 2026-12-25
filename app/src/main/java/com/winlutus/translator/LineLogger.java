package com.winlutus.translator;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Sends lines translated on the phone (source + result) to the user's own translation server, so they
 * can be fixed and used for training later. Only when the OpenAI-compatible URL points at a LAN or
 * local address (never a cloud API), in the background, and paused for a minute when the server
 * does not answer.
 */
final class LineLogger {
    private static final long RETRY_MS = 60_000;
    private static final ThreadPoolExecutor EXECUTOR = new ThreadPoolExecutor(
        1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), r -> {
            Thread t = new Thread(r, "translator-line-log");
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.DiscardPolicy());
    private static volatile long downUntil;
    private static volatile String checkedUrl;
    private static volatile String linesUrl;

    private LineLogger() {}

    static void offer(TranslatorConfig config, String backend, String src, String out, Map<String, String> names) {
        if (config == null || src == null || out == null || src.isEmpty() || out.isEmpty()) return;
        if (System.currentTimeMillis() < downUntil) return;
        final String apiUrl = config.apiUrl;
        if (apiUrl == null || apiUrl.isEmpty()) return;
        final JSONObject body = new JSONObject();
        try {
            body.put("src", src);
            body.put("out", out);
            body.put("backend", backend);
            if (names != null && !names.isEmpty()) body.put("names", new JSONObject(names));
        }
        catch (Exception e) {
            return;
        }
        EXECUTOR.execute(() -> send(apiUrl, body));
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
    private static String linesUrlFor(String apiUrl) {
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
