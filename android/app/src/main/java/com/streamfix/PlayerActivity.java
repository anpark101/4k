package com.streamfix;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.AnimatedVectorDrawable;
import android.graphics.drawable.Drawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.database.Cursor;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.view.animation.AnimationUtils;
import android.widget.AbsListView;
import android.widget.ArrayAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.extractor.mp4.FragmentedMp4Extractor;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.slider.Slider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.OkHttpClient;

/**
 * Full-screen player — a port of Cloudstream's player screen
 * (fragment_player.xml + player_custom_layout.xml, FullScreenPlayer.kt, PlayerView.kt,
 * PlayerGestureHelper.kt, GeneratorPlayer.kt) on the same Media3 + FFmpeg stack.
 *
 * The 2004 fix: every request carries the link's own headers (Referer / User-Agent / Cookie),
 * failed loads are retried, a dead connection is re-opened at the same position, and when a
 * source really fails it switches to the next source automatically.
 */
@OptIn(markerClass = UnstableApi.class)
public class PlayerActivity extends AppCompatActivity implements Player.Listener {

    public static final String EXTRA_PAYLOAD = "payload";
    static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36";
    private static final int REQ_SUB_FILE = 41;
    private static final int REQ_SUB_SETTINGS = 42;

    // Cloudstream PlayerGestureHelper constants
    private static final float MINIMUM_VERTICAL_SWIPE = 2.0f;
    private static final float MINIMUM_HORIZONTAL_SWIPE = 2.0f;
    private static final float VERTICAL_MULTIPLIER = 2.0f;
    private static final float HORIZONTAL_MULTIPLIER = 2.0f;
    private static final long DOUBLE_TAP_MAXIMUM_HOLD_TIME = 200L;
    private static final long DOUBLE_TAP_MINIMUM_TIME_BETWEEN = 200L;
    private static final double DOUBLE_TAP_PAUSE_PERCENTAGE = 0.15;
    private static final long FAST_FORWARD_TIME = 10_000L;
    private static final long HOLD_SPEEDUP_DELAY = 500L;

    // ------------------------------------------------------------------ data
    static class Link {
        String url, name, source, type;
        int quality;
        /** null = not checked yet. */
        Boolean probeDead;
        String probeReason;
        /** Why this source failed during playback (null = no failure). */
        String error;
        Map<String, String> headers = new HashMap<>();
    }

    static class Sub {
        String url, name, lang;
        Map<String, String> headers = new HashMap<>();
    }

    private final List<Link> links = new ArrayList<>();
    private final List<Sub> subs = new ArrayList<>();
    private int linkIdx = 0;
    private String title = "";
    private String mediaId = null;
    private long startPositionMs = 0;
    private int retriesForLink = 0;
    private boolean firstReady = true;
    private volatile boolean playbackStarted = false;
    private int rebufferCount = 0;
    private boolean warnedSlow = false;
    private int loadToken = 0;

    // ------------------------------------------------------------------ player
    private ExoPlayer player;
    private PlayerView playerView;
    private SubtitleView subView;
    private SubtitleStyle subStyle;
    private OkHttpClient httpClient;
    private int resizeMode = 0; // 0 fit, 1 fill (stretch), 2 zoom
    private float playbackSpeed = 1.0f;

    // ------------------------------------------------------------------ ui state (FullScreenPlayer)
    private boolean isShowing = true;
    private boolean isLocked = false;
    private boolean isBuffering = false;
    private boolean isLandscape = true;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int autoHideToken = 0;

    // views
    private View playerHolder, shadowOverlay, playerTopHolder, playerVideoTitleHolder, playerGoBackHolder,
            playerCenterMenu, playerPausePlayHolderHolder, playerBuffering, bottomPlayerBar, playerVideoBar,
            playerLockHolder, playerRewHolder, playerFfwdHolder, previewFrameLayout, loadingOverlay, skipButton,
            playerEpisodeFiller, playerVideoInfo, playerVideoClock;
    private TextView playerVideoTitle, playerVideoTitleRez, playerTimeText, exoRewText, exoFfwdText,
            loadingStatus, bufferingText;
    private ImageView playerPausePlay;
    private View playerRew, playerFfwd;
    private MaterialButton playerLock, playerSpeedBtt, playerSpeedupButton;
    private View exoProgress;
    private View leftHolder, rightHolder;
    private ProgressBar leftLevel1, leftLevel2, rightLevel1, rightLevel2;
    private ImageView leftIcon, rightIcon;

    // gestures (PlayerGestureHelper)
    private float startX, startY, lastX, lastY;
    private long touchDownTime;
    private boolean touchValid;
    private int touchAction = 0; // 0 none, 1 time, 2 brightness, 3 volume
    private long touchStartPlayerTime;
    private boolean uiShowingBeforeGesture;
    private long lastTouchEndTime = 0;
    private int doubleTapToken = 0;
    private boolean hasTriggeredSpeedUp = false;
    private float currentRequestedVolume = -1f;
    private float currentRequestedBrightness = -1f;
    private final Runnable holdRunnable = this::startSpeedUp;
    private Runnable leftHideRunnable, rightHideRunnable;

    // ===================================================================================== lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        setContentView(R.layout.activity_player);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        hideSystemUI();

        if (!parsePayload(getIntent())) {
            Toast.makeText(this, "No video link received", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        subStyle = SubtitleStyle.load(this);
        bindViews();
        setupUi();
        initPlayer();
        playLink(linkIdx, startPositionMs);
        probeLinks();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        savePosition();
        links.clear();
        subs.clear();
        linkIdx = 0;
        if (parsePayload(intent)) {
            playerVideoTitle.setText(title);
            playLink(0, startPositionMs);
            probeLinks();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUI();
    }

    @Override
    protected void onPause() {
        super.onPause();
        savePosition();
        if (player != null && !isInPip()) player.pause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (player != null) player.pause();
    }

    private boolean isInPip() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode();
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (player == null || !player.isPlaying()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                android.app.PictureInPictureParams.Builder b = new android.app.PictureInPictureParams.Builder();
                VideoSize vs = player.getVideoSize();
                if (vs.width > 0 && vs.height > 0) {
                    float r = vs.width / (float) vs.height;
                    r = Math.max(0.42f, Math.min(2.38f, r));
                    b.setAspectRatio(new android.util.Rational(Math.round(r * 1000), 1000));
                }
                enterPictureInPictureMode(b.build());
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode, @NonNull android.content.res.Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);
        if (isInPictureInPictureMode) {
            isShowing = false;
            animateLayoutChanges();
            if (player != null) player.play();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        probePool.shutdownNow();
        if (player != null) {
            savePosition();
            player.removeListener(this);
            player.release();
            player = null;
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUI();
    }

    private void hideSystemUI() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        c.hide(WindowInsetsCompat.Type.systemBars());
        c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    }

    // ===================================================================================== payload

    private boolean parsePayload(Intent intent) {
        try {
            String raw = intent.getStringExtra(EXTRA_PAYLOAD);
            if (raw == null) return false;
            JSONObject p = new JSONObject(raw);
            title = p.optString("title", "");
            mediaId = p.has("mediaId") ? p.optString("mediaId") : null;
            JSONObject mainHeaders = p.optJSONObject("headers");
            JSONArray mirrors = p.optJSONArray("mirrors");
            if (mirrors != null) {
                for (int i = 0; i < mirrors.length(); i++) {
                    JSONObject m = mirrors.getJSONObject(i);
                    Link l = new Link();
                    l.url = m.optString("url");
                    l.name = m.optString("name", "Source " + (i + 1));
                    l.source = m.optString("source", "");
                    l.type = m.optString("type", "");
                    l.quality = m.optInt("quality", 0);
                    l.headers = toMap(m.optJSONObject("headers"));
                    if (l.url.isEmpty()) continue;
                    if ("TORRENT".equalsIgnoreCase(l.type) || "MAGNET".equalsIgnoreCase(l.type)) continue;
                    links.add(l);
                }
            }
            String url = p.optString("url", "");
            if (links.isEmpty() && !url.isEmpty()) {
                Link l = new Link();
                l.url = url;
                l.name = "Main";
                l.headers = toMap(mainHeaders);
                links.add(l);
            }
            if (!links.isEmpty() && links.get(0).headers.isEmpty() && mainHeaders != null) {
                links.get(0).headers = toMap(mainHeaders);
            }
            JSONArray s = p.optJSONArray("subtitles");
            if (s != null) {
                for (int i = 0; i < s.length(); i++) {
                    JSONObject o = s.getJSONObject(i);
                    Sub sub = new Sub();
                    sub.url = o.optString("url");
                    sub.name = o.optString("name", "Subtitle " + (i + 1));
                    sub.lang = o.optString("lang", "");
                    sub.headers = toMap(o.optJSONObject("headers"));
                    if (!sub.url.isEmpty()) subs.add(sub);
                }
            }
            double pos = p.optDouble("position", 0);
            startPositionMs = pos > 0 ? (long) (pos * 1000) : loadSavedPosition();
            return !links.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private static Map<String, String> toMap(JSONObject o) {
        Map<String, String> m = new HashMap<>();
        if (o == null) return m;
        Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String k = it.next();
            String v = o.optString(k, "");
            if (!k.isEmpty() && !v.isEmpty()) m.put(k, v);
        }
        return m;
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("streamfix", Context.MODE_PRIVATE);
    }

    private long loadSavedPosition() {
        if (mediaId == null) return 0;
        return prefs().getLong("pos_" + mediaId, 0);
    }

    private void savePosition() {
        if (player == null || mediaId == null) return;
        long pos = player.getCurrentPosition();
        long dur = player.getDuration();
        if (pos <= 0) return;
        boolean nearEnd = dur > 0 && pos > dur * 0.95;
        prefs().edit().putLong("pos_" + mediaId, nearEnd ? 0 : pos).apply();
    }

    // ===================================================================================== player

    private void initPlayer() {
        httpClient = new OkHttpClient.Builder()
                .followRedirects(true)
                .followSslRedirects(true)
                .retryOnConnectionFailure(true)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build();

        DefaultTrackSelector trackSelector = new DefaultTrackSelector(this);
        String lang = SubtitleStyle.getAutoSelectLanguage(this);
        TrackSelectionParameters.Builder tsp = trackSelector.getParameters().buildUpon()
                .setPreferredAudioLanguage(null);
        if (lang == null || lang.equals(getString(R.string.none))) {
            tsp.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true);
        } else {
            tsp.setPreferredTextLanguage(lang);
        }
        trackSelector.setParameters(tsp.build());

        // Bigger forward buffer than Cloudstream's default (which is capped at ~130 MB = only
        // ~15 s of a 4K remux), and playback starts after 1.5 s of video instead of 2.5 s.
        long maxHeap = Runtime.getRuntime().maxMemory();
        int targetBytes = (int) Math.max(64L << 20, Math.min(400L << 20, (long) (maxHeap * 0.45)));
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(90_000, 240_000, 1_500, 3_000)
                .setTargetBufferBytes(targetBytes)
                .setPrioritizeTimeOverSizeThresholds(false)
                .setBackBuffer(20_000, true)
                .build();

        CustomRenderersFactory renderers = new CustomRenderersFactory(this,
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);

        player = new ExoPlayer.Builder(this, renderers)
                .setTrackSelector(trackSelector)
                .setLoadControl(loadControl)
                .setSeekBackIncrementMs(FAST_FORWARD_TIME)
                .setSeekForwardIncrementMs(FAST_FORWARD_TIME)
                .setHandleAudioBecomingNoisy(true)
                .build();
        player.addListener(this);
        playerView.setPlayer(player);
        playerView.setControllerShowTimeoutMs(0);
        playerView.setControllerHideOnTouch(false);
        playerView.setControllerAutoShow(true);
        playerView.showController();
        if (playerView.getSubtitleView() != null) playerView.getSubtitleView().setVisibility(View.GONE);
        playerView.setKeepScreenOn(true);
    }

    private DataSource.Factory dataSourceFactory(Link link) {
        Map<String, String> headers = new HashMap<>(link.headers);
        String ua = USER_AGENT;
        for (Iterator<Map.Entry<String, String>> it = headers.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, String> e = it.next();
            if (e.getKey().equalsIgnoreCase("user-agent")) {
                ua = e.getValue();
                it.remove();
            }
        }
        DataSource.Factory http;
        if (guessVideoMime(link) == null) {
            // Big single files (mkv/mp4): download over several connections at once
            http = new ParallelHttpDataSource.Factory(httpClient, ua, headers);
        } else {
            OkHttpDataSource.Factory ok = new OkHttpDataSource.Factory(httpClient).setUserAgent(ua);
            if (!headers.isEmpty()) ok.setDefaultRequestProperties(headers);
            http = ok;
        }
        return new DefaultDataSource.Factory(this, http).setTransferListener(speedCounter);
    }

    // ------------------------------------------------------------------ speed read-out

    private final AtomicLong bytesCounter = new AtomicLong();
    private long lastSpeedBytes = 0, lastSpeedTime = 0;
    private double speedBytesPerSec = 0;
    private final TransferListener speedCounter = new TransferListener() {
        @Override public void onTransferInitializing(@NonNull DataSource source, @NonNull DataSpec dataSpec, boolean isNetwork) {}
        @Override public void onTransferStart(@NonNull DataSource source, @NonNull DataSpec dataSpec, boolean isNetwork) {}
        @Override public void onBytesTransferred(@NonNull DataSource source, @NonNull DataSpec dataSpec, boolean isNetwork, int bytes) {
            if (isNetwork) bytesCounter.addAndGet(bytes);
        }
        @Override public void onTransferEnd(@NonNull DataSource source, @NonNull DataSpec dataSpec, boolean isNetwork) {}
    };

    private static String formatSpeed(double bps) {
        double mbit = bps * 8 / 1_000_000.0;
        return mbit >= 1 ? String.format(Locale.US, "%.1f Mbps", mbit) : String.format(Locale.US, "%.0f kbps", mbit * 1000);
    }

    private final Runnable speedTicker = new Runnable() {
        @Override
        public void run() {
            long now = System.currentTimeMillis();
            long b = bytesCounter.get();
            if (lastSpeedTime > 0 && now > lastSpeedTime) {
                double inst = (b - lastSpeedBytes) * 1000.0 / (now - lastSpeedTime);
                speedBytesPerSec = speedBytesPerSec <= 0 ? inst : speedBytesPerSec * 0.6 + inst * 0.4;
            }
            lastSpeedBytes = b;
            lastSpeedTime = now;
            updateLoadingTexts();
            handler.postDelayed(this, 1000);
        }
    };

    private void updateLoadingTexts() {
        if (player == null || links.isEmpty()) return;
        String speed = speedBytesPerSec > 0 ? formatSpeed(speedBytesPerSec) : "";
        if (loadingOverlay.getVisibility() == View.VISIBLE) {
            String name = linkLabel(links.get(linkIdx));
            String line1 = getString(R.string.loading_source, name, linkIdx + 1, links.size());
            loadingStatus.setText(speed.isEmpty() ? line1 : line1 + "\n" + speed);
        }
        if (playerBuffering.getVisibility() == View.VISIBLE) {
            int pct = player.getBufferedPercentage();
            bufferingText.setText(getString(R.string.buffering_status, speed.isEmpty() ? "…" : speed));
            bufferingText.setVisibility(View.VISIBLE);
        } else {
            bufferingText.setVisibility(View.GONE);
        }
    }

    /** Average bitrate of the current source (from file size and duration), or 0 if unknown. */
    private double sourceBitrate() {
        if (player == null || links.isEmpty()) return 0;
        Format vf = player.getVideoFormat();
        long dur = player.getDuration();
        Long size = ParallelHttpDataSource.SIZES.get(links.get(linkIdx).url);
        if (size != null && dur > 0 && dur != C.TIME_UNSET) return size * 8.0 / (dur / 1000.0);
        if (vf != null && vf.bitrate > 0) return vf.bitrate;
        return 0;
    }

    // ------------------------------------------------------------------ fast failure policy

    /**
     * Cloudstream retries a broken source for a long time before giving up. Here a source that
     * clearly refuses us (403/404/...) fails at once, a source that never starts gets only two
     * quick retries, but once a video is playing short network drops are retried patiently.
     */
    private final class StreamFixLoadErrorPolicy extends DefaultLoadErrorHandlingPolicy {
        @Override
        public long getRetryDelayMsFor(@NonNull LoadErrorInfo info) {
            Throwable t = info.exception;
            while (t != null) {
                if (t instanceof HttpDataSource.InvalidResponseCodeException) {
                    int c = ((HttpDataSource.InvalidResponseCodeException) t).responseCode;
                    if (c >= 400 && c < 500 && c != 408 && c != 429) return C.TIME_UNSET;
                    break;
                }
                t = t.getCause();
            }
            if (!playbackStarted) {
                if (info.errorCount > 2) return C.TIME_UNSET;
                return 500L * info.errorCount;
            }
            long d = super.getRetryDelayMsFor(info);
            return d == C.TIME_UNSET ? d : Math.min(d, 3000);
        }

        @Override
        public int getMinimumLoadableRetryCount(int dataType) {
            return playbackStarted ? 12 : 2;
        }
    }

    // ------------------------------------------------------------------ source check

    /**
     * Checks every source in the background right away (1-byte request with the right headers),
     * so dead sources are skipped instantly instead of making you wait for them to time out.
     */
    private final ExecutorService probePool = Executors.newFixedThreadPool(3);
    private int probeGeneration = 0;

    private void probeLinks() {
        final int gen = ++probeGeneration;
        OkHttpClient probeClient = httpClient.newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .callTimeout(12, TimeUnit.SECONDS)
                .build();
        final List<Link> snapshot = new ArrayList<>(links);
        for (int i = 0; i < snapshot.size(); i++) {
            final int idx = i;
            final Link l = snapshot.get(i);
            if (!l.url.startsWith("http")) continue;
            try {
                probePool.execute(() -> {
                    String result = probe(probeClient, l);
                    runOnUiThread(() -> {
                        if (gen != probeGeneration || isFinishing()) return;
                        l.probeDead = result != null;
                        l.probeReason = result;
                        if (result != null && idx == linkIdx && firstReady && player != null) {
                            failCurrentSource(getString(R.string.source_cant_play, result));
                        }
                    });
                });
            } catch (Exception ignored) {
            }
        }
    }

    /** @return null if the source answers like a video, otherwise a short reason. */
    private String probe(OkHttpClient client, Link l) {
        Map<String, String> headers = new HashMap<>(l.headers);
        String ua = USER_AGENT;
        for (Iterator<Map.Entry<String, String>> it = headers.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, String> e = it.next();
            if (e.getKey().equalsIgnoreCase("user-agent")) { ua = e.getValue(); it.remove(); }
        }
        okhttp3.Request.Builder b = new okhttp3.Request.Builder().url(l.url);
        for (Map.Entry<String, String> e : headers.entrySet()) b.header(e.getKey(), e.getValue());
        b.header("User-Agent", ua).header("Accept-Encoding", "identity").header("Range", "bytes=0-0");
        try (okhttp3.Response r = client.newCall(b.build()).execute()) {
            int code = r.code();
            // Only answers that are certain: "gone / not found". 403 and 5xx can be caused by the
            // 1-byte test itself, so those sources are still tried normally.
            if (code == 404 || code == 410 || code == 451) return "HTTP " + code;
            String ct = r.header("Content-Type", "");
            if (guessVideoMime(l) == null && ct != null && ct.toLowerCase(Locale.ROOT).contains("text/html")) {
                okhttp3.ResponseBody body = r.body();
                if (body != null) {
                    byte[] head = new byte[1];
                    int n = body.byteStream().read(head);
                    if (n == 1 && head[0] == '<') return getString(R.string.reason_web_page);
                }
            }
            return null;
        } catch (java.net.UnknownHostException e) {
            return getString(R.string.reason_no_server);
        } catch (javax.net.ssl.SSLException e) {
            return getString(R.string.reason_ssl);
        } catch (java.net.ConnectException e) {
            return getString(R.string.reason_refused);
        } catch (Exception e) {
            return null; // slow / timeout: not necessarily dead
        }
    }

    private static String guessVideoMime(Link l) {
        String t = l.type == null ? "" : l.type.toUpperCase(Locale.ROOT);
        String u = l.url.toLowerCase(Locale.ROOT);
        if (t.equals("M3U8") || u.contains(".m3u8")) return MimeTypes.APPLICATION_M3U8;
        if (t.equals("DASH") || u.contains(".mpd")) return MimeTypes.APPLICATION_MPD;
        return null;
    }

    static String guessSubMime(String url, String name) {
        String u = (url + " " + name).toLowerCase(Locale.ROOT);
        if (u.contains(".vtt") || u.contains("webvtt") || u.contains("format=vtt")) return MimeTypes.TEXT_VTT;
        if (u.contains(".ass") || u.contains(".ssa")) return MimeTypes.TEXT_SSA;
        if (u.contains(".ttml") || u.contains(".dfxp") || u.contains(".xml")) return MimeTypes.APPLICATION_TTML;
        return MimeTypes.APPLICATION_SUBRIP; // SniffingSubtitleParser picks the real format from the content
    }

    private static String guessLang(Sub s) {
        String l = s.lang == null ? "" : s.lang.trim();
        if (l.length() >= 2 && l.length() <= 3 && l.matches("[A-Za-z]+")) return l.toLowerCase(Locale.ROOT);
        if (l.matches("[A-Za-z]{2,3}[-_][A-Za-z0-9]+")) return l.substring(0, l.indexOf(l.contains("-") ? '-' : '_')).toLowerCase(Locale.ROOT);
        String n = (l.isEmpty() ? (s.name == null ? "" : s.name) : l).toLowerCase(Locale.ROOT).trim();
        if (n.isEmpty()) return null;
        for (String iso : Locale.getISOLanguages()) {
            String dn = new Locale(iso).getDisplayLanguage(Locale.ENGLISH).toLowerCase(Locale.ROOT);
            if (!dn.isEmpty() && n.startsWith(dn)) return iso;
        }
        return null;
    }

    private void playLink(int index, long positionMs) {
        if (index < 0 || index >= links.size()) return;
        linkIdx = index;
        retriesForLink = 0;
        firstReady = true;
        playbackStarted = false;
        warnedUnseekable = false;
        rebufferCount = 0;
        warnedSlow = false;
        Link link = links.get(index);
        showLoading(true);
        speedBytesPerSec = 0;
        updateLoadingTexts();
        final int token = ++loadToken;
        skipButton.setVisibility(View.GONE);
        handler.postDelayed(() -> {
            if (token == loadToken && firstReady && linkIdx + 1 < links.size()) skipButton.setVisibility(View.VISIBLE);
        }, 6000);

        MediaItem.Builder b = new MediaItem.Builder().setUri(Uri.parse(link.url));
        String mime = guessVideoMime(link);
        if (mime != null) b.setMimeType(mime);
        List<MediaItem.SubtitleConfiguration> configs = new ArrayList<>();
        for (int i = 0; i < subs.size(); i++) {
            Sub s = subs.get(i);
            configs.add(new MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.url))
                    .setId(SniffingSubtitleParserFactory.EXTERNAL_ID_PREFIX + i)
                    .setMimeType(guessSubMime(s.url, s.name))
                    .setLanguage(guessLang(s))
                    .setLabel(s.name)
                    .build());
        }
        b.setSubtitleConfigurations(configs);

        // Cloudstream's extractor set: its updated MKV extractor can seek in files whose seek index
        // is only listed in a second SeekHead (stock Media3 treats those as unseekable, so every
        // skip jumps back to the start).
        UpdatedDefaultExtractorsFactory extractors = new UpdatedDefaultExtractorsFactory()
                .setFragmentedMp4ExtractorFlags(FragmentedMp4Extractor.FLAG_MERGE_FRAGMENTED_SIDX);
        DefaultMediaSourceFactory msf = new DefaultMediaSourceFactory(dataSourceFactory(link), extractors)
                .setLoadErrorHandlingPolicy(new StreamFixLoadErrorPolicy())
                .setSubtitleParserFactory(new SniffingSubtitleParserFactory());
        player.setMediaSource(msf.createMediaSource(b.build()), Math.max(0, positionMs));
        player.setPlaybackSpeed(playbackSpeed);
        player.prepare();
        player.play();
        playerVideoTitle.setText(title);
        updateUIVisibility();
    }

    private void showLoading(boolean show) {
        loadingOverlay.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) skipButton.setVisibility(View.GONE);
    }

    // ------------------------------------------------------------------ Player.Listener

    @Override
    public void onPlaybackStateChanged(int state) {
        boolean wasBuffering = isBuffering;
        isBuffering = state == Player.STATE_BUFFERING;
        if (isBuffering && !wasBuffering && playbackStarted) {
            rebufferCount++;
            maybeWarnSlowSource();
        }
        playerBuffering.setVisibility(isBuffering && !firstReady ? View.VISIBLE : View.GONE);
        if (state == Player.STATE_READY) {
            if (firstReady) {
                firstReady = false;
                playbackStarted = true;
                loadToken++;
                showLoading(false);
                isShowing = true;
                animateLayoutChanges();
                autoHide();
            }
            retriesForLink = 0;
        }
        if (state == Player.STATE_ENDED) {
            playerPausePlay.setImageResource(R.drawable.ic_baseline_replay_24);
            if (!isShowing) onClickChange();
        }
        updateUIVisibility();
    }

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
        playerView.setKeepScreenOn(isPlaying || isBuffering);
        if (player.getPlaybackState() == Player.STATE_ENDED) return;
        playerPausePlay.setImageResource(isPlaying ? R.drawable.play_to_pause : R.drawable.pause_to_play);
        Drawable d = playerPausePlay.getDrawable();
        if (d instanceof AnimatedVectorDrawable) {
            AnimatedVectorDrawable avd = (AnimatedVectorDrawable) d;
            avd.registerAnimationCallback(new android.graphics.drawable.Animatable2.AnimationCallback() {
                @Override
                public void onAnimationEnd(Drawable drawable) {
                    if (player != null)
                        playerPausePlay.setImageResource(player.isPlaying() ? R.drawable.netflix_pause : R.drawable.netflix_play);
                }
            });
            avd.start();
        } else if (d instanceof Animatable) {
            ((Animatable) d).start();
        } else {
            playerPausePlay.setImageResource(isPlaying ? R.drawable.netflix_pause : R.drawable.netflix_play);
        }
        if (isPlaying && isShowing) autoHide();
    }

    @Override
    public void onVideoSizeChanged(@NonNull VideoSize videoSize) {
        if (videoSize.width > 0 && videoSize.height > 0) {
            playerVideoTitleRez.setText(videoSize.width + "x" + videoSize.height);
            updateUIVisibility();
        }
    }

    private boolean warnedUnseekable = false;

    @Override
    public void onPositionDiscontinuity(@NonNull Player.PositionInfo oldPosition, @NonNull Player.PositionInfo newPosition, int reason) {
        if (reason != Player.DISCONTINUITY_REASON_SEEK || player == null) return;
        if (!player.isCurrentMediaItemSeekable() && !warnedUnseekable) {
            warnedUnseekable = true;
            Toast.makeText(this, links.size() > 1 ? R.string.unseekable_warning : R.string.unseekable_warning_single,
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onCues(@NonNull CueGroup cueGroup) {
        subView.setCues(subStyle.styleCues(cueGroup.cues));
    }

    @Override
    public void onPlayerError(@NonNull PlaybackException error) {
        int code = error.errorCode;
        boolean network = code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                || code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                || code == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                || code == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                || code == PlaybackException.ERROR_CODE_TIMEOUT
                || (code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && httpStatus(error) >= 500);
        // 1) The video was already playing: re-open the same source at the same position
        //    (dropped connection / expired link). A source that never started is not retried here.
        if (network && playbackStarted && retriesForLink < 3) {
            retriesForLink++;
            long pos = player.getCurrentPosition();
            if (code == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) player.seekToDefaultPosition();
            else player.seekTo(pos);
            player.prepare();
            player.play();
            return;
        }
        failCurrentSource(cloudstreamErrorText(error));
    }

    private static int httpStatus(Throwable e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof HttpDataSource.InvalidResponseCodeException)
                return ((HttpDataSource.InvalidResponseCodeException) t).responseCode;
            t = t.getCause();
        }
        return -1;
    }

    /** Same wording as Cloudstream's PlayerView.playerError(). */
    private String cloudstreamErrorText(PlaybackException e) {
        int code = e.errorCode;
        int kind;
        switch (code) {
            case PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND:
            case PlaybackException.ERROR_CODE_IO_NO_PERMISSION:
            case PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE:
            case PlaybackException.ERROR_CODE_IO_UNSPECIFIED:
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED:
                kind = R.string.source_error; break;
            case PlaybackException.ERROR_CODE_REMOTE_ERROR:
            case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS:
            case PlaybackException.ERROR_CODE_TIMEOUT:
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED:
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT:
            case PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE:
                kind = R.string.remote_error; break;
            case PlaybackException.ERROR_CODE_DECODING_FAILED:
            case PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED:
            case PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED:
            case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED:
            case PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED:
                kind = R.string.render_error; break;
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED:
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES:
                kind = R.string.unsupported_error; break;
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED:
            case PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED:
                kind = R.string.encoding_error; break;
            default:
                kind = R.string.unexpected_error;
        }
        int http = httpStatus(e);
        String msg = http > 0 ? "HTTP " + http : (e.getMessage() == null ? "" : e.getMessage());
        return getString(kind) + "\n" + e.getErrorCodeName() + " (" + code + ")" + (msg.isEmpty() ? "" : "\n" + msg);
    }

    /**
     * Marks the current source as failed, shows a Cloudstream-style warning and moves on to the
     * next source that is not known to be dead. When nothing is left, explains every failure.
     */
    private void failCurrentSource(String reason) {
        if (links.isEmpty()) return;
        Link cur = links.get(linkIdx);
        cur.error = reason;
        long pos = player == null ? 0 : Math.max(0, player.getCurrentPosition());
        if (!playbackStarted && pos == 0) pos = startPositionMs;
        int next = -1;
        int skipped = 0;
        for (int i = linkIdx + 1; i < links.size(); i++) {
            Link l = links.get(i);
            if (l.error == null && !Boolean.TRUE.equals(l.probeDead)) { next = i; break; }
            if (l.error == null) l.error = l.probeReason;
            skipped++;
        }
        if (next < 0) {
            // maybe an earlier source was never tried (user picked a later one)
            for (int i = 0; i < linkIdx; i++) {
                Link l = links.get(i);
                if (l.error == null && !Boolean.TRUE.equals(l.probeDead)) { next = i; break; }
            }
        }
        String head = linkLabel(cur) + ":\n" + reason;
        if (next >= 0) {
            String extra = skipped > 0 ? "\n" + getResources().getQuantityString(R.plurals.sources_skipped, skipped, skipped) : "";
            Toast.makeText(this, getString(R.string.trying_next_source, head + extra), Toast.LENGTH_LONG).show();
            playLink(next, pos);
        } else {
            if (player != null) player.stop();
            showLoading(false);
            Toast.makeText(this, getString(R.string.no_links_found_toast) + "\n" + reason, Toast.LENGTH_LONG).show();
            showAllFailedDialog();
        }
    }

    private void showAllFailedDialog() {
        StringBuilder sb = new StringBuilder(getString(R.string.all_failed_intro)).append("\n");
        for (Link l : links) {
            String why = l.error != null ? l.error : l.probeReason;
            sb.append("\n• ").append(linkLabel(l)).append("\n   ")
                    .append(why == null ? "?" : why.replace("\n", " · "));
        }
        new AlertDialog.Builder(this, R.style.AlertDialogCustom)
                .setTitle(R.string.no_links_found_toast)
                .setMessage(sb.toString())
                .setCancelable(false)
                .setPositiveButton(R.string.retry, (d, w) -> {
                    for (Link l : links) { l.error = null; l.probeDead = null; l.probeReason = null; }
                    playLink(0, startPositionMs);
                    probeLinks();
                })
                .setNeutralButton(R.string.pick_source, (d, w) -> {
                    for (Link l : links) l.error = null;
                    showMirrorsDialogue();
                })
                .setNegativeButton(R.string.go_back, (d, w) -> finish())
                .show();
    }

    /** Warns once when the connection is clearly too slow for this source (like a 4K remux). */
    private void maybeWarnSlowSource() {
        if (warnedSlow || rebufferCount < 2) return;
        double need = sourceBitrate();
        double have = speedBytesPerSec * 8;
        if (need <= 0 || have <= 0 || have >= need * 1.1) return;
        warnedSlow = true;
        boolean hasOther = links.size() > 1;
        Toast.makeText(this, getString(hasOther ? R.string.slow_source_warning : R.string.slow_source_warning_single,
                formatSpeed(need / 8), formatSpeed(have / 8)), Toast.LENGTH_LONG).show();
    }

    // ===================================================================================== views

    private void bindViews() {
        playerView = findViewById(R.id.player_view);
        loadingOverlay = findViewById(R.id.player_loading_overlay);
        skipButton = findViewById(R.id.overlay_loading_skip_button);
        loadingStatus = findViewById(R.id.player_loading_status);
        bufferingText = findViewById(R.id.player_buffering_text);
        playerHolder = findViewById(R.id.player_holder);
        shadowOverlay = findViewById(R.id.shadow_overlay);
        playerTopHolder = findViewById(R.id.player_top_holder);
        playerVideoTitleHolder = findViewById(R.id.player_video_title_holder);
        playerVideoTitle = findViewById(R.id.player_video_title);
        playerVideoTitleRez = findViewById(R.id.player_video_title_rez);
        playerVideoInfo = findViewById(R.id.player_video_info);
        playerVideoClock = findViewById(R.id.player_video_clock);
        playerGoBackHolder = findViewById(R.id.player_go_back_holder);
        playerCenterMenu = findViewById(R.id.player_center_menu);
        playerPausePlayHolderHolder = findViewById(R.id.player_pause_play_holder_holder);
        playerPausePlay = findViewById(R.id.player_pause_play);
        playerBuffering = findViewById(R.id.player_buffering);
        bottomPlayerBar = findViewById(R.id.bottom_player_bar);
        playerVideoBar = findViewById(R.id.player_video_bar);
        playerLockHolder = findViewById(R.id.player_lock_holder);
        playerLock = findViewById(R.id.player_lock);
        playerSpeedBtt = findViewById(R.id.player_speed_btt);
        playerSpeedupButton = findViewById(R.id.player_speedup_button);
        playerRewHolder = findViewById(R.id.player_rew_holder);
        playerFfwdHolder = findViewById(R.id.player_ffwd_holder);
        playerRew = findViewById(R.id.player_rew);
        playerFfwd = findViewById(R.id.player_ffwd);
        exoRewText = findViewById(R.id.exo_rew_text);
        exoFfwdText = findViewById(R.id.exo_ffwd_text);
        playerTimeText = findViewById(R.id.player_time_text);
        previewFrameLayout = findViewById(R.id.previewFrameLayout);
        playerEpisodeFiller = findViewById(R.id.player_episode_filler);
        exoProgress = findViewById(androidx.media3.ui.R.id.exo_progress);
        leftHolder = findViewById(R.id.player_progressbar_left_holder);
        rightHolder = findViewById(R.id.player_progressbar_right_holder);
        leftLevel1 = findViewById(R.id.player_progressbar_left_level1);
        leftLevel2 = findViewById(R.id.player_progressbar_left_level2);
        rightLevel1 = findViewById(R.id.player_progressbar_right_level1);
        rightLevel2 = findViewById(R.id.player_progressbar_right_level2);
        leftIcon = findViewById(R.id.player_progressbar_left_icon);
        rightIcon = findViewById(R.id.player_progressbar_right_icon);

        // Subtitle view lives in subtitle_holder, like Cloudstream's PlayerView
        FrameLayout subtitleHolder = findViewById(R.id.subtitle_holder);
        subView = new SubtitleView(this);
        subtitleHolder.addView(subView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        subStyle.applyTo(subView);
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @SuppressLint("ClickableViewAccessibility")
    private void setupUi() {
        playerVideoTitle.setText(title);
        playerEpisodeFiller.setVisibility(View.GONE);
        hide(R.id.player_skip_episode);
        hide(R.id.player_compressor_btt);
        hide(R.id.player_subtitle_offset_btt);
        ((MaterialButton) skipButton).setText(R.string.try_next_source);
        skipButton.setOnClickListener(v -> {
            skipButton.setVisibility(View.GONE);
            failCurrentSource(getString(R.string.skipped_by_you));
        });
        handler.post(speedTicker);
        hide(R.id.player_episode_filler_holder);
        exoRewText.setText(getString(R.string.rew_text_regular_format, FAST_FORWARD_TIME / 1000));
        exoFfwdText.setText(getString(R.string.ffw_text_regular_format, FAST_FORWARD_TIME / 1000));
        playerTimeText.setVisibility(View.GONE);
        updateSpeedText();
        updateLockUI();

        findViewById(R.id.player_go_back).setOnClickListener(v -> finish());
        findViewById(R.id.player_loading_go_back).setOnClickListener(v -> finish());
        playerPausePlay.setOnClickListener(v -> {
            autoHide();
            if (player.getPlaybackState() == Player.STATE_ENDED) {
                player.seekTo(0);
                player.play();
            } else if (player.isPlaying()) player.pause();
            else player.play();
        });
        playerRew.setOnClickListener(v -> { autoHide(); rewind(); });
        playerFfwd.setOnClickListener(v -> { autoHide(); fastForward(); });
        playerLock.setOnClickListener(v -> { autoHide(); toggleLock(); });
        findViewById(R.id.player_rotate_btt).setOnClickListener(v -> { autoHide(); toggleRotate(); });
        findViewById(R.id.player_resize_btt).setOnClickListener(v -> { autoHide(); nextResize(); });
        playerSpeedBtt.setOnClickListener(v -> { autoHide(); showSpeedDialog(); });
        findViewById(R.id.player_sources_btt).setOnClickListener(v -> { autoHide(); showMirrorsDialogue(); });
        findViewById(R.id.player_tracks_btt).setOnClickListener(v -> { autoHide(); showTracksDialogue(); });
        findViewById(R.id.player_skip_op).setOnClickListener(v -> { autoHide(); player.seekTo(player.getCurrentPosition() + 85_000); });

        playerHolder.setOnTouchListener(this::handleGesture);
        isShowing = false;
        animateLayoutChanges();
    }

    private void hide(int id) {
        View v = findViewById(id);
        if (v != null) v.setVisibility(View.GONE);
    }

    // ===================================================================================== show / hide (FullScreenPlayer)

    private void animateY(View v, float value) {
        if (v == null) return;
        v.animate().translationY(value).setDuration(200).start();
    }

    private void fade(View v, float to) {
        if (v == null) return;
        AlphaAnimation a = new AlphaAnimation(1f - to, to);
        a.setDuration(100);
        a.setFillAfter(true);
        v.startAnimation(a);
    }

    private void animateCenterControls(float fadeTo) {
        float from = fadeTo > 0.5f ? 0f : 1f;
        for (View v : new View[]{playerRewHolder, playerFfwdHolder, playerPausePlay}) {
            if (v == null) continue;
            v.setAlpha(1f);
            AlphaAnimation a = new AlphaAnimation(from, fadeTo);
            a.setDuration(100);
            a.setFillAfter(true);
            v.startAnimation(a);
        }
    }

    private void animateLayoutChanges() {
        exoProgress.setEnabled(isShowing);
        if (isShowing) updateUIVisibility();
        else playerHolder.postDelayed(this::updateUIVisibility, 200);

        float titleMove = isShowing ? 0f : -dp(50);
        animateY(playerVideoTitleHolder, titleMove);
        animateY(playerVideoTitleRez, titleMove);
        animateY(playerVideoInfo, titleMove);
        animateY(playerGoBackHolder, titleMove);
        animateY(playerVideoClock, titleMove);
        animateY(bottomPlayerBar, isShowing ? 0f : dp(50));

        float fadeTo = isShowing ? 1f : 0f;
        animateSubtitles();
        if (!isLocked) {
            animateCenterControls(fadeTo);
            shadowOverlay.setVisibility(View.VISIBLE);
            fade(shadowOverlay, fadeTo);
        }
        fade(bottomPlayerBar, fadeTo);
        fade(playerTopHolder, fadeTo);
    }

    /** Moves subtitles above the controls, then back down to the chosen elevation (Cloudstream). */
    private void animateSubtitles() {
        bottomPlayerBar.post(() -> {
            int elev = dp(subStyle.elevation);
            float move = isShowing ? Math.min(-elev, previewFrameLayout.getHeight() - bottomPlayerBar.getHeight()) : -elev;
            animateY(subView, move);
        });
    }

    private void updateUIVisibility() {
        boolean isGone = isLocked || !isShowing;
        gone(playerLockHolder, isGone);
        gone(playerVideoBar, isGone);
        gone(playerPausePlayHolderHolder, isGone || (isBuffering && !firstReady));
        gone(playerTopHolder, isGone);
        gone(playerVideoTitleHolder, isGone || playerVideoTitle.getText().toString().trim().isEmpty());
        gone(playerVideoTitleRez, isGone || playerVideoTitleRez.getText().toString().trim().isEmpty());
        gone(playerCenterMenu, isGone);
        gone(playerLock, !isShowing);
        gone(playerGoBackHolder, isGone);
        gone(findViewById(R.id.player_sources_btt), isGone);
        gone(shadowOverlay, isGone);
    }

    private static void gone(View v, boolean gone) {
        if (v != null) v.setVisibility(gone ? View.GONE : View.VISIBLE);
    }

    private void onClickChange() {
        isShowing = !isShowing;
        if (isShowing) autoHide();
        hideSystemUI();
        animateLayoutChanges();
    }

    private void autoHide() {
        final int token = ++autoHideToken;
        handler.postDelayed(() -> {
            if (token != autoHideToken) return;
            if (touchValid) return;
            if (!isShowing) return;
            if (player != null && player.isPlaying()) onClickChange();
        }, 3000L);
    }

    private void toggleLock() {
        if (!isShowing) onClickChange();
        isLocked = !isLocked;
        if (isLocked) setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LOCKED);
        else setRequestedOrientation(isLandscape ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        if (isLocked && isShowing) {
            playerHolder.postDelayed(() -> { if (isLocked && isShowing) onClickChange(); }, 200);
        }
        float fadeTo = isLocked ? 0f : 1f;
        animateCenterControls(fadeTo);
        AlphaAnimation fadeAnimation = new AlphaAnimation(playerVideoTitleHolder.getAlpha(), fadeTo);
        fadeAnimation.setDuration(100);
        fadeAnimation.setFillAfter(true);
        updateUIVisibility();
        playerVideoTitleRez.startAnimation(fadeAnimation);
        playerVideoInfo.startAnimation(fadeAnimation);
        playerVideoTitleHolder.startAnimation(fadeAnimation);
        playerTopHolder.startAnimation(fadeAnimation);
        playerLockHolder.startAnimation(fadeAnimation);
        shadowOverlay.setVisibility(View.VISIBLE);
        shadowOverlay.startAnimation(fadeAnimation);
        updateLockUI();
    }

    private void updateLockUI() {
        playerLock.setIconResource(isLocked ? R.drawable.video_locked : R.drawable.video_unlocked);
        int color = isLocked ? getColor(R.color.colorPrimary) : Color.WHITE;
        playerLock.setTextColor(color);
        playerLock.setIconTint(ColorStateList.valueOf(color));
        playerLock.setRippleColor(ColorStateList.valueOf(Color.argb(50, Color.red(color), Color.green(color), Color.blue(color))));
    }

    private void toggleRotate() {
        isLandscape = !isLandscape;
        setRequestedOrientation(isLandscape ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
    }

    private void nextResize() {
        resizeMode = (resizeMode + 1) % 3;
        int[] modes = {AspectRatioFrameLayout.RESIZE_MODE_FIT, AspectRatioFrameLayout.RESIZE_MODE_FILL, AspectRatioFrameLayout.RESIZE_MODE_ZOOM};
        int[] names = {R.string.resize_fit, R.string.resize_fill, R.string.resize_zoom};
        playerView.setResizeMode(modes[resizeMode]);
        Toast.makeText(this, names[resizeMode], Toast.LENGTH_SHORT).show();
    }

    // ===================================================================================== seek buttons

    private void rewind() {
        boolean wasShowing = isShowing;
        if (!wasShowing) playerCenterMenu.setVisibility(View.VISIBLE);
        playerRewHolder.setAlpha(1f);
        playerRewHolder.clearAnimation();
        playerRew.startAnimation(AnimationUtils.loadAnimation(this, R.anim.rotate_left));
        Animation goLeft = AnimationUtils.loadAnimation(this, R.anim.go_left);
        goLeft.setAnimationListener(new SimpleAnimListener() {
            @Override
            public void onAnimationEnd(Animation animation) {
                exoRewText.post(() -> {
                    exoRewText.setText(getString(R.string.rew_text_regular_format, FAST_FORWARD_TIME / 1000));
                    if (!wasShowing && !isShowing) {
                        playerCenterMenu.setVisibility(View.GONE);
                    }
                });
            }
        });
        exoRewText.startAnimation(goLeft);
        exoRewText.setText(getString(R.string.rew_text_format, FAST_FORWARD_TIME / 1000));
        player.seekTo(Math.max(0, player.getCurrentPosition() - FAST_FORWARD_TIME));
    }

    private void fastForward() {
        boolean wasShowing = isShowing;
        if (!wasShowing) playerCenterMenu.setVisibility(View.VISIBLE);
        playerFfwdHolder.setAlpha(1f);
        playerFfwdHolder.clearAnimation();
        playerFfwd.startAnimation(AnimationUtils.loadAnimation(this, R.anim.rotate_right));
        Animation goRight = AnimationUtils.loadAnimation(this, R.anim.go_right);
        goRight.setAnimationListener(new SimpleAnimListener() {
            @Override
            public void onAnimationEnd(Animation animation) {
                exoFfwdText.post(() -> {
                    exoFfwdText.setText(getString(R.string.ffw_text_regular_format, FAST_FORWARD_TIME / 1000));
                    if (!wasShowing && !isShowing) {
                        playerCenterMenu.setVisibility(View.GONE);
                    }
                });
            }
        });
        exoFfwdText.startAnimation(goRight);
        exoFfwdText.setText(getString(R.string.ffw_text_format, FAST_FORWARD_TIME / 1000));
        player.seekTo(player.getCurrentPosition() + FAST_FORWARD_TIME);
    }

    abstract static class SimpleAnimListener implements Animation.AnimationListener {
        @Override public void onAnimationStart(Animation animation) {}
        @Override public void onAnimationRepeat(Animation animation) {}
    }

    // ===================================================================================== gestures (PlayerGestureHelper)

    private boolean handleGesture(View view, MotionEvent event) {
        float x = event.getX(), y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                touchValid = true;
                touchDownTime = System.currentTimeMillis();
                startX = lastX = x;
                startY = lastY = y;
                touchAction = 0;
                hasTriggeredSpeedUp = false;
                touchStartPlayerTime = player.getCurrentPosition();
                handler.removeCallbacks(holdRunnable);
                if (player.isPlaying() && !isLocked) handler.postDelayed(holdRunnable, HOLD_SPEEDUP_DELAY);
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (hasTriggeredSpeedUp || !touchValid) return true;
                int screenH = Math.max(1, view.getHeight());
                int screenW = Math.max(1, view.getWidth());
                if (touchAction == 0) {
                    float dy = startY - y, dx = startX - x;
                    if (Math.abs(dy * 100 / screenH) > MINIMUM_VERTICAL_SWIPE) {
                        handler.removeCallbacks(holdRunnable);
                        uiShowingBeforeGesture = isShowing;
                        if (isShowing) { isShowing = false; animateLayoutChanges(); }
                        touchAction = startX >= view.getWidth() / 2f ? 3 : 2;
                    } else if (!isLocked && Math.abs(dx * 100 / screenH) > MINIMUM_HORIZONTAL_SWIPE) {
                        handler.removeCallbacks(holdRunnable);
                        touchAction = 1;
                    }
                }
                float verticalAddition = (lastY - y) * VERTICAL_MULTIPLIER / (float) screenH;
                switch (touchAction) {
                    case 1: {
                        long st = touchStartPlayerTime / 1000L * 1000L;
                        long newMs = calculateNewTime(st, startX, x, screenW);
                        long skip = newMs - st;
                        playerTimeText.setVisibility(View.VISIBLE);
                        playerTimeText.setText(convertTimeToString(newMs / 1000) + " ["
                                + (Math.abs(skip) < 1000 ? "" : skip > 0 ? "+" : "-")
                                + convertTimeToString(Math.abs(skip / 1000)) + "]");
                        break;
                    }
                    case 2: if (!isLocked) handleBrightnessAdjustment(verticalAddition); break;
                    case 3: if (!isLocked) handleVolumeAdjustment(verticalAddition); break;
                    default: break;
                }
                if (touchAction != 1) playerTimeText.setVisibility(View.GONE);
                lastX = x;
                lastY = y;
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                handler.removeCallbacks(holdRunnable);
                boolean wasSpeedUp = hasTriggeredSpeedUp;
                if (hasTriggeredSpeedUp) stopSpeedUp();
                long holdTime = System.currentTimeMillis() - touchDownTime;
                if (touchAction == 1) {
                    long st = touchStartPlayerTime / 1000L * 1000L;
                    player.seekTo(calculateNewTime(st, startX, x, Math.max(1, view.getWidth())));
                    playerTimeText.setVisibility(View.GONE);
                } else if (touchAction == 0 && !wasSpeedUp && event.getActionMasked() == MotionEvent.ACTION_UP
                        && holdTime < DOUBLE_TAP_MAXIMUM_HOLD_TIME * 3) {
                    onTapDetected(x, view.getWidth());
                }
                boolean hadSwipe = touchAction == 2 || touchAction == 3;
                if (!player.isPlaying() && hadSwipe && uiShowingBeforeGesture && !isShowing) {
                    isShowing = true;
                    animateLayoutChanges();
                }
                touchValid = false;
                touchAction = 0;
                autoHide();
                return true;
            }
            default:
                return true;
        }
    }

    private void onTapDetected(float x, int viewWidth) {
        long timeSinceLast = System.currentTimeMillis() - lastTouchEndTime;
        if (!isLocked && timeSinceLast < DOUBLE_TAP_MINIMUM_TIME_BETWEEN + 100) {
            // Double-tap: left = rewind, right = fast forward, centre = play/pause
            doubleTapToken++;
            if (x < viewWidth / 2f - (DOUBLE_TAP_PAUSE_PERCENTAGE * viewWidth)) rewind();
            else if (x > viewWidth / 2f + (DOUBLE_TAP_PAUSE_PERCENTAGE * viewWidth)) fastForward();
            else {
                if (player.isPlaying()) player.pause();
                else player.play();
            }
            lastTouchEndTime = 0;
        } else {
            lastTouchEndTime = System.currentTimeMillis();
            final int token = ++doubleTapToken;
            handler.postDelayed(() -> {
                if (token == doubleTapToken) onClickChange();
            }, DOUBLE_TAP_MINIMUM_TIME_BETWEEN + 100);
        }
    }

    private long calculateNewTime(long startTime, float touchStartX, float touchEndX, int screenWidth) {
        float diffX = (touchEndX - touchStartX) * HORIZONTAL_MULTIPLIER / (float) screenWidth;
        long duration = player.getDuration();
        if (duration <= 0 || duration == C.TIME_UNSET) return startTime;
        long t = startTime + (long) ((duration * (diffX * diffX)) * (diffX < 0 ? -1 : 1));
        return Math.max(Math.min(t, duration), 0);
    }

    private static String forceLetters(long inp) {
        String s = Long.toString(inp);
        return s.length() < 2 ? "0" + s : s;
    }

    private static String convertTimeToString(long sec) {
        long rsec = sec % 60L;
        long min = (long) Math.ceil((sec - rsec) / 60.0);
        long rmin = min % 60L;
        long h = (long) Math.ceil((min - rmin) / 60.0);
        return (h > 0 ? forceLetters(h) + ":" : "") + forceLetters(rmin) + ":" + forceLetters(rsec);
    }

    private void startSpeedUp() {
        if (player == null || !player.isPlaying() || isLocked || touchAction != 0) return;
        hasTriggeredSpeedUp = true;
        player.setPlaybackSpeed(2.0f);
        playerSpeedupButton.setText("2x");
        playerSpeedupButton.setVisibility(View.VISIBLE);
        if (isShowing) onClickChange();
    }

    private void stopSpeedUp() {
        hasTriggeredSpeedUp = false;
        player.setPlaybackSpeed(playbackSpeed);
        playerSpeedupButton.setVisibility(View.GONE);
    }

    private void handleVolumeAdjustment(float delta) {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        int maxStep = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (currentRequestedVolume < 0)
            currentRequestedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) Math.max(1, maxStep);
        float next = Math.max(0f, Math.min(1f, currentRequestedVolume + delta));
        int nextStep = Math.round(next * maxStep);
        if (nextStep != am.getStreamVolume(AudioManager.STREAM_MUSIC))
            am.setStreamVolume(AudioManager.STREAM_MUSIC, nextStep, 0);
        currentRequestedVolume = next;

        leftLevel1.setMax(100_000);
        leftLevel1.setProgress(Math.max(2_000, Math.min(100_000, (int) (next * 100_000f))));
        leftLevel2.setVisibility(View.GONE);
        int[] icons = {R.drawable.ic_baseline_volume_mute_24, R.drawable.ic_baseline_volume_down_24, R.drawable.ic_baseline_volume_up_24};
        leftIcon.setImageResource(icons[Math.max(0, Math.min(2, Math.round(next * 2)))]);
        showSideBar(leftHolder, true);
    }

    private void handleBrightnessAdjustment(float delta) {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        if (currentRequestedBrightness < 0) {
            currentRequestedBrightness = lp.screenBrightness >= 0 ? lp.screenBrightness : 0.5f;
        }
        float next = Math.max(0f, Math.min(1f, currentRequestedBrightness + delta));
        currentRequestedBrightness = next;
        lp.screenBrightness = Math.max(0.004f, Math.min(1f, next));
        getWindow().setAttributes(lp);

        rightLevel1.setMax(100_000);
        rightLevel1.setProgress(Math.max(2_000, (int) (next * 100_000f)));
        rightLevel2.setVisibility(View.GONE);
        int[] icons = {R.drawable.sun_1, R.drawable.sun_2, R.drawable.sun_3, R.drawable.sun_4, R.drawable.sun_5, R.drawable.sun_6, R.drawable.sun_7};
        rightIcon.setImageResource(icons[Math.max(0, Math.min(6, Math.round(next * 6)))]);
        showSideBar(rightHolder, false);
    }

    private void showSideBar(View holder, boolean left) {
        if (holder.getVisibility() != View.VISIBLE || holder.getAlpha() < 1f) {
            holder.animate().cancel();
            holder.setAlpha(1f);
            holder.setVisibility(View.VISIBLE);
        }
        Runnable old = left ? leftHideRunnable : rightHideRunnable;
        if (old != null) holder.removeCallbacks(old);
        Runnable r = () -> holder.animate().alpha(0f).setDuration(300).withEndAction(() -> holder.setVisibility(View.GONE)).start();
        if (left) leftHideRunnable = r; else rightHideRunnable = r;
        holder.postDelayed(r, 1500);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (player != null) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                case KeyEvent.KEYCODE_SPACE:
                    if (player.isPlaying()) player.pause(); else player.play();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                    fastForward();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_REWIND:
                    rewind();
                    return true;
                default:
                    break;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    // ===================================================================================== speed dialog

    private void updateSpeedText() {
        playerSpeedBtt.setText(String.format(Locale.US, getString(R.string.player_speed_text_format), playbackSpeed).replace(".0x", "x"));
    }

    private void setPlayBackSpeed(float speed) {
        playbackSpeed = speed;
        updateSpeedText();
        player.setPlaybackSpeed(speed);
    }

    private void updateSpeedDialog(TextView speedText, Slider bar) {
        speedText.setText(String.format(Locale.US, "%.2fx", playbackSpeed).replace(".0x", "x"));
        float step = bar.getStepSize();
        float v = Math.round(Math.max(0.1f, Math.min(2.0f, playbackSpeed)) / step) * step;
        bar.setValue(Math.max(bar.getValueFrom(), Math.min(bar.getValueTo(), v)));
    }

    private void showSpeedDialog() {
        boolean wasPlaying = player.isPlaying();
        player.pause();
        View root = LayoutInflater.from(this).inflate(R.layout.speed_dialog, null, false);
        TextView speedText = root.findViewById(R.id.speed_text);
        Slider bar = root.findViewById(R.id.speed_bar);
        updateSpeedDialog(speedText, bar);
        int[] ids = {R.id.speed_25, R.id.speed_100, R.id.speed_125, R.id.speed_150, R.id.speed_200};
        float[] speeds = {0.25f, 1.0f, 1.25f, 1.5f, 2.0f};
        for (int i = 0; i < ids.length; i++) {
            final float s = speeds[i];
            root.findViewById(ids[i]).setOnClickListener(v -> { setPlayBackSpeed(s); updateSpeedDialog(speedText, bar); });
        }
        root.findViewById(R.id.speed_minus).setOnClickListener(v -> { setPlayBackSpeed(Math.max(playbackSpeed - 0.1f, 0.1f)); updateSpeedDialog(speedText, bar); });
        root.findViewById(R.id.speed_plus).setOnClickListener(v -> { setPlayBackSpeed(Math.min(playbackSpeed + 0.1f, 2.0f)); updateSpeedDialog(speedText, bar); });
        bar.addOnChangeListener((slider, value, fromUser) -> {
            if (fromUser) { setPlayBackSpeed(value); updateSpeedDialog(speedText, bar); }
        });
        AlertDialog dialog = new AlertDialog.Builder(this, R.style.AlertDialogCustom).setView(root).create();
        dialog.setOnDismissListener(d -> { hideSystemUI(); if (wasPlaying) player.play(); });
        dialog.show();
    }

    // ===================================================================================== sources + subtitles dialog

    private String linkLabel(Link l) {
        String q = l.quality > 0 ? " " + l.quality + "p" : "";
        String n = l.name == null || l.name.isEmpty() ? l.source : l.name;
        return (n == null ? "Source" : n) + q;
    }

    /** Label for the Sources list: adds a warning sign to sources that failed or are dead. */
    private String linkListLabel(Link l) {
        String why = l.error != null ? l.error : (Boolean.TRUE.equals(l.probeDead) ? l.probeReason : null);
        if (why == null) return linkLabel(l);
        String first = why.split("\n")[0];
        int http = why.indexOf("HTTP ");
        if (http >= 0) first = why.substring(http).split("\n")[0];
        return linkLabel(l) + "   ⚠ " + first;
    }

    /** Text tracks currently known to the player: external (our subs) + embedded ones. */
    private static class TextTrack {
        String label;
        int subIndex = -1;          // index into subs for external
        Tracks.Group group;         // for embedded/external selection
        int trackIndex;
    }

    private List<TextTrack> textTracks() {
        List<TextTrack> out = new ArrayList<>();
        for (int i = 0; i < subs.size(); i++) {
            TextTrack t = new TextTrack();
            t.label = subs.get(i).name;
            t.subIndex = i;
            out.add(t);
        }
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < g.length; i++) {
                Format f = g.getTrackFormat(i);
                String id = f.id == null ? "" : f.id;
                int ext = id.indexOf(SniffingSubtitleParserFactory.EXTERNAL_ID_PREFIX);
                if (ext >= 0) {
                    try {
                        int si = Integer.parseInt(id.substring(ext + SniffingSubtitleParserFactory.EXTERNAL_ID_PREFIX.length()));
                        for (TextTrack t : out) if (t.subIndex == si) { t.group = g; t.trackIndex = i; }
                    } catch (Exception ignored) {
                    }
                    continue;
                }
                TextTrack t = new TextTrack();
                String lang = f.language != null ? new Locale(f.language).getDisplayLanguage(Locale.ENGLISH) : "";
                t.label = (f.label != null ? f.label : lang.isEmpty() ? "Embedded" : lang)
                        + (f.label != null && !lang.isEmpty() ? " (" + lang + ")" : "");
                t.group = g;
                t.trackIndex = i;
                out.add(t);
            }
        }
        return out;
    }

    private int selectedTextIndex(List<TextTrack> tracks) {
        if (player.getTrackSelectionParameters().disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) return -1;
        for (int i = 0; i < tracks.size(); i++) {
            TextTrack t = tracks.get(i);
            if (t.group != null && t.group.isTrackSelected(t.trackIndex)) return i;
        }
        return -1;
    }

    private void selectText(TextTrack t) {
        TrackSelectionParameters.Builder b = player.getTrackSelectionParameters().buildUpon();
        if (t == null) {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true);
        } else {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false);
            if (t.group != null) {
                b.setOverrideForType(new TrackSelectionOverride(t.group.getMediaTrackGroup(), t.trackIndex));
            } else if (t.subIndex >= 0) {
                String lang = guessLang(subs.get(t.subIndex));
                b.clearOverridesOfType(C.TRACK_TYPE_TEXT);
                if (lang != null) b.setPreferredTextLanguage(lang);
            }
        }
        player.setTrackSelectionParameters(b.build());
    }

    private void showMirrorsDialogue() {
        boolean wasPlaying = player.isPlaying();
        player.pause();
        Dialog dialog = new Dialog(this, R.style.DialogFullscreenPlayer);
        View root = LayoutInflater.from(this).inflate(R.layout.player_select_source_and_subs, null, false);
        dialog.setContentView(root);

        ListView providerList = root.findViewById(R.id.sort_providers);
        ListView subtitleList = root.findViewById(R.id.sort_subtitles);
        root.findViewById(R.id.sort_subtitles_options).setVisibility(View.GONE);
        root.findViewById(R.id.source_settings_btt).setVisibility(View.GONE);
        TextView encoding = root.findViewById(R.id.subtitles_encoding_format);
        encoding.setVisibility(View.GONE);
        root.findViewById(R.id.subtitle_settings_btt).setOnClickListener(v -> {
            dialog.dismiss();
            startActivityForResult(SubtitlesActivity.intent(this), REQ_SUB_SETTINGS);
        });

        // Footer: load subtitles from a file (sort_bottom_footer_add_choice.xml)
        TextView footer = (TextView) LayoutInflater.from(this).inflate(R.layout.sort_bottom_footer_add_choice, subtitleList, false);
        footer.setText(R.string.player_load_subtitles);
        footer.setOnClickListener(v -> {
            dialog.dismiss();
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            try {
                startActivityForResult(i, REQ_SUB_FILE);
            } catch (Exception e) {
                Toast.makeText(this, "No file picker found", Toast.LENGTH_SHORT).show();
            }
        });
        subtitleList.addFooterView(footer);

        // Sources
        List<String> names = new ArrayList<>();
        for (Link l : links) names.add(linkListLabel(l));
        ArrayAdapter<String> pa = new ArrayAdapter<>(this, R.layout.sort_bottom_single_choice);
        pa.addAll(names);
        providerList.setChoiceMode(AbsListView.CHOICE_MODE_SINGLE);
        providerList.setAdapter(pa);
        providerList.setItemChecked(linkIdx, true);
        providerList.setSelection(linkIdx);
        final int[] pickedSource = {linkIdx};
        providerList.setOnItemClickListener((p, v, pos, id) -> { pickedSource[0] = pos; providerList.setItemChecked(pos, true); });

        // Subtitles: "No Subtitles" + list
        List<TextTrack> tracks = textTracks();
        List<String> subNames = new ArrayList<>();
        subNames.add(getString(R.string.no_subtitles));
        for (TextTrack t : tracks) subNames.add(t.label);
        ArrayAdapter<String> sa = new ArrayAdapter<>(this, R.layout.sort_bottom_single_choice);
        sa.addAll(subNames);
        subtitleList.setChoiceMode(AbsListView.CHOICE_MODE_SINGLE);
        subtitleList.setAdapter(sa);
        int cur = selectedTextIndex(tracks) + 1;
        subtitleList.setItemChecked(cur, true);
        subtitleList.setSelection(cur);
        final int[] pickedSub = {cur};
        subtitleList.setOnItemClickListener((p, v, pos, id) -> {
            if (pos >= subNames.size()) return; // footer
            pickedSub[0] = pos;
            subtitleList.setItemChecked(pos, true);
        });

        root.findViewById(R.id.cancel_btt).setOnClickListener(v -> dialog.dismiss());
        root.findViewById(R.id.apply_btt).setOnClickListener(v -> {
            if (pickedSub[0] != cur) selectText(pickedSub[0] == 0 ? null : tracks.get(pickedSub[0] - 1));
            if (pickedSource[0] != linkIdx || player.getPlaybackState() == Player.STATE_IDLE) {
                long pos = player.getCurrentPosition();
                links.get(pickedSource[0]).error = null;
                playLink(pickedSource[0], pos);
            }
            dialog.dismiss();
        });
        dialog.setOnDismissListener(d -> { hideSystemUI(); if (wasPlaying) player.play(); });
        dialog.show();
    }

    // ===================================================================================== tracks dialog

    private static String codecName(String mime) {
        if (mime == null) return "";
        int s = mime.indexOf('/');
        return (s >= 0 ? mime.substring(s + 1) : mime).toUpperCase(Locale.ROOT);
    }

    private void showTracksDialogue() {
        boolean wasPlaying = player.isPlaying();
        player.pause();
        Dialog dialog = new Dialog(this, R.style.DialogFullscreenPlayer);
        View root = LayoutInflater.from(this).inflate(R.layout.player_select_tracks, null, false);
        dialog.setContentView(root);

        List<Tracks.Group> vGroups = new ArrayList<>();
        List<Integer> vIdx = new ArrayList<>();
        List<String> vNames = new ArrayList<>();
        List<Tracks.Group> aGroups = new ArrayList<>();
        List<Integer> aIdx = new ArrayList<>();
        List<String> aNames = new ArrayList<>();
        int vSel = -1, aSel = -1;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            for (int i = 0; i < g.length; i++) {
                if (!g.isTrackSupported(i, true)) continue;
                Format f = g.getTrackFormat(i);
                if (g.getType() == C.TRACK_TYPE_VIDEO) {
                    String n = (f.width > 0 ? f.width + "x" + f.height : "Video")
                            + (f.bitrate > 0 ? String.format(Locale.US, " %.1f Mbps", f.bitrate / 1_000_000f) : "")
                            + (f.codecs != null ? " " + f.codecs : "");
                    if (g.isTrackSelected(i)) vSel = vNames.size();
                    vGroups.add(g); vIdx.add(i); vNames.add(n);
                } else if (g.getType() == C.TRACK_TYPE_AUDIO) {
                    String lang = f.language != null ? new Locale(f.language).getDisplayLanguage(Locale.ENGLISH) : "";
                    String n = (f.label != null ? f.label : lang.isEmpty() ? "Audio " + (aNames.size() + 1) : lang)
                            + (f.channelCount > 0 ? " · " + f.channelCount + "ch" : "")
                            + " · " + codecName(f.sampleMimeType);
                    if (g.isTrackSelected(i)) aSel = aNames.size();
                    aGroups.add(g); aIdx.add(i); aNames.add(n);
                }
            }
        }
        ListView vList = root.findViewById(R.id.video_tracks_list);
        ListView aList = root.findViewById(R.id.auto_tracks_list);
        root.findViewById(R.id.video_tracks_holder).setVisibility(vNames.size() > 1 ? View.VISIBLE : View.GONE);
        ArrayAdapter<String> va = new ArrayAdapter<>(this, R.layout.sort_bottom_single_choice);
        va.addAll(vNames);
        vList.setChoiceMode(AbsListView.CHOICE_MODE_SINGLE);
        vList.setAdapter(va);
        if (vSel >= 0) vList.setItemChecked(vSel, true);
        ArrayAdapter<String> aa = new ArrayAdapter<>(this, R.layout.sort_bottom_single_choice);
        aa.addAll(aNames);
        aList.setChoiceMode(AbsListView.CHOICE_MODE_SINGLE);
        aList.setAdapter(aa);
        if (aSel >= 0) aList.setItemChecked(aSel, true);
        final int fvSel = vSel, faSel = aSel;
        root.findViewById(R.id.cancel_btt).setOnClickListener(v -> dialog.dismiss());
        root.findViewById(R.id.apply_btt).setOnClickListener(v -> {
            TrackSelectionParameters.Builder b = player.getTrackSelectionParameters().buildUpon();
            int nv = vList.getCheckedItemPosition();
            if (nv >= 0 && nv != fvSel && nv < vGroups.size()) {
                TrackGroup tg = vGroups.get(nv).getMediaTrackGroup();
                b.setOverrideForType(new TrackSelectionOverride(tg, vIdx.get(nv)));
            }
            int na = aList.getCheckedItemPosition();
            if (na >= 0 && na != faSel && na < aGroups.size()) {
                TrackGroup tg = aGroups.get(na).getMediaTrackGroup();
                b.setOverrideForType(new TrackSelectionOverride(tg, aIdx.get(na)));
            }
            player.setTrackSelectionParameters(b.build());
            dialog.dismiss();
        });
        dialog.setOnDismissListener(d -> { hideSystemUI(); if (wasPlaying) player.play(); });
        dialog.show();
    }

    // ===================================================================================== results

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SUB_SETTINGS) {
            subStyle = SubtitleStyle.load(this);
            subStyle.applyTo(subView);
            animateSubtitles();
        } else if (requestCode == REQ_SUB_FILE && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
            }
            Sub s = new Sub();
            s.url = uri.toString();
            s.name = displayName(uri);
            subs.add(s);
            long pos = player.getCurrentPosition();
            int idx = linkIdx;
            playLink(idx, pos);
            final int newSub = subs.size() - 1;
            handler.postDelayed(() -> {
                for (TextTrack t : textTracks()) if (t.subIndex == newSub && t.group != null) { selectText(t); break; }
            }, 1500);
            Toast.makeText(this, getString(R.string.player_loaded_subtitles, s.name), Toast.LENGTH_SHORT).show();
        }
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last == null ? "Subtitle" : last;
    }
}
