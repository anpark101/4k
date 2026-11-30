package com.streamfix;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {

    private static final String PAGE = "file:///android_asset/streamfix.html";
    private static final String[] CLOUDSTREAM_PACKAGES = {
            "com.lagradost.cloudstream3.prerelease",
            "com.lagradost.cloudstream3",
    };

    private WebView webView;
    private boolean pageReady = false;
    private boolean launchedExternally = false;
    private LocalServer server;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        server = LocalServer.get(this);

        webView = findViewById(R.id.webview);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        webView.setBackgroundColor(0xFF000000);
        webView.addJavascriptInterface(new Bridge(), "StreamFixNative");
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
            }
        });

        String payload = parseIntent(getIntent());
        if (payload != null) {
            launchedExternally = true;
            enterPlayerMode();
            webView.loadUrl(PAGE + "#" + Uri.encode(payload));
        } else {
            webView.loadUrl(PAGE);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String payload = parseIntent(intent);
        if (payload == null) return;
        launchedExternally = true;
        enterPlayerMode();
        if (pageReady) {
            webView.evaluateJavascript("window.StreamFixHandoff && window.StreamFixHandoff(" + JSONObject.quote(payload) + ")", null);
        } else {
            webView.loadUrl(PAGE + "#" + Uri.encode(payload));
        }
    }

    @Override
    public void onBackPressed() {
        webView.evaluateJavascript("(window.__sfBack ? window.__sfBack(" + launchedExternally + ") : false)", value -> {
            if (!"true".equals(value)) finish();
        });
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (webView != null) webView.evaluateJavascript("try{document.getElementById('video').pause()}catch(e){}", null);
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.loadUrl("about:blank");
            webView.destroy();
        }
        super.onDestroy();
    }

    private void enterPlayerMode() {
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        hideSystemBars();
    }

    private void exitPlayerMode() {
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
    }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    /* ------------------------------------------------------------------ */
    /*  Intent parsing: understands the StreamFix Cloudstream extension,   */
    /*  Cloudstream's generic "m3u8 player" option, and VLC/MPV/MX extras. */
    /* ------------------------------------------------------------------ */

    private String parseIntent(Intent intent) {
        if (intent == null) return null;
        try {
            JSONObject p = new JSONObject();
            JSONArray mirrors = new JSONArray();
            JSONArray subs = new JSONArray();
            String url = null;

            // 1) Rich data from the StreamFix Cloudstream extension
            String linksJson = intent.getStringExtra("streamfix_links");
            if (linksJson != null) {
                JSONArray arr = new JSONArray(linksJson);
                for (int i = 0; i < arr.length(); i++) mirrors.put(arr.getJSONObject(i));
            }
            String subsJson = intent.getStringExtra("streamfix_subs");
            if (subsJson != null) {
                JSONArray arr = new JSONArray(subsJson);
                for (int i = 0; i < arr.length(); i++) subs.put(arr.getJSONObject(i));
            }

            // 2) Intent data
            Uri data = intent.getData();
            if (data != null) {
                String scheme = data.getScheme() == null ? "" : data.getScheme().toLowerCase();
                if (scheme.equals("http") || scheme.equals("https")) {
                    url = data.toString();
                } else if (scheme.equals("content") || scheme.equals("file")) {
                    // Cloudstream "Play in m3u8 player" writes all mirrors into a temp playlist
                    String text = readUri(data);
                    if (text != null) parseMirrorPlaylist(text, mirrors);
                } else if (scheme.equals("streamfix")) {
                    String u = data.getQueryParameter("url");
                    if (u != null) url = u;
                }
            }
            if (url == null) {
                for (String k : new String[]{"url", "videoUrl", "video_url"}) {
                    String v = intent.getStringExtra(k);
                    if (v != null) { url = v; break; }
                }
            }

            // 3) Headers: Bundle (Cloudstream/extension) or String[] key,value pairs (MX Player API)
            JSONObject headers = new JSONObject();
            Bundle extras = intent.getExtras();
            if (extras != null) {
                Object h = extras.get("headers");
                if (h instanceof Bundle) {
                    Bundle hb = (Bundle) h;
                    for (String k : hb.keySet()) {
                        Object v = hb.get(k);
                        if (v != null) headers.put(k, String.valueOf(v));
                    }
                } else if (h instanceof String[]) {
                    String[] a = (String[]) h;
                    for (int i = 0; i + 1 < a.length; i += 2) headers.put(a[i], a[i + 1]);
                }
            }

            if (url == null && mirrors.length() > 0) url = mirrors.getJSONObject(0).optString("url", null);
            if (url == null || url.isEmpty()) return null;

            // Make sure the main link is mirror #0 and carries the headers
            if (mirrors.length() == 0 || !url.equals(mirrors.getJSONObject(0).optString("url"))) {
                JSONObject m = new JSONObject();
                m.put("url", url);
                m.put("name", "Main");
                m.put("headers", headers);
                JSONArray re = new JSONArray().put(m);
                for (int i = 0; i < mirrors.length(); i++) {
                    if (!url.equals(mirrors.getJSONObject(i).optString("url"))) re.put(mirrors.getJSONObject(i));
                }
                mirrors = re;
            }
            if (headers.length() == 0) {
                JSONObject mh = mirrors.getJSONObject(0).optJSONObject("headers");
                if (mh != null) headers = mh;
            }

            // 4) Subtitles: MPV ("subs" Uri[]), MX ("subs" + "subs.name"), VLC ("subtitles_location")
            if (subs.length() == 0 && extras != null) {
                Object so = extras.get("subs");
                String[] names = intent.getStringArrayExtra("subs.name");
                if (so instanceof Parcelable[]) {
                    Parcelable[] arr = (Parcelable[]) so;
                    for (int i = 0; i < arr.length; i++) {
                        if (arr[i] == null) continue;
                        JSONObject sj = new JSONObject();
                        sj.put("url", arr[i].toString());
                        sj.put("name", names != null && i < names.length ? names[i] : "Subtitle " + (i + 1));
                        subs.put(sj);
                    }
                }
                String vlcSub = intent.getStringExtra("subtitles_location");
                if (vlcSub != null) subs.put(new JSONObject().put("url", vlcSub).put("name", "Subtitle"));
            }

            // 5) Title + resume position (Cloudstream sends ms)
            String title = intent.getStringExtra("title");
            if (title == null && data != null && data.getLastPathSegment() != null) title = data.getLastPathSegment();
            long posMs = -1;
            if (extras != null) {
                Object po = extras.get("position");
                if (po instanceof Long) posMs = (Long) po;
                else if (po instanceof Integer) posMs = (Integer) po;
            }

            p.put("url", url);
            p.put("title", title == null ? "" : title);
            p.put("headers", headers);
            p.put("mirrors", mirrors);
            p.put("subtitles", subs);
            if (posMs > 0) p.put("position", posMs / 1000.0);
            String id = intent.getStringExtra("streamfix_id");
            if (id != null) p.put("mediaId", "cs-" + id);
            return p.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private void parseMirrorPlaylist(String text, JSONArray mirrors) throws Exception {
        if (!text.trim().startsWith("#EXTM3U")) return;
        String[] lines = text.replace("\r", "").split("\n");
        String pendingName = null;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith("#EXTINF")) {
                int c = line.indexOf(',');
                pendingName = c >= 0 ? line.substring(c + 1).trim() : null;
            } else if (line.startsWith("http://") || line.startsWith("https://")) {
                JSONObject m = new JSONObject();
                m.put("url", line);
                m.put("name", pendingName == null || pendingName.isEmpty() ? "Source " + (mirrors.length() + 1) : pendingName);
                m.put("headers", new JSONObject());
                mirrors.put(m);
                pendingName = null;
            }
        }
    }

    private String readUri(Uri uri) {
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) return null;
            BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            char[] b = new char[8192];
            int n;
            while ((n = r.read(b)) != -1 && sb.length() < 2_000_000) sb.append(b, 0, n);
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /* ------------------------- JS bridge ------------------------------ */

    private class Bridge {
        @JavascriptInterface
        public String proxyBase() { return server.getPort() > 0 ? server.base() : ""; }

        @JavascriptInterface
        public boolean hasExtension() { return server.hasExtension(); }

        @JavascriptInterface
        public String repoUrl() { return server.base() + "/repo.json"; }

        @JavascriptInterface
        public boolean isExternal() { return launchedExternally; }

        @JavascriptInterface
        public void playerMode(boolean on) {
            runOnUiThread(() -> { if (on) enterPlayerMode(); else exitPlayerMode(); });
        }

        @JavascriptInterface
        public void installExtension() {
            runOnUiThread(MainActivity.this::showInstallDialog);
        }

        @JavascriptInterface
        public void exit() { runOnUiThread(MainActivity.this::finish); }
    }

    private void showInstallDialog() {
        final String repo = server.base() + "/repo.json";
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("StreamFix repo", repo));
        String msg = "The repository link has been copied:\n\n" + repo + "\n\n"
                + "In Cloudstream:\n"
                + "1. Settings → Extensions → Add repository (+)\n"
                + "2. Paste the link in “Repository URL” → Add\n"
                + "3. Open the “StreamFix” repo → download “StreamFix Player”\n"
                + "4. Settings → Player → Player → choose “Play in StreamFix” (optional: makes it the default)\n\n"
                + "Leave StreamFix open in the background until step 3 is done.";
        new AlertDialog.Builder(this)
                .setTitle("Add StreamFix to Cloudstream")
                .setMessage(msg)
                .setPositiveButton("Open Cloudstream", (d, w) -> openCloudstream())
                .setNegativeButton("Close", null)
                .show();
    }

    private void openCloudstream() {
        for (String pkg : CLOUDSTREAM_PACKAGES) {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i != null) {
                startActivity(i);
                return;
            }
        }
        Toast.makeText(this, "Cloudstream not found — open it manually", Toast.LENGTH_LONG).show();
    }
}
