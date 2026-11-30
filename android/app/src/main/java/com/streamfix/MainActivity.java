package com.streamfix;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.Objects;

public class MainActivity extends Activity {

    private WebView webView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Keep the screen on while playing
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        webView = findViewById(R.id.webview);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false); // autoplay the handed-off link
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        webView.setWebViewClient(new WebViewClient());

        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent == null) {
            webView.loadUrl("file:///android_asset/streamfix.html");
            return;
        }

        String url = null;
        String title = "";

        // Cloudstream sends the media URL as the Intent data (http/https, video/*)
        Uri data = intent.getData();
        if (data != null) {
            String scheme = data.getScheme();
            if ("http".equals(scheme) || "https".equals(scheme)) {
                url = data.toString();
                title = data.getLastPathSegment() != null ? data.getLastPathSegment() : "";
            }
        }
        // Some players also pass it as an extra
        if (url == null) {
            url = intent.getStringExtra("url");
            if (url == null) url = intent.getStringExtra("videoUrl");
            if (url == null) url = intent.getStringExtra("video_url");
        }
        if (title == null || title.isEmpty()) {
            title = intent.getStringExtra("title") != null ? intent.getStringExtra("title") : "";
        }

        // Cloudstream attaches required headers (referer, user-agent, cookie) here.
        // Forwarding them to our player is exactly what prevents the 403 -> 2004 error.
        JSONObject headers = new JSONObject();
        try {
            Bundle hb = intent.getBundleExtra("headers");
            if (hb != null) {
                for (String key : hb.keySet()) {
                    Object v = hb.get(key);
                    if (v != null) headers.put(key, String.valueOf(v));
                }
            }
        } catch (Exception ignored) { }

        String target = "file:///android_asset/streamfix.html";
        if (url != null && !url.isEmpty()) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("url", url);
                payload.put("title", title);
                payload.put("headers", headers);
                target += "#" + Uri.encode(payload.toString());
            } catch (Exception ignored) { }
        }
        webView.loadUrl(target);
    }
}
