package com.github.tvbox.osc.server;

import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.OkGoHelper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fi.iki.elonen.NanoHTTPD;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Concurrent HTTP Range streamer for direct video files (mp4/mkv/etc.) backed by SlabPool.
 */
public class RangeStreamer {
    public static final int CHUNK_SIZE = 1024 * 1024; // 1 MB per concurrent Range chunk
    private static final int IO_BUF_SIZE = 64 * 1024;
    private static final Pattern RANGE_REQ_PATTERN = Pattern.compile("bytes=(\\d*)-(\\d*)");
    private static final Pattern CONTENT_RANGE_PATTERN = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)");

    public static class ByteRange {
        public final long start;
        public final long end;

        public ByteRange(long start, long end) {
            this.start = start;
            this.end = end;
        }

        public long length() {
            return end - start + 1;
        }
    }

    /**
     * Parses HTTP Range header against totalLength. Returns null if invalid/unsatisfiable.
     */
    public static ByteRange parseRangeHeader(String rangeHeader, long totalLength) {
        if (totalLength <= 0) return null;
        if (rangeHeader == null || rangeHeader.trim().isEmpty()) {
            return new ByteRange(0, totalLength - 1);
        }
        Matcher m = RANGE_REQ_PATTERN.matcher(rangeHeader.trim());
        if (!m.find()) {
            return new ByteRange(0, totalLength - 1);
        }
        String startStr = m.group(1);
        String endStr = m.group(2);
        try {
            long start;
            long end;
            if (startStr.isEmpty() && !endStr.isEmpty()) {
                long suffix = Long.parseLong(endStr);
                if (suffix <= 0) return null;
                start = Math.max(0, totalLength - suffix);
                end = totalLength - 1;
            } else {
                start = startStr.isEmpty() ? 0 : Long.parseLong(startStr);
                end = endStr.isEmpty() ? totalLength - 1 : Long.parseLong(endStr);
            }
            if (start < 0 || start >= totalLength) return null;
            if (end >= totalLength) end = totalLength - 1;
            if (end < start) return null;
            return new ByteRange(start, end);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Plans fixed-size chunk ranges covering [start, end] inclusive.
     */
    public static List<ByteRange> planChunks(long start, long end, int chunkSize) {
        List<ByteRange> chunks = new ArrayList<>();
        if (chunkSize <= 0 || start < 0 || end < start) {
            return chunks;
        }
        long pos = start;
        while (pos <= end) {
            long chunkEnd = Math.min(end, pos + chunkSize - 1L);
            chunks.add(new ByteRange(pos, chunkEnd));
            pos = chunkEnd + 1L;
        }
        return chunks;
    }

    public static long parseTotalLengthFromContentRange(String contentRange) {
        if (contentRange == null) return -1;
        Matcher m = CONTENT_RANGE_PATTERN.matcher(contentRange.trim());
        if (m.find() && !"*".equals(m.group(3))) {
            try {
                return Long.parseLong(m.group(3));
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    private final String sid;
    private final String url;
    private final Map<String, String> headers;
    private final int threads;
    private final SlabPool slabPool;
    private volatile boolean probed = false;
    private volatile boolean rangeSupported = false;
    private volatile long totalLength = -1;
    private volatile String contentType = "video/mp4";
    private volatile boolean closed = false;

    public RangeStreamer(String sid, String url, Map<String, String> headers, int threads, SlabPool slabPool) {
        this.sid = sid;
        this.url = url;
        this.headers = headers != null ? headers : Collections.emptyMap();
        this.threads = Math.max(1, threads);
        this.slabPool = slabPool;
    }

    public NanoHTTPD.Response serve(NanoHTTPD.IHTTPSession session) {
        if (closed) {
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.INTERNAL_ERROR, NanoHTTPD.MIME_PLAINTEXT, "Session closed");
        }
        probeIfNeeded();
        String rangeHeader = session.getHeaders().get("range");
        if (!rangeSupported || totalLength <= 0) {
            return passthrough(rangeHeader);
        }

        ByteRange reqRange = parseRangeHeader(rangeHeader, totalLength);
        if (reqRange == null) {
            NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.RANGE_NOT_SATISFIABLE, NanoHTTPD.MIME_PLAINTEXT, "Range Not Satisfiable");
            resp.addHeader("Content-Range", "bytes */" + totalLength);
            return resp;
        }

        boolean isPartial = rangeHeader != null && !rangeHeader.trim().isEmpty();
        InputStream stream = new ConcurrentRangeInputStream(reqRange.start, reqRange.end);
        NanoHTTPD.Response.Status status = isPartial
                ? NanoHTTPD.Response.Status.PARTIAL_CONTENT
                : NanoHTTPD.Response.Status.OK;
        NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(status, contentType, stream, reqRange.length());
        resp.addHeader("Accept-Ranges", "bytes");
        if (isPartial) {
            resp.addHeader("Content-Range", "bytes " + reqRange.start + "-" + reqRange.end + "/" + totalLength);
        }
        return resp;
    }

    private synchronized void probeIfNeeded() {
        if (probed || closed) return;
        probed = true;
        Response resp = null;
        try {
            OkHttpClient client = OkGoHelper.getDefaultClient();
            Request.Builder rb = buildBaseRequest(url).header("Range", "bytes=0-0");
            resp = client.newCall(rb.build()).execute();
            String ct = resp.header("Content-Type");
            if (ct != null && !ct.isEmpty()) {
                contentType = ct;
            }
            if (resp.code() == 206) {
                long total = parseTotalLengthFromContentRange(resp.header("Content-Range"));
                if (total > 0) {
                    rangeSupported = true;
                    totalLength = total;
                }
            }
        } catch (Throwable t) {
            LOG.e("BufferProxy[" + sid + "] range probe failed url=" + url + " err=" + t.getMessage());
        } finally {
            if (resp != null) resp.close();
        }
    }

    private NanoHTTPD.Response passthrough(String rangeHeader) {
        try {
            OkHttpClient client = OkGoHelper.getDefaultClient();
            Request.Builder rb = buildBaseRequest(url);
            if (rangeHeader != null && !rangeHeader.isEmpty()) {
                rb.header("Range", rangeHeader);
            }
            Response resp = client.newCall(rb.build()).execute();
            if (!resp.isSuccessful() || resp.body() == null) {
                int code = resp.code();
                resp.close();
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, NanoHTTPD.MIME_PLAINTEXT, "Upstream HTTP " + code);
            }
            String ct = resp.header("Content-Type");
            if (ct == null || ct.isEmpty()) ct = contentType;
            long len = resp.body().contentLength();
            NanoHTTPD.Response.Status st = resp.code() == 206
                    ? NanoHTTPD.Response.Status.PARTIAL_CONTENT
                    : NanoHTTPD.Response.Status.OK;
            NanoHTTPD.Response out = len > 0
                    ? NanoHTTPD.newFixedLengthResponse(st, ct, resp.body().byteStream(), len)
                    : NanoHTTPD.newChunkedResponse(st, ct, resp.body().byteStream());
            String cr = resp.header("Content-Range");
            if (cr != null) out.addHeader("Content-Range", cr);
            String ar = resp.header("Accept-Ranges");
            if (ar != null) out.addHeader("Accept-Ranges", ar);
            return out;
        } catch (IOException e) {
            LOG.e("BufferProxy[" + sid + "] passthrough failed url=" + url + " err=" + e.getMessage());
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, NanoHTTPD.MIME_PLAINTEXT, "Bad Gateway");
        }
    }

    private Request.Builder buildBaseRequest(String targetUrl) {
        Request.Builder rb = new Request.Builder().url(targetUrl);
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                String k = entry.getKey();
                if (!"Range".equalsIgnoreCase(k) && !"Host".equalsIgnoreCase(k)) {
                    rb.header(k, entry.getValue());
                }
            }
        }
        return rb;
    }

    public void close() {
        closed = true;
    }

    /**
     * Sliding-window concurrent Range InputStream: keeps at most N chunks in SlabPool and
     * releases each chunk immediately once consumed.
     */
    private class ConcurrentRangeInputStream extends InputStream {
        private final long rangeEnd;
        private final ExecutorService pool;
        private final LinkedBlockingQueue<Future<SlabPool.SlabBuffer>> queue;
        private long nextSubmitPos;
        private SlabPool.SlabBuffer currentBuf = null;
        private InputStream currentStream = null;
        private volatile boolean streamClosed = false;

        ConcurrentRangeInputStream(long start, long end) {
            this.rangeEnd = end;
            this.nextSubmitPos = start;
            this.pool = Executors.newFixedThreadPool(threads);
            this.queue = new LinkedBlockingQueue<>();
            fillWindow();
        }

        private void fillWindow() {
            while (!streamClosed && !closed && nextSubmitPos <= rangeEnd && queue.size() < threads) {
                final long chunkStart = nextSubmitPos;
                final long chunkEnd = Math.min(rangeEnd, chunkStart + CHUNK_SIZE - 1L);
                nextSubmitPos = chunkEnd + 1L;
                Future<SlabPool.SlabBuffer> future = pool.submit(new Callable<SlabPool.SlabBuffer>() {
                    @Override
                    public SlabPool.SlabBuffer call() throws Exception {
                        return downloadChunk(chunkStart, chunkEnd);
                    }
                });
                queue.offer(future);
            }
        }

        private SlabPool.SlabBuffer downloadChunk(long start, long end) throws IOException {
            for (int attempt = 0; attempt < 2; attempt++) {
                if (streamClosed || closed) return null;
                List<byte[]> slabs = new ArrayList<>();
                Response resp = null;
                try {
                    OkHttpClient client = OkGoHelper.getDefaultClient();
                    Request req = buildBaseRequest(url)
                            .header("Range", "bytes=" + start + "-" + end)
                            .build();
                    resp = client.newCall(req).execute();
                    if (!resp.isSuccessful() || resp.body() == null) {
                        continue;
                    }
                    InputStream is = resp.body().byteStream();
                    byte[] ioBuf = new byte[IO_BUF_SIZE];
                    int total = 0;
                    byte[] curSlab = null;
                    int curOffset = 0;
                    int read;
                    while ((read = is.read(ioBuf)) != -1) {
                        if (streamClosed || closed) {
                            slabPool.releaseAll(slabs);
                            return null;
                        }
                        int srcPos = 0;
                        while (srcPos < read) {
                            if (curSlab == null || curOffset >= curSlab.length) {
                                curSlab = slabPool.acquire(10000);
                                if (curSlab == null) {
                                    slabPool.releaseAll(slabs);
                                    throw new IOException("SlabPool exhausted");
                                }
                                slabs.add(curSlab);
                                curOffset = 0;
                            }
                            int copy = Math.min(read - srcPos, curSlab.length - curOffset);
                            System.arraycopy(ioBuf, srcPos, curSlab, curOffset, copy);
                            curOffset += copy;
                            srcPos += copy;
                            total += copy;
                        }
                    }
                    return new SlabPool.SlabBuffer(slabPool, slabs, total);
                } catch (Throwable t) {
                    slabPool.releaseAll(slabs);
                    if (attempt == 1) {
                        throw new IOException("Chunk " + start + "-" + end + " failed: " + t.getMessage(), t);
                    }
                } finally {
                    if (resp != null) resp.close();
                }
            }
            return null;
        }

        private boolean advanceChunk() throws IOException {
            releaseCurrent();
            if (streamClosed || closed) return false;
            fillWindow();
            Future<SlabPool.SlabBuffer> next = queue.poll();
            if (next == null) return false;
            fillWindow();
            try {
                SlabPool.SlabBuffer buf = next.get();
                if (buf == null || buf.size() <= 0) return false;
                currentBuf = buf;
                currentStream = buf.openStream();
                return true;
            } catch (Throwable t) {
                throw new IOException("Failed reading concurrent chunk", t);
            }
        }

        private void releaseCurrent() {
            if (currentStream != null) {
                try {
                    currentStream.close();
                } catch (IOException ignored) {
                }
                currentStream = null;
            }
            if (currentBuf != null) {
                currentBuf.release();
                currentBuf = null;
            }
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n == -1 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            while (!streamClosed && !closed) {
                if (currentStream == null && !advanceChunk()) {
                    return -1;
                }
                int n = currentStream.read(b, off, len);
                if (n != -1) {
                    return n;
                }
                if (!advanceChunk()) {
                    return -1;
                }
            }
            return -1;
        }

        @Override
        public void close() {
            if (streamClosed) return;
            streamClosed = true;
            releaseCurrent();
            Future<SlabPool.SlabBuffer> f;
            while ((f = queue.poll()) != null) {
                if (f.isDone() && !f.isCancelled()) {
                    try {
                        SlabPool.SlabBuffer buf = f.get();
                        if (buf != null) buf.release();
                    } catch (Throwable ignored) {
                    }
                } else {
                    f.cancel(true);
                }
            }
            pool.shutdownNow();
        }
    }
}
