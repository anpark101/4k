package com.streamfix;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Parcelable;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Home screen + entry point. Every "play this" intent (from the StreamFix Cloudstream extension,
 * Cloudstream's m3u8-player option, or any app using the VLC/MPV/MX Player intent APIs) is parsed
 * here and handed to {@link PlayerActivity}.
 */
public class MainActivity extends AppCompatActivity {

    private static final String[] CLOUDSTREAM_PACKAGES = {
            "com.lagradost.cloudstream3.prerelease",
            "com.lagradost.cloudstream3",
    };

    private LocalServer server;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        server = LocalServer.get(this);

        String payload = parseIntent(getIntent());
        if (payload != null && savedInstanceState == null) {
            openPlayer(payload);
            // Launched only to play something: don't leave the home screen behind the player
            if (isTaskRoot() && getIntent() != null && !Intent.ACTION_MAIN.equals(getIntent().getAction())) {
                finish();
                return;
            }
        }
        setContentView(R.layout.activity_main);
        setupHome();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String payload = parseIntent(intent);
        if (payload != null) openPlayer(payload);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (findViewById(R.id.home_status_cs) != null) updateStatus();
    }

    private void openPlayer(String payload) {
        Intent i = new Intent(this, PlayerActivity.class);
        i.putExtra(PlayerActivity.EXTRA_PAYLOAD, payload);
        i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
    }

    // ===================================================================================== home

    private void setupHome() {
        findViewById(R.id.home_add_to_cs).setOnClickListener(v -> showInstallDialog());
        findViewById(R.id.home_open_cs).setOnClickListener(v -> openCloudstream());
        findViewById(R.id.home_play_link).setOnClickListener(v -> showPlayLinkDialog());
        findViewById(R.id.home_subtitles).setOnClickListener(v -> startActivity(SubtitlesActivity.intent(this)));
        findViewById(R.id.home_how).setOnClickListener(v -> new AlertDialog.Builder(this, R.style.AlertDialogCustom)
                .setTitle(R.string.home_how)
                .setMessage(R.string.home_how_text)
                .setPositiveButton(R.string.add_to_cloudstream, (d, w) -> showInstallDialog())
                .setNegativeButton(R.string.home_close, null)
                .show());

        LinearLayout demos = findViewById(R.id.home_demo_list);
        addDemo(demos, R.string.demo_bbb_hls, "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8");
        addDemo(demos, R.string.demo_bbb_mp4, "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4");
        addDemo(demos, R.string.demo_bipbop, "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4/master.m3u8");
        addDemo(demos, R.string.demo_tos, "https://test-streams.mux.dev/tos_ismc/main.m3u8");

        String version = "";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        ((TextView) findViewById(R.id.home_version)).setText(getString(R.string.home_version_fmt, version));
        updateStatus();
    }

    private void addDemo(LinearLayout parent, int titleRes, String url) {
        TextView row = (TextView) LayoutInflater.from(this).inflate(R.layout.home_demo_row, parent, false);
        row.setText(titleRes);
        row.setOnClickListener(v -> {
            try {
                JSONObject p = new JSONObject();
                p.put("url", url);
                p.put("title", getString(titleRes));
                p.put("headers", new JSONObject());
                p.put("mirrors", new JSONArray().put(new JSONObject().put("url", url).put("name", "Demo")));
                p.put("subtitles", new JSONArray());
                openPlayer(p.toString());
            } catch (Exception ignored) {
            }
        });
        parent.addView(row);
    }

    private String installedCloudstream() {
        PackageManager pm = getPackageManager();
        for (String pkg : CLOUDSTREAM_PACKAGES) {
            try {
                pm.getPackageInfo(pkg, 0);
                return pkg;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private void updateStatus() {
        TextView cs = findViewById(R.id.home_status_cs);
        TextView ext = findViewById(R.id.home_status_ext);
        cs.setText(installedCloudstream() != null ? R.string.cs_installed : R.string.cs_missing);
        ext.setText(server.hasExtension() ? R.string.ext_ready : R.string.ext_missing);
    }

    /** Public Cloudstream repository (GitHub release of this project). */
    static final String PUBLIC_REPO_PATH = "github.com/anpark101/4k/releases/download/streamfix-latest/repo.json";
    static final String PUBLIC_REPO_URL = "https://" + PUBLIC_REPO_PATH;

    /**
     * One tap: opens Cloudstream with its own "add repository" link (cloudstreamrepo://...),
     * which makes Cloudstream add the StreamFix repository by itself. The link is also copied
     * to the clipboard in case it has to be pasted by hand.
     */
    private void showInstallDialog() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("StreamFix repo", PUBLIC_REPO_URL));

        String pkg = installedCloudstream();
        if (pkg != null) {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("cloudstreamrepo://" + PUBLIC_REPO_PATH));
            i.setPackage(pkg);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                startActivity(i);
                Toast.makeText(this, R.string.home_add_auto_toast, Toast.LENGTH_LONG).show();
                return;
            } catch (Exception ignored) {
                // fall through to manual instructions
            }
        }
        new AlertDialog.Builder(this, R.style.AlertDialogCustom)
                .setTitle(R.string.home_add_copied_title)
                .setMessage(getString(R.string.home_add_copied_text, PUBLIC_REPO_URL))
                .setPositiveButton(R.string.open_cloudstream, (d, w) -> openCloudstream())
                .setNegativeButton(R.string.home_close, null)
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
        Toast.makeText(this, R.string.cs_not_found_toast, Toast.LENGTH_LONG).show();
    }

    private void showPlayLinkDialog() {
        View root = LayoutInflater.from(this).inflate(R.layout.dialog_play_link, null, false);
        EditText url = root.findViewById(R.id.link_url);
        EditText ref = root.findViewById(R.id.link_referer);
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        try {
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence t = cm.getPrimaryClip().getItemAt(0).getText();
                if (t != null && t.toString().trim().matches("^https?://.*")) url.setText(t.toString().trim());
            }
        } catch (Exception ignored) {
        }
        AlertDialog dialog = new AlertDialog.Builder(this, R.style.AlertDialogCustom).setView(root).create();
        root.findViewById(R.id.cancel_btt).setOnClickListener(v -> dialog.dismiss());
        root.findViewById(R.id.apply_btt).setOnClickListener(v -> {
            String u = url.getText().toString().trim();
            if (!u.matches("^https?://.+")) {
                Toast.makeText(this, R.string.link_invalid, Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                JSONObject headers = new JSONObject();
                String r = ref.getText().toString().trim();
                if (!r.isEmpty()) {
                    headers.put("Referer", r);
                    Uri ru = Uri.parse(r);
                    if (ru.getScheme() != null && ru.getHost() != null)
                        headers.put("Origin", ru.getScheme() + "://" + ru.getHost());
                }
                JSONObject p = new JSONObject();
                p.put("url", u);
                p.put("title", Uri.parse(u).getLastPathSegment() == null ? "" : Uri.parse(u).getLastPathSegment());
                p.put("headers", headers);
                p.put("mirrors", new JSONArray().put(new JSONObject().put("url", u).put("name", "Link").put("headers", headers)));
                p.put("subtitles", new JSONArray());
                dialog.dismiss();
                openPlayer(p.toString());
            } catch (Exception ignored) {
            }
        });
        dialog.show();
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
                    if (text != null && text.trim().startsWith("#EXTM3U") && !text.contains("#EXT-X-")) {
                        parseMirrorPlaylist(text, mirrors);
                    } else {
                        url = data.toString(); // a local video file
                    }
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
                JSONObject m = null;
                for (int i = 0; i < mirrors.length(); i++) {
                    if (url.equals(mirrors.getJSONObject(i).optString("url"))) { m = mirrors.getJSONObject(i); break; }
                }
                if (m == null) {
                    m = new JSONObject();
                    m.put("url", url);
                    m.put("name", "Main");
                    m.put("headers", headers);
                }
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
            while ((n = r.read(b)) != -1 && sb.length() < 200_000) sb.append(b, 0, n);
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }
}
