package com.streamfix;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Tiny HTTP server bound to 127.0.0.1 that does two jobs:
 *
 *  1. /proxy?url=...&h={json headers}
 *     Fetches the video for the WebView player and adds the headers Cloudstream
 *     handed us (Referer, User-Agent, Cookie...). A WebView is NOT allowed to set
 *     those headers itself, which is exactly why hosts answer 403 -> "bad HTTP 2004".
 *     Also: forwards Range (seeking), adds CORS, retries flaky hosts, and rewrites
 *     HLS playlists so every segment goes through the proxy too.
 *
 *  2. /repo.json, /plugins.json, /StreamFixPlayer.cs3
 *     Serves the bundled Cloudstream extension so Cloudstream can install it
 *     straight from the phone (no public repo needed).
 */
public final class LocalServer {

    private static final String TAG = "StreamFixServer";
    public static final int PREFERRED_PORT = 41641;
    private static final String CS3_ASSET = "cs/StreamFixPlayer.cs3";
    private static final String DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36";

    private static LocalServer instance;

    private final Context app;
    private ServerSocket server;
    private int port = -1;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private LocalServer(Context ctx) {
        this.app = ctx.getApplicationContext();
        if (CookieHandler.getDefault() == null) {
            CookieHandler.setDefault(new CookieManager(null, CookiePolicy.ACCEPT_ALL));
        }
    }

    public static synchronized LocalServer get(Context ctx) {
        if (instance == null) instance = new LocalServer(ctx);
        instance.ensureStarted();
        return instance;
    }

    public int getPort() { return port; }
    public String base() { return "http://127.0.0.1:" + port; }

    private synchronized void ensureStarted() {
        if (server != null && !server.isClosed()) return;
        InetAddress lo = InetAddress.getLoopbackAddress();
        try {
            server = new ServerSocket(PREFERRED_PORT, 64, lo);
        } catch (IOException e) {
            try { server = new ServerSocket(0, 64, lo); } catch (IOException e2) { Log.e(TAG, "cannot bind", e2); return; }
        }
        port = server.getLocalPort();
        Thread t = new Thread(() -> {
            while (server != null && !server.isClosed()) {
                try {
                    final Socket s = server.accept();
                    pool.execute(() -> handle(s));
                } catch (IOException ignored) { }
            }
        }, "streamfix-server");
        t.setDaemon(true);
        t.start();
        Log.i(TAG, "listening on " + port);
    }

    /* ------------------------------------------------------------------ */

    private void handle(Socket s) {
        try {
            s.setSoTimeout(60000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) { s.close(); return; }
            Map<String, String> reqHeaders = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) reqHeaders.put(line.substring(0, c).trim().toLowerCase(Locale.US), line.substring(c + 1).trim());
            }
            String[] parts = requestLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String target = parts.length > 1 ? parts[1] : "/";
            Uri u = Uri.parse("http://127.0.0.1" + target);
            String path = u.getPath() == null ? "/" : u.getPath();

            if ("OPTIONS".equals(method)) {
                writeHead(out, 204, "No Content", cors(new HashMap<>()), -1);
            } else if (path.equals("/proxy")) {
                proxy(u, method, reqHeaders, out);
            } else if (path.equals("/repo.json")) {
                sendText(out, 200, "application/json", repoJson());
            } else if (path.equals("/plugins.json")) {
                sendText(out, 200, "application/json", pluginsJson());
            } else if (path.endsWith(".cs3")) {
                byte[] b = readAsset(CS3_ASSET);
                if (b == null) sendText(out, 404, "text/plain", "extension not bundled");
                else sendBytes(out, 200, "application/octet-stream", b);
            } else if (path.equals("/ping")) {
                sendText(out, 200, "text/plain", "ok");
            } else {
                sendText(out, 404, "text/plain", "not found");
            }
            out.flush();
        } catch (Throwable t) {
            Log.w(TAG, "request failed: " + t);
        } finally {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    /* ---------------------------- proxy -------------------------------- */

    private void proxy(Uri u, String method, Map<String, String> reqHeaders, OutputStream out) throws IOException {
        String target = u.getQueryParameter("url");
        if (target == null || !(target.startsWith("http://") || target.startsWith("https://"))) {
            sendText(out, 400, "text/plain", "bad url");
            return;
        }
        Map<String, String> hdrs = new HashMap<>();
        String hJson = u.getQueryParameter("h");
        if (hJson != null) {
            try {
                JSONObject o = new JSONObject(hJson);
                Iterator<String> it = o.keys();
                while (it.hasNext()) { String k = it.next(); hdrs.put(k, o.optString(k)); }
            } catch (Exception ignored) { }
        }
        if (u.getQueryParameter("ref") != null) putIfAbsent(hdrs, "Referer", u.getQueryParameter("ref"));
        if (u.getQueryParameter("ua") != null) putIfAbsent(hdrs, "User-Agent", u.getQueryParameter("ua"));

        HttpURLConnection conn = null;
        IOException last = null;
        int code = -1;
        // Retry: flaky hosts often fail the first request, or answer 5xx under load.
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                conn = open(target, hdrs, reqHeaders.get("range"), method);
                code = conn.getResponseCode();
                if (code >= 500 && attempt < 2) { conn.disconnect(); sleep(400L * (attempt + 1)); continue; }
                // Some hosts reject our default referer; retry once without it.
                if ((code == 403 || code == 401) && attempt == 0 && !hasKey(hdrs, "Referer")) {
                    conn.disconnect();
                    hdrs.put("Referer", originOf(target) + "/");
                    continue;
                }
                break;
            } catch (IOException e) {
                last = e;
                if (conn != null) conn.disconnect();
                conn = null;
                sleep(400L * (attempt + 1));
            }
        }
        if (conn == null) {
            sendText(out, 502, "text/plain", "upstream failed: " + (last == null ? "" : last.getMessage()));
            return;
        }

        String ctype = conn.getContentType();
        String finalUrl = conn.getURL().toString();
        boolean looksHls = (ctype != null && ctype.toLowerCase(Locale.US).contains("mpegurl"))
                || finalUrl.toLowerCase(Locale.US).contains(".m3u8")
                || target.toLowerCase(Locale.US).contains(".m3u8");

        InputStream body = null;
        try { body = code >= 400 ? conn.getErrorStream() : conn.getInputStream(); } catch (IOException ignored) { }

        if (looksHls && code < 400 && body != null && !"HEAD".equals(method)) {
            byte[] raw = readBytes(body);
            String text = new String(raw, StandardCharsets.UTF_8);
            if (text.trim().startsWith("#EXTM3U")) {
                String rewritten = rewritePlaylist(text, finalUrl, hJson == null ? "" : hJson);
                sendText(out, 200, "application/vnd.apple.mpegurl", rewritten);
                conn.disconnect();
                return;
            }
            // Not really a playlist: pass through
            sendBytes(out, code, ctype == null ? "application/octet-stream" : ctype, raw);
            conn.disconnect();
            return;
        }

        Map<String, String> h = new HashMap<>();
        h.put("Content-Type", ctype == null ? "application/octet-stream" : ctype);
        h.put("Accept-Ranges", "bytes");
        String cr = conn.getHeaderField("Content-Range");
        if (cr != null) h.put("Content-Range", cr);
        long len = conn.getContentLengthLong();
        cors(h);
        writeHead(out, code, reason(code), h, len);
        if (body != null && !"HEAD".equals(method)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            try {
                while ((n = body.read(buf)) != -1) out.write(buf, 0, n);
            } catch (IOException ignored) {
                // player closed/seeked — normal
            }
        }
        try { if (body != null) body.close(); } catch (IOException ignored) { }
        conn.disconnect();
    }

    private HttpURLConnection open(String target, Map<String, String> hdrs, String range, String method) throws IOException {
        String current = target;
        for (int hop = 0; hop < 8; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setRequestMethod("HEAD".equals(method) ? "HEAD" : "GET");
            c.setRequestProperty("User-Agent", DEFAULT_UA);
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            c.setRequestProperty("Accept-Encoding", "identity");
            for (Map.Entry<String, String> e : hdrs.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                String k = e.getKey();
                if (k.equalsIgnoreCase("host") || k.equalsIgnoreCase("range") || k.equalsIgnoreCase("accept-encoding")) continue;
                c.setRequestProperty(k, e.getValue());
            }
            if (range != null) c.setRequestProperty("Range", range);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                current = new URL(new URL(current), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            return c;
        }
        throw new IOException("too many redirects");
    }

    /** Make every URI in an HLS playlist absolute and route it back through this proxy. */
    private String rewritePlaylist(String text, String baseUrl, String hJson) {
        StringBuilder sb = new StringBuilder();
        String[] lines = text.replace("\r", "").split("\n");
        for (String l : lines) {
            String line = l.trim();
            if (line.isEmpty()) { sb.append('\n'); continue; }
            if (line.startsWith("#")) {
                int i = line.indexOf("URI=\"");
                if (i >= 0) {
                    int j = line.indexOf('"', i + 5);
                    if (j > i) {
                        String uri = line.substring(i + 5, j);
                        line = line.substring(0, i + 5) + wrap(abs(baseUrl, uri), hJson) + line.substring(j);
                    }
                }
                sb.append(line).append('\n');
            } else {
                sb.append(wrap(abs(baseUrl, line), hJson)).append('\n');
            }
        }
        return sb.toString();
    }

    private String wrap(String absUrl, String hJson) {
        if (absUrl.startsWith("data:")) return absUrl;
        String s = base() + "/proxy?url=" + Uri.encode(absUrl);
        if (hJson != null && !hJson.isEmpty()) s += "&h=" + Uri.encode(hJson);
        return s;
    }

    private static String abs(String base, String rel) {
        try { return new URL(new URL(base), rel).toString(); } catch (Exception e) { return rel; }
    }

    /* ------------------------ extension repo --------------------------- */

    private String repoJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("name", "StreamFix");
            o.put("description", "Adds “Play in StreamFix” as a player inside Cloudstream");
            o.put("manifestVersion", 1);
            o.put("iconUrl", JSONObject.NULL);
            o.put("pluginLists", new JSONArray().put(base() + "/plugins.json"));
            return o.toString(2);
        } catch (Exception e) { return "{}"; }
    }

    private String pluginsJson() {
        try {
            byte[] cs3 = readAsset(CS3_ASSET);
            JSONArray arr = new JSONArray();
            if (cs3 == null) return arr.toString();
            int version = 1;
            String name = "StreamFixPlayer";
            JSONObject manifest = readManifest(cs3);
            if (manifest != null) {
                version = manifest.optInt("version", 1);
                name = manifest.optString("name", name);
            }
            JSONObject p = new JSONObject();
            p.put("url", base() + "/StreamFixPlayer.cs3");
            p.put("status", 1);
            p.put("version", version);
            p.put("apiVersion", 1);
            p.put("name", "StreamFix Player");
            p.put("internalName", name);
            p.put("authors", new JSONArray().put("StreamFix"));
            p.put("description", "Adds “Play in StreamFix” to Cloudstream. Sends the link, its headers, subtitles and backup mirrors to the StreamFix app (fixes bad HTTP 2004).");
            p.put("repositoryUrl", JSONObject.NULL);
            p.put("language", "en");
            p.put("tvTypes", new JSONArray().put("Movie").put("TvSeries").put("Anime").put("AnimeMovie").put("Cartoon").put("Documentary").put("AsianDrama").put("Others"));
            p.put("iconUrl", JSONObject.NULL);
            p.put("fileSize", cs3.length);
            p.put("fileHash", sha256(cs3));
            arr.put(p);
            return arr.toString(2);
        } catch (Exception e) { return "[]"; }
    }

    private static JSONObject readManifest(byte[] zip) {
        try (ZipInputStream z = new ZipInputStream(new java.io.ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                if ("manifest.json".equals(e.getName())) return new JSONObject(readAll(z));
            }
        } catch (Exception ignored) { }
        return null;
    }

    public boolean hasExtension() { return readAsset(CS3_ASSET) != null; }

    private byte[] readAsset(String name) {
        try (InputStream is = app.getAssets().open(name)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[16384]; int n;
            while ((n = is.read(b)) != -1) bo.write(b, 0, n);
            return bo.toByteArray();
        } catch (IOException e) { return null; }
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder("sha256-");
        for (byte x : d) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    /* ----------------------------- utils ------------------------------- */

    private static Map<String, String> cors(Map<String, String> h) {
        h.put("Access-Control-Allow-Origin", "*");
        h.put("Access-Control-Allow-Headers", "*");
        h.put("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS");
        h.put("Access-Control-Expose-Headers", "Content-Length, Content-Range, Accept-Ranges");
        h.put("Cache-Control", "no-store");
        return h;
    }

    private static void writeHead(OutputStream out, int code, String reason, Map<String, String> h, long len) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        for (Map.Entry<String, String> e : h.entrySet()) sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        if (len >= 0) sb.append("Content-Length: ").append(len).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void sendText(OutputStream out, int code, String type, String text) throws IOException {
        sendBytes(out, code, type + "; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(OutputStream out, int code, String type, byte[] b) throws IOException {
        Map<String, String> h = cors(new HashMap<>());
        h.put("Content-Type", type);
        writeHead(out, code, reason(code), h, b.length);
        out.write(b);
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 204: return "No Content";
            case 206: return "Partial Content";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 416: return "Range Not Satisfiable";
            case 502: return "Bad Gateway";
            default: return "Status";
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 16384) break;
        }
        if (c == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    private static String readAll(InputStream in) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        char[] b = new char[8192]; int n;
        while ((n = r.read(b)) != -1) sb.append(b, 0, n);
        return sb.toString();
    }

    private static byte[] readBytes(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[16384]; int n;
        while ((n = in.read(b)) != -1) bo.write(b, 0, n);
        return bo.toByteArray();
    }

    private static boolean hasKey(Map<String, String> m, String k) {
        for (String x : m.keySet()) if (x != null && x.equalsIgnoreCase(k)) return true;
        return false;
    }

    private static void putIfAbsent(Map<String, String> m, String k, String v) {
        if (v != null && !hasKey(m, k)) m.put(k, v);
    }

    private static String originOf(String url) {
        try { URL u = new URL(url); return u.getProtocol() + "://" + u.getAuthority(); } catch (Exception e) { return ""; }
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { } }
}
