package com.streamfix;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceException;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * HTTP data source that downloads big video files over SEVERAL connections at once
 * (like a download manager), so hosts that limit the speed of each single connection
 * no longer cause buffering. It also:
 *  - streams the first bytes immediately (playback starts as soon as the first piece arrives),
 *  - remembers where a link redirects to, so seeking does not walk the redirect chain again,
 *  - resumes a broken piece where it stopped instead of failing the video,
 *  - automatically drops back to 1 connection for hosts that refuse parallel requests.
 */
@OptIn(markerClass = UnstableApi.class)
public final class ParallelHttpDataSource extends BaseDataSource {

    private static final int FIRST_CHUNK = 512 * 1024;      // small first piece = fast start
    private static final int CHUNK = 4 * 1024 * 1024;       // following pieces
    private static final int DEFAULT_CONNECTIONS = 4;
    private static final int CHUNK_ATTEMPTS = 4;
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)");

    /** Total bytes downloaded by all instances (used for the speed read-out). */
    public static final AtomicLong TOTAL_BYTES = new AtomicLong();
    /** Learned max connections per host (hosts that answered 429/403/503 to parallel pieces get 1). */
    private static final Map<String, Integer> HOST_CONNECTIONS = new ConcurrentHashMap<>();
    /** url -> total file size in bytes (to work out the bitrate a source needs). */
    public static final Map<String, Long> SIZES = new ConcurrentHashMap<>();
    /** original url -> [resolved url, time] */
    private static final Map<String, Object[]> RESOLVED = new ConcurrentHashMap<>();
    private static final long RESOLVED_TTL_MS = 10 * 60_000L;

    public static final class Factory implements DataSource.Factory {
        private final OkHttpClient client;
        private final String userAgent;
        private final Map<String, String> headers;

        public Factory(OkHttpClient client, String userAgent, Map<String, String> headers) {
            this.client = client;
            this.userAgent = userAgent;
            this.headers = headers == null ? new HashMap<>() : new HashMap<>(headers);
        }

        @NonNull
        @Override
        public DataSource createDataSource() {
            return new ParallelHttpDataSource(client, userAgent, headers);
        }
    }

    private final OkHttpClient client;
    private final String userAgent;
    private final Map<String, String> headers;

    // state of the current open()
    private DataSpec dataSpec;
    private Uri uri;
    private String requestUrl;        // resolved url used for the pieces
    private String host;
    private boolean opened;
    private Map<String, List<String>> responseHeaders = Collections.emptyMap();

    // stream mode (single connection)
    private Response streamResponse;
    private InputStream stream;
    private long streamRemaining;     // C.LENGTH_UNSET when unknown

    // chunk mode
    private boolean chunkMode;
    private long readPos, endPos;     // endPos exclusive
    private long nextChunkStart;
    private final ArrayDeque<Chunk> chunks = new ArrayDeque<>();
    private ExecutorService pool;
    private int connections;
    private int consumedChunks;

    private ParallelHttpDataSource(OkHttpClient client, String userAgent, Map<String, String> headers) {
        super(true);
        this.client = client;
        this.userAgent = userAgent;
        this.headers = headers;
    }

    // =========================================================================== requests

    private Request buildRequest(String url, long start, long endInclusive) {
        Request.Builder b = new Request.Builder().url(url);
        for (Map.Entry<String, String> e : headers.entrySet()) b.header(e.getKey(), e.getValue());
        b.header("User-Agent", userAgent);
        b.header("Accept-Encoding", "identity");
        if (start > 0 || endInclusive >= 0) {
            b.header("Range", "bytes=" + start + "-" + (endInclusive >= 0 ? endInclusive : ""));
        }
        return b.build();
    }

    private static String hostOf(String url) {
        try {
            String h = Uri.parse(url).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    /** For tests. */
    static void resetLearnedState() {
        HOST_CONNECTIONS.clear();
        RESOLVED.clear();
    }

    private int allowedConnections() {
        Integer v = HOST_CONNECTIONS.get(host);
        return v == null ? DEFAULT_CONNECTIONS : v;
    }

    private void throttleHost() {
        HOST_CONNECTIONS.put(host, 1);
    }

    private HttpDataSource.HttpDataSourceException openError(IOException e) {
        return HttpDataSource.HttpDataSourceException.createForIOException(e, dataSpec,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN);
    }

    // =========================================================================== open

    @Override
    public long open(@NonNull DataSpec spec) throws IOException {
        if (opened || !chunks.isEmpty() || streamResponse != null) close(); // never mix old pieces in
        this.dataSpec = spec;
        this.uri = spec.uri;
        String original = spec.uri.toString();
        transferInitializing(spec);

        Object[] cached = RESOLVED.get(original);
        requestUrl = cached != null && System.currentTimeMillis() - (long) cached[1] < RESOLVED_TTL_MS
                ? (String) cached[0] : original;
        host = hostOf(original);

        long pos = spec.position;
        long len = spec.length;
        connections = allowedConnections();
        boolean wantChunks = connections > 1 && (len == C.LENGTH_UNSET || len > 2L * CHUNK);
        long firstEnd = wantChunks ? pos + FIRST_CHUNK - 1 : (len == C.LENGTH_UNSET ? -1 : pos + len - 1);
        if (wantChunks && len != C.LENGTH_UNSET) firstEnd = Math.min(firstEnd, pos + len - 1);

        Response resp;
        try {
            resp = client.newCall(buildRequest(requestUrl, pos, firstEnd)).execute();
            if (!resp.isSuccessful() && !requestUrl.equals(original) && resp.code() != 416) {
                // the remembered redirect target expired: start again from the original link
                resp.close();
                RESOLVED.remove(original);
                requestUrl = original;
                resp = client.newCall(buildRequest(requestUrl, pos, firstEnd)).execute();
            }
        } catch (IOException e) {
            throw openError(e);
        }
        responseHeaders = resp.headers().toMultimap();
        int code = resp.code();

        if (code == 416) {
            resp.close();
            throw new DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE);
        }
        if (!resp.isSuccessful()) {
            byte[] body = new byte[0];
            try {
                ResponseBody rb = resp.body();
                if (rb != null) body = rb.bytes();
            } catch (Exception ignored) {
            }
            resp.close();
            throw new HttpDataSource.InvalidResponseCodeException(code, resp.message(), null,
                    responseHeaders, spec, body);
        }

        String finalUrl = resp.request().url().toString();
        if (!finalUrl.equals(original)) RESOLVED.put(original, new Object[]{finalUrl, System.currentTimeMillis()});
        requestUrl = finalUrl;

        long total = -1;
        long skipBytes = 0;
        String cr = resp.header("Content-Range");
        if (code == 206 && cr != null) {
            Matcher m = CONTENT_RANGE.matcher(cr);
            if (m.find()) {
                long gotStart = Long.parseLong(m.group(1));
                if (gotStart > pos) {
                    // The server answered with a later part of the file than asked for
                    resp.close();
                    throw openError(new IOException("Server returned the wrong part of the file (" + cr + ")"));
                }
                if (gotStart < pos) skipBytes = pos - gotStart; // earlier part: skip forward below
                if (!"*".equals(m.group(3))) total = Long.parseLong(m.group(3));
            }
        }
        if (skipBytes > 0 && firstEnd >= 0) {
            // bounded request answered from an earlier offset: ask again without an end, then skip
            HOST_CONNECTIONS.put(host, 1);
            resp.close();
            try {
                resp = client.newCall(buildRequest(requestUrl, pos, -1)).execute();
            } catch (IOException e) {
                throw openError(e);
            }
            code = resp.code();
            if (!resp.isSuccessful()) {
                resp.close();
                throw new HttpDataSource.InvalidResponseCodeException(code, resp.message(), null, responseHeaders, spec, new byte[0]);
            }
            skipBytes = 0;
            String cr2 = resp.header("Content-Range");
            Matcher m2 = cr2 == null ? null : CONTENT_RANGE.matcher(cr2);
            if (code == 206 && m2 != null && m2.find()) {
                long gs = Long.parseLong(m2.group(1));
                if (gs > pos) {
                    resp.close();
                    throw openError(new IOException("Server returned the wrong part of the file (" + cr2 + ")"));
                }
                skipBytes = pos - gs;
                if (!"*".equals(m2.group(3))) total = Long.parseLong(m2.group(3));
            }
            wantChunks = false;
        }
        if (total > 0) SIZES.put(original, total);
        else if (code == 200 && pos == 0 && resp.body() != null && resp.body().contentLength() > 0)
            SIZES.put(original, resp.body().contentLength());

        ResponseBody body = resp.body();
        if (body == null) {
            resp.close();
            throw openError(new IOException("Empty response"));
        }

        if (code == 206 && wantChunks && total > 0 && skipBytes == 0) {
            // ---------- parallel pieces ----------
            chunkMode = true;
            readPos = pos;
            endPos = len == C.LENGTH_UNSET ? total : Math.min(total, pos + len);
            long firstEndExclusive = Math.min(endPos, firstEnd + 1);
            Chunk first = new Chunk(pos, firstEndExclusive);
            chunks.add(first);
            nextChunkStart = firstEndExclusive;
            pool = Executors.newFixedThreadPool(DEFAULT_CONNECTIONS, r -> {
                Thread t = new Thread(r, "sf-chunk");
                t.setDaemon(true);
                return t;
            });
            final Response firstResp = resp;
            pool.execute(() -> first.downloadFrom(firstResp));
            schedule();
            opened = true;
            transferStarted(spec);
            return endPos - pos;
        }

        // ---------- single connection ----------
        chunkMode = false;
        streamResponse = resp;
        stream = body.byteStream();
        long contentLength = body.contentLength();
        if ((code == 200 && pos > 0) || skipBytes > 0) {
            // server ignored (part of) the Range header: skip to the wanted position
            HOST_CONNECTIONS.put(host, 1);
            long toSkip = code == 200 ? pos : skipBytes;
            long origLen = contentLength;
            byte[] skipBuf = new byte[64 * 1024];
            try {
                while (toSkip > 0) {
                    int r = stream.read(skipBuf, 0, (int) Math.min(skipBuf.length, toSkip));
                    if (r < 0) throw new DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE);
                    toSkip -= r;
                }
            } catch (IOException e) {
                closeQuietly();
                throw openError(e);
            }
            if (contentLength > 0) contentLength = origLen - (code == 200 ? pos : skipBytes);
            if (skipBytes > 0) wantChunks = false; // continue as one plain stream
        } else if (code == 200 && wantChunks) {
            HOST_CONNECTIONS.put(host, 1); // no range support
        }
        if (len != C.LENGTH_UNSET) streamRemaining = len;
        else if (code == 206 && total > 0) streamRemaining = total - pos;
        else streamRemaining = contentLength >= 0 ? contentLength : C.LENGTH_UNSET;
        if (code == 206 && wantChunks && total <= 0) streamRemaining = C.LENGTH_UNSET;
        // A bounded first request against an unknown-size file: re-open open-ended
        if (code == 206 && wantChunks && total <= 0) {
            closeQuietly();
            try {
                resp = client.newCall(buildRequest(requestUrl, pos, -1)).execute();
            } catch (IOException e) {
                throw openError(e);
            }
            if (!resp.isSuccessful() || resp.body() == null) {
                int c = resp.code();
                resp.close();
                throw new HttpDataSource.InvalidResponseCodeException(c, resp.message(), null, responseHeaders, spec, new byte[0]);
            }
            streamResponse = resp;
            stream = resp.body().byteStream();
            streamRemaining = len != C.LENGTH_UNSET ? len : C.LENGTH_UNSET;
        }
        opened = true;
        transferStarted(spec);
        return streamRemaining;
    }

    // =========================================================================== chunk scheduling

    /** Keeps enough pieces downloading ahead of the reader. Starts small and ramps up. */
    private void schedule() {
        if (!chunkMode || pool == null) return;
        connections = Math.min(connections, allowedConnections());
        int window = Math.min(connections + 1, 2 + consumedChunks);
        if (connections <= 1) window = 2; // sequential, but still one piece ahead
        while (chunks.size() < window && nextChunkStart < endPos) {
            long end = Math.min(endPos, nextChunkStart + CHUNK);
            Chunk c = new Chunk(nextChunkStart, end);
            chunks.add(c);
            nextChunkStart = end;
            pool.execute(c::download);
        }
    }

    private final class Chunk {
        final long start, end;       // end exclusive
        final byte[] buf;
        int filled;                  // guarded by this
        boolean done;
        IOException error;
        volatile boolean cancelled;
        volatile Call call;

        Chunk(long start, long end) {
            this.start = start;
            this.end = end;
            this.buf = new byte[(int) (end - start)];
        }

        void cancel() {
            cancelled = true;
            Call c = call;
            if (c != null) c.cancel();
            synchronized (this) {
                notifyAll();
            }
        }

        void downloadFrom(Response first) {
            try {
                readBody(first);
                finish(null);
            } catch (IOException e) {
                if (cancelled) { finish(e); return; }
                download(); // resume with new requests
            }
        }

        void download() {
            IOException last = null;
            for (int attempt = 0; attempt < CHUNK_ATTEMPTS && !cancelled; attempt++) {
                int have;
                synchronized (this) { have = filled; }
                if (start + have >= end) { finish(null); return; }
                try {
                    Call c = client.newCall(buildRequest(requestUrl, start + have, end - 1));
                    call = c;
                    try (Response r = c.execute()) {
                        if (r.code() == 429 || r.code() == 503 || r.code() == 403 || r.code() == 509) {
                            throttleHost();
                            last = new IOException("HTTP " + r.code() + " for piece");
                            sleep(600L * (attempt + 1));
                            continue;
                        }
                        String pcr = r.header("Content-Range");
                        if (r.code() == 206 && pcr != null) {
                            Matcher pm = CONTENT_RANGE.matcher(pcr);
                            long ps = pm.find() ? Long.parseLong(pm.group(1)) : start + have;
                            if (ps > start + have) {
                                last = new IOException("Wrong piece returned (" + pcr + ")");
                                throttleHost();
                                sleep(400L * (attempt + 1));
                                continue;
                            }
                            if (ps < start + have && r.body() != null) {
                                // answered from earlier in the file: skip forward to where we need it
                                throttleHost();
                                long skip = start + have - ps;
                                InputStream in = r.body().byteStream();
                                byte[] tmp = new byte[64 * 1024];
                                while (skip > 0 && !cancelled) {
                                    int k = in.read(tmp, 0, (int) Math.min(tmp.length, skip));
                                    if (k < 0) throw new IOException("Piece ended early");
                                    skip -= k;
                                }
                            }
                        }
                        if (r.code() != 206) {
                            if (r.code() == 200) throttleHost();
                            last = new IOException("HTTP " + r.code() + " for piece");
                            sleep(400L * (attempt + 1));
                            continue;
                        }
                        readBody(r);
                    }
                    finish(null);
                    return;
                } catch (IOException e) {
                    last = e;
                    if (cancelled) break;
                    sleep(300L * (attempt + 1));
                }
            }
            finish(last != null ? last : new InterruptedIOException("cancelled"));
        }

        private void readBody(Response r) throws IOException {
            ResponseBody b = r.body();
            if (b == null) throw new IOException("Empty piece");
            try (InputStream in = b.byteStream()) {
                while (!cancelled) {
                    int off;
                    synchronized (this) { off = filled; }
                    if (off >= buf.length) break;
                    int n = in.read(buf, off, buf.length - off);
                    if (n < 0) {
                        synchronized (this) { if (filled < buf.length) throw new IOException("Piece ended early"); }
                        break;
                    }
                    TOTAL_BYTES.addAndGet(n);
                    synchronized (this) {
                        filled += n;
                        notifyAll();
                    }
                }
            } finally {
                r.close();
            }
            if (cancelled) throw new InterruptedIOException("cancelled");
        }

        synchronized void finish(IOException e) {
            if (filled >= buf.length) { done = true; error = null; }
            else error = e != null ? e : new IOException("Piece incomplete");
            notifyAll();
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    // =========================================================================== read

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (!chunkMode) return readStream(buffer, offset, length);

        if (readPos >= endPos) return C.RESULT_END_OF_INPUT;
        Chunk c = chunks.peekFirst();
        while (c != null && readPos >= c.end) { // safety: drop pieces already read past
            chunks.pollFirst();
            c = chunks.peekFirst();
        }
        if (c == null) {
            schedule();
            c = chunks.peekFirst();
        }
        if (c == null) return C.RESULT_END_OF_INPUT;
        if (readPos < c.start) throw HttpDataSource.HttpDataSourceException.createForIOException(
                new IOException("Internal: read position " + readPos + " before piece " + c.start), dataSpec,
                HttpDataSource.HttpDataSourceException.TYPE_READ);
        int rel = (int) (readPos - c.start);
        int n;
        synchronized (c) {
            while (c.filled <= rel && c.error == null && !c.done) {
                try {
                    c.wait(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
            }
            if (c.filled <= rel) {
                IOException e = c.error != null ? c.error : new IOException("Piece failed (read " + readPos
                        + ", piece " + c.start + "-" + c.end + ", filled " + c.filled + ", done " + c.done + ")");
                throw HttpDataSource.HttpDataSourceException.createForIOException(e, dataSpec,
                        HttpDataSource.HttpDataSourceException.TYPE_READ);
            }
            n = Math.min(length, c.filled - rel);
            System.arraycopy(c.buf, rel, buffer, offset, n);
        }
        readPos += n;
        if (readPos >= c.end) {
            chunks.pollFirst();
            consumedChunks++;
            schedule();
        }
        bytesTransferred(n);
        return n;
    }

    private int readStream(byte[] buffer, int offset, int length) throws IOException {
        if (streamRemaining == 0) return C.RESULT_END_OF_INPUT;
        int want = streamRemaining == C.LENGTH_UNSET ? length : (int) Math.min(length, streamRemaining);
        int n;
        try {
            n = stream.read(buffer, offset, want);
        } catch (IOException e) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(e, dataSpec,
                    HttpDataSource.HttpDataSourceException.TYPE_READ);
        }
        if (n < 0) return C.RESULT_END_OF_INPUT;
        if (streamRemaining != C.LENGTH_UNSET) streamRemaining -= n;
        TOTAL_BYTES.addAndGet(n);
        bytesTransferred(n);
        return n;
    }

    // =========================================================================== misc

    @Nullable
    @Override
    public Uri getUri() {
        return uri;
    }

    @NonNull
    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return responseHeaders;
    }

    private void closeQuietly() {
        try {
            if (stream != null) stream.close();
        } catch (Exception ignored) {
        }
        if (streamResponse != null) streamResponse.close();
        stream = null;
        streamResponse = null;
    }

    @Override
    public void close() {
        closeQuietly();
        List<Chunk> all = new ArrayList<>(chunks);
        for (Chunk c : all) c.cancel();
        chunks.clear();
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
        chunkMode = false;
        consumedChunks = 0;
        if (opened) {
            opened = false;
            transferEnded();
        }
    }
}
