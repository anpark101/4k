package com.streamfix;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.mkv.UpdatedMatroskaExtractor;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;
import androidx.media3.test.utils.FakeExtractorOutput;
import androidx.media3.test.utils.FakeTrackOutput;
import androidx.media3.test.utils.TestUtil;

import com.sun.net.httpserver.HttpServer;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;

/**
 * Runs on GitHub Actions before the APK is built. Serves real MKV files from a local web server
 * (with Range support, like video hosts) and checks that:
 *  1. the multi-connection downloader returns exactly the right bytes from any position, and
 *  2. the MKV files are seekable through it (so skipping in the video works).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class SeekAndDownloadTest {

    private static HttpServer server;
    private static String base;
    private static final List<File> files = new ArrayList<>();
    private static final Pattern RANGE = Pattern.compile("bytes=(\\d+)-(\\d*)");

    @BeforeClass
    public static void startServer() throws Exception {
        String dir = System.getenv("SF_TEST_MEDIA");
        if (dir == null) dir = "/tmp/sf-media";
        File[] list = new File(dir).listFiles((d, n) -> n.endsWith(".mkv") || n.endsWith(".mp4"));
        if (list != null) for (File f : list) files.add(f);
        java.util.Collections.sort(files);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        // /r/<name> : Range supported ; /n/<name> : Range ignored ; /x/<name> : redirect to /r/
        server.createContext("/", ex -> {
            try {
                String path = ex.getRequestURI().getPath();
                String mode = path.substring(1, 2);
                File f = new File(new File(System.getenv("SF_TEST_MEDIA") == null ? "/tmp/sf-media" : System.getenv("SF_TEST_MEDIA")), path.substring(3));
                if (mode.equals("x")) {
                    ex.getResponseHeaders().add("Location", base + "/r/" + f.getName());
                    ex.sendResponseHeaders(302, -1);
                    ex.close();
                    return;
                }
                long size = f.length();
                long start = 0, end = size - 1;
                String range = ex.getRequestHeaders().getFirst("Range");
                boolean partial = false;
                if (mode.equals("r") && range != null) {
                    Matcher m = RANGE.matcher(range);
                    if (m.find()) {
                        start = Long.parseLong(m.group(1));
                        if (!m.group(2).isEmpty()) end = Math.min(end, Long.parseLong(m.group(2)));
                        partial = true;
                    }
                    if (start >= size) {
                        ex.getResponseHeaders().add("Content-Range", "bytes */" + size);
                        ex.sendResponseHeaders(416, -1);
                        ex.close();
                        return;
                    }
                }
                long len = end - start + 1;
                ex.getResponseHeaders().add("Content-Type", "video/x-matroska");
                if (mode.equals("r")) ex.getResponseHeaders().add("Accept-Ranges", "bytes");
                if (partial) ex.getResponseHeaders().add("Content-Range", "bytes " + start + "-" + end + "/" + size);
                ex.sendResponseHeaders(partial ? 206 : 200, len);
                try (RandomAccessFile raf = new RandomAccessFile(f, "r"); OutputStream os = ex.getResponseBody()) {
                    raf.seek(start);
                    byte[] buf = new byte[64 * 1024];
                    long left = len;
                    while (left > 0) {
                        int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                        if (n < 0) break;
                        os.write(buf, 0, n);
                        left -= n;
                    }
                }
            } catch (IOException ignored) {
                // client went away (normal when the player cancels a piece)
            } finally {
                ex.close();
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        System.out.println("SFTEST media files: " + files);
    }

    @AfterClass
    public static void stop() {
        if (server != null) server.stop(0);
    }

    private static DataSource newSource() {
        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build();
        return new ParallelHttpDataSource.Factory(client, PlayerActivity.USER_AGENT, new HashMap<>()).createDataSource();
    }

    private static byte[] readRange(DataSource ds, String url, long pos, int max, Random rnd) throws IOException {
        long len = ds.open(new DataSpec(Uri.parse(url), pos, C.LENGTH_UNSET));
        byte[] out = new byte[max];
        int got = 0;
        try {
            while (got < max) {
                int want = Math.min(max - got, 1 + rnd.nextInt(200_000));
                int n = ds.read(out, got, want);
                if (n == C.RESULT_END_OF_INPUT) break;
                got += n;
            }
        } finally {
            ds.close();
        }
        if (len != C.LENGTH_UNSET) assertTrue("length " + len, len >= got);
        byte[] r = new byte[got];
        System.arraycopy(out, 0, r, 0, got);
        return r;
    }

    @Test
    public void downloaderReturnsExactBytesFromAnyPosition() throws Exception {
        assertTrue("no test media downloaded", !files.isEmpty());
        Random rnd = new Random(42);
        for (File f : files) {
            byte[] all = Files.readAllBytes(f.toPath());
            long size = all.length;
            long[] positions = {0, 1, 524_287, 524_288, 524_289, 4_718_591, 4_718_592, size / 2, size - 5000, size - 1};
            for (String mode : new String[]{"r", "x", "n"}) {
                ParallelHttpDataSource.resetLearnedState();
                for (long pos : positions) {
                    if (pos < 0 || pos >= size) continue;
                    int max = mode.equals("n") ? 600_000 : 13_000_000;
                    DataSource ds = newSource();
                    byte[] got = readRange(ds, base + "/" + mode + "/" + f.getName(), pos, max, rnd);
                    int expectLen = (int) Math.min(max, size - pos);
                    assertEquals(f.getName() + " " + mode + " @" + pos + " length", expectLen, got.length);
                    byte[] expect = new byte[expectLen];
                    System.arraycopy(all, (int) pos, expect, 0, expectLen);
                    assertArrayEquals(f.getName() + " " + mode + " @" + pos + " bytes", expect, got);
                }
            }
            System.out.println("SFTEST bytes OK: " + f.getName());
        }
    }

    private static SeekMap seekMapFor(Extractor ex, String url) throws IOException {
        ParallelHttpDataSource.resetLearnedState();
        return TestUtil.extractSeekMap(ex, new FakeExtractorOutput(), newSource(), Uri.parse(url));
    }

    @Test
    public void mkvFilesAreSeekableThroughDownloader() throws Exception {
        for (File f : files) {
            if (!f.getName().endsWith(".mkv")) continue;
            String url = base + "/r/" + f.getName();
            SeekMap stock = seekMapFor(new MatroskaExtractor(new DefaultSubtitleParserFactory()), url);
            UpdatedMatroskaExtractor upd = new UpdatedMatroskaExtractor(new DefaultSubtitleParserFactory());
            FakeExtractorOutput out = new FakeExtractorOutput();
            DataSource ds = newSource();
            SeekMap updated = TestUtil.extractSeekMap(upd, out, ds, Uri.parse(url));
            System.out.println("SFTEST seek " + f.getName() + ": stock seekable=" + stock.isSeekable()
                    + " cloudstream-extractor seekable=" + updated.isSeekable()
                    + " duration=" + updated.getDurationUs() / 1_000_000 + "s");
            if (updated.isSeekable()) {
                long target = updated.getDurationUs() / 2;
                SeekMap.SeekPoints sp = updated.getSeekPoints(target);
                assertTrue("seek point for middle should not be at file start", sp.first.position > 0);
                FakeTrackOutput track = out.trackOutputs.valueAt(0);
                int idx = TestUtil.seekToTimeUs(upd, updated, target, ds, track, Uri.parse(url));
                long t = idx >= 0 ? track.getSampleTimeUs(idx) : -1;
                System.out.println("SFTEST   seek to " + target / 1_000_000 + "s -> first sample at " + t / 1_000_000 + "s");
                assertTrue("seek went back to start (" + t + ")", idx >= 0 && t > target / 4);
            }
            assertTrue(f.getName() + " should be seekable (stock=" + stock.isSeekable() + ")",
                    updated.isSeekable() || !stock.isSeekable());
        }
    }
}
