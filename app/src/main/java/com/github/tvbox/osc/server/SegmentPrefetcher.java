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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import fi.iki.elonen.NanoHTTPD;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Concurrent HLS segment prefetcher backed purely by SlabPool (zero disk writes).
 */
public class SegmentPrefetcher {
    private static final int MAX_SINGLE_SEGMENT_BYTES = 24 * 1024 * 1024;
    private static final int IO_BUF_SIZE = 64 * 1024;

    private final String sid;
    private final int threads;
    private final SlabPool slabPool;
    private final Map<String, String> headers;
    private final List<String> segmentUrls;
    private final ExecutorService executor;

    private final ConcurrentHashMap<Integer, SlabPool.SlabBuffer> cachedSegments = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Future<SlabPool.SlabBuffer>> inflight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Call> activeCalls = new ConcurrentHashMap<>();
    private volatile int lastRequestedIndex = -1;
    private volatile boolean closed = false;

    public SegmentPrefetcher(String sid, int threads, SlabPool slabPool,
                             Map<String, String> headers, List<String> segmentUrls) {
        this.sid = sid;
        this.threads = Math.max(1, threads);
        this.slabPool = slabPool;
        this.headers = headers != null ? headers : Collections.emptyMap();
        this.segmentUrls = segmentUrls;
        this.executor = Executors.newFixedThreadPool(this.threads);
    }

    public NanoHTTPD.Response serveSegment(int index) {
        if (closed || index < 0 || index >= segmentUrls.size()) {
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "Segment not found");
        }

        int prev = lastRequestedIndex;
        lastRequestedIndex = index;

        // Detect seek outside prefetch window: cancel stale inflight tasks & reclaim old slabs.
        if (prev >= 0 && (index < prev || index > prev + threads + 2)) {
            cancelOutsideWindow(index, index + threads);
        }
        evictBefore(index - 1);

        // Schedule prefetch for upcoming segments i+1 .. i+N.
        int prefetchEnd = Math.min(segmentUrls.size() - 1, index + threads);
        for (int next = index + 1; next <= prefetchEnd; next++) {
            schedulePrefetch(next);
        }

        SlabPool.SlabBuffer ready = cachedSegments.get(index);
        if (ready != null && !ready.isReleased()) {
            return buildSlabResponse(ready);
        }

        Future<SlabPool.SlabBuffer> future = inflight.get(index);
        if (future != null) {
            try {
                SlabPool.SlabBuffer buf = future.get(20, TimeUnit.SECONDS);
                if (buf != null && !buf.isReleased()) {
                    return buildSlabResponse(buf);
                }
            } catch (Throwable t) {
                LOG.e("BufferProxy[" + sid + "] seg=" + index + " wait failed: " + t.getMessage());
            }
        }

        // Urgent fetch for the currently requested segment; fallback to direct stream if pool is full or segment > 24MB.
        SlabPool.SlabBuffer fetched = fetchIntoSlabs(index, true);
        if (fetched != null && !fetched.isReleased()) {
            SlabPool.SlabBuffer old = cachedSegments.put(index, fetched);
            if (old != null && old != fetched) {
                old.release();
            }
            return buildSlabResponse(fetched);
        }

        return passthroughStream(index);
    }

    private NanoHTTPD.Response buildSlabResponse(SlabPool.SlabBuffer buf) {
        NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "video/MP2T", buf.openStream(), buf.size());
        resp.addHeader("Accept-Ranges", "none");
        return resp;
    }

    private void schedulePrefetch(final int index) {
        if (closed || cachedSegments.containsKey(index) || inflight.containsKey(index)) {
            return;
        }
        Future<SlabPool.SlabBuffer> task = executor.submit(new Callable<SlabPool.SlabBuffer>() {
            @Override
            public SlabPool.SlabBuffer call() {
                try {
                    if (closed || index < lastRequestedIndex - 1) {
                        return null;
                    }
                    SlabPool.SlabBuffer buf = fetchIntoSlabs(index, false);
                    if (buf != null) {
                        if (closed || index < lastRequestedIndex - 1) {
                            buf.release();
                            return null;
                        }
                        SlabPool.SlabBuffer prev = cachedSegments.put(index, buf);
                        if (prev != null && prev != buf) {
                            prev.release();
                        }
                    }
                    return buf;
                } finally {
                    inflight.remove(index);
                }
            }
        });
        inflight.put(index, task);
    }

    private SlabPool.SlabBuffer fetchIntoSlabs(int index, boolean urgent) {
        String url = segmentUrls.get(index);
        for (int attempt = 0; attempt < 2; attempt++) {
            if (closed) return null;
            Call call = null;
            List<byte[]> slabs = new ArrayList<>();
            try {
                OkHttpClient client = OkGoHelper.getDefaultClient();
                Request req = buildRequest(url);
                call = client.newCall(req);
                activeCalls.put(index, call);
                Response resp = call.execute();
                try {
                    if (!resp.isSuccessful() || resp.body() == null) {
                        LOG.e("BufferProxy[" + sid + "] seg=" + index + " HTTP " + resp.code() + " url=" + url);
                        continue;
                    }
                    ResponseBody body = resp.body();
                    long contentLength = body.contentLength();
                    if (contentLength > MAX_SINGLE_SEGMENT_BYTES) {
                        return null; // Caller will fallback to direct passthrough stream
                    }
                    InputStream is = body.byteStream();
                    byte[] ioBuf = new byte[IO_BUF_SIZE];
                    int total = 0;
                    byte[] curSlab = null;
                    int curOffset = 0;

                    int read;
                    while ((read = is.read(ioBuf)) != -1) {
                        if (closed) {
                            slabPool.releaseAll(slabs);
                            return null;
                        }
                        if (total + read > MAX_SINGLE_SEGMENT_BYTES) {
                            slabPool.releaseAll(slabs);
                            return null;
                        }
                        int srcPos = 0;
                        while (srcPos < read) {
                            if (curSlab == null || curOffset >= curSlab.length) {
                                curSlab = acquireSlabForSegment(index, urgent);
                                if (curSlab == null) {
                                    slabPool.releaseAll(slabs);
                                    return null;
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
                } finally {
                    resp.close();
                }
            } catch (Throwable t) {
                slabPool.releaseAll(slabs);
                if (!closed) {
                    LOG.e("BufferProxy[" + sid + "] seg=" + index + " attempt=" + (attempt + 1)
                            + " url=" + url + " err=" + t.getMessage());
                }
            } finally {
                if (call != null) {
                    activeCalls.remove(index, call);
                }
            }
        }
        return null;
    }

    private byte[] acquireSlabForSegment(int index, boolean urgent) throws InterruptedException {
        byte[] slab = slabPool.tryAcquire();
        if (slab != null) return slab;

        if (urgent) {
            evictFarthestPrefetch(index);
            slab = slabPool.tryAcquire();
            if (slab != null) return slab;
            return slabPool.acquire(1500);
        } else {
            // Backpressure for background prefetchers: wait until player consumes and releases slabs.
            return slabPool.acquire(15000);
        }
    }

    private NanoHTTPD.Response passthroughStream(int index) {
        String url = segmentUrls.get(index);
        try {
            OkHttpClient client = OkGoHelper.getDefaultClient();
            Response resp = client.newCall(buildRequest(url)).execute();
            if (!resp.isSuccessful() || resp.body() == null) {
                int code = resp.code();
                resp.close();
                LOG.e("BufferProxy[" + sid + "] passthrough seg=" + index + " HTTP " + code + " url=" + url);
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.INTERNAL_ERROR, NanoHTTPD.MIME_PLAINTEXT, "Upstream HTTP " + code);
            }
            long len = resp.body().contentLength();
            InputStream stream = resp.body().byteStream();
            if (len > 0) {
                return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "video/MP2T", stream, len);
            }
            return NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, "video/MP2T", stream);
        } catch (IOException e) {
            LOG.e("BufferProxy[" + sid + "] passthrough seg=" + index + " url=" + url + " err=" + e.getMessage());
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, NanoHTTPD.MIME_PLAINTEXT, "Bad Gateway");
        }
    }

    private Request buildRequest(String url) {
        Request.Builder builder = new Request.Builder().url(url);
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                builder.header(entry.getKey(), entry.getValue());
            }
        }
        return builder.build();
    }

    private void evictBefore(int threshold) {
        for (Integer key : new ArrayList<>(cachedSegments.keySet())) {
            if (key < threshold) {
                SlabPool.SlabBuffer removed = cachedSegments.remove(key);
                if (removed != null) {
                    removed.release();
                }
            }
        }
    }

    private void evictFarthestPrefetch(int currentIndex) {
        int farthestKey = -1;
        for (Integer key : cachedSegments.keySet()) {
            if (key > currentIndex && key > farthestKey) {
                farthestKey = key;
            }
        }
        if (farthestKey >= 0) {
            SlabPool.SlabBuffer removed = cachedSegments.remove(farthestKey);
            if (removed != null) {
                removed.release();
            }
        }
    }

    private void cancelOutsideWindow(int windowStart, int windowEnd) {
        for (Integer key : new ArrayList<>(inflight.keySet())) {
            if (key < windowStart || key > windowEnd) {
                Future<SlabPool.SlabBuffer> f = inflight.remove(key);
                if (f != null) f.cancel(true);
                Call c = activeCalls.remove(key);
                if (c != null) c.cancel();
            }
        }
        for (Integer key : new ArrayList<>(cachedSegments.keySet())) {
            if (key < windowStart - 1 || key > windowEnd) {
                SlabPool.SlabBuffer buf = cachedSegments.remove(key);
                if (buf != null) buf.release();
            }
        }
    }

    public void close() {
        closed = true;
        for (Call c : activeCalls.values()) {
            try {
                c.cancel();
            } catch (Throwable ignored) {
            }
        }
        activeCalls.clear();
        for (Future<?> f : inflight.values()) {
            f.cancel(true);
        }
        inflight.clear();
        executor.shutdownNow();
        for (SlabPool.SlabBuffer buf : cachedSegments.values()) {
            buf.release();
        }
        cachedSegments.clear();
    }
}
