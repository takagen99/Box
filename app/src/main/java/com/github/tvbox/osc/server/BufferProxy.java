package com.github.tvbox.osc.server;

import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.OkGoHelper;
import com.orhanobut.hawk.Hawk;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import fi.iki.elonen.NanoHTTPD;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Local in-memory concurrent buffer proxy mounted at /buffer/<sid>/...
 * Accelerates System MediaPlayer, IJK, and ExoPlayer transparently with zero disk writes.
 */
public class BufferProxy {
    private static final SlabPool SLAB_POOL = new SlabPool();
    private static final AtomicLong SID_GEN = new AtomicLong(1);
    private static volatile ProxySession currentSession = null;

    private static class ProxySession {
        final String sid;
        final String originUrl;
        final String purifiedM3u8;
        final Map<String, String> headers;
        final int threads;
        final boolean isHlsHint;
        final String localPrefix;

        volatile List<String> variantUrls = Collections.emptyList();
        final ConcurrentHashMap<String, SegmentPrefetcher> prefetchers = new ConcurrentHashMap<>();
        volatile RangeStreamer rangeStreamer = null;

        ProxySession(String sid, String originUrl, String purifiedM3u8,
                     Map<String, String> headers, int threads, boolean isHlsHint, String localPrefix) {
            this.sid = sid;
            this.originUrl = originUrl;
            this.purifiedM3u8 = purifiedM3u8;
            this.headers = headers;
            this.threads = threads;
            this.isHlsHint = isHlsHint;
            this.localPrefix = localPrefix;
        }

        void close() {
            for (SegmentPrefetcher p : prefetchers.values()) {
                p.close();
            }
            prefetchers.clear();
            RangeStreamer rs = rangeStreamer;
            if (rs != null) {
                rs.close();
                rangeStreamer = null;
            }
        }
    }

    /**
     * Pure URL rewrite on UI thread; never performs network I/O.
     */
    public static String wrap(String url, Map<String, String> headers, int playerType) {
        if (url == null || url.isEmpty()) return url;
        int threads = Hawk.get(HawkConfig.PLAY_BUFFER_THREADS, 4);
        if (threads <= 0) return url;
        if (playerType != 0 && playerType != 1 && playerType != 2) return url;

        String lower = url.toLowerCase();
        if (lower.startsWith("rtsp://") || lower.startsWith("rtmp://")
                || lower.startsWith("file://") || lower.startsWith("data:")
                || lower.contains(".mpd") || lower.contains("type=mpd")) {
            return url;
        }

        String localBase = ControlManager.get().getAddress(true);
        boolean isPurifiedM3u8 = url.equals(localBase + "m3u8")
                || url.matches("^http://127\\.0\\.0\\.1:\\d+/m3u8$");

        if (!isPurifiedM3u8 && !(lower.startsWith("http://") || lower.startsWith("https://"))) {
            return url;
        }
        if (!isPurifiedM3u8 && (lower.startsWith("http://127.0.0.1") || lower.startsWith("http://localhost"))) {
            return url;
        }

        boolean isHls = isPurifiedM3u8 || lower.contains(".m3u8") || lower.contains("m3u8");
        if (!isHls && playerType == 1 && Hawk.get(HawkConfig.IJK_CACHE_PLAY, false)
                && (lower.contains(".mp4") || lower.contains(".mkv") || lower.contains(".avi"))) {
            return url;
        }

        String purifiedContent = isPurifiedM3u8 ? RemoteServer.m3u8Content : null;
        if (isPurifiedM3u8 && (purifiedContent == null || purifiedContent.isEmpty())) {
            return url;
        }

        Map<String, String> headerCopy = headers != null ? new HashMap<>(headers) : Collections.<String, String>emptyMap();
        String sid = String.valueOf(SID_GEN.getAndIncrement());
        String localPrefix = localBase + "buffer/" + sid + "/";
        ProxySession next = new ProxySession(sid, url, purifiedContent, headerCopy, threads, isHls, localPrefix);

        ProxySession old = currentSession;
        currentSession = next;
        if (old != null) {
            old.close();
        }

        if (isHls) {
            return localPrefix + "index.m3u8";
        }
        return localPrefix + "video" + extractExtension(url);
    }

    private static String extractExtension(String url) {
        String path = url;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int slash = path.lastIndexOf('/');
        String file = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = file.lastIndexOf('.');
        if (dot >= 0 && dot < file.length() - 1) {
            String ext = file.substring(dot);
            if (ext.length() <= 6 && ext.matches("\\.[a-zA-Z0-9]+")) {
                return ext;
            }
        }
        return ".mp4";
    }

    public static NanoHTTPD.Response handle(NanoHTTPD.IHTTPSession session) {
        String uri = session.getUri();
        if (uri == null || !uri.startsWith("/buffer/")) {
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "Not Found");
        }
        String rest = uri.substring("/buffer/".length());
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "Bad Path");
        }
        String sid = rest.substring(0, slash);
        String subPath = rest.substring(slash + 1);

        ProxySession ps = currentSession;
        if (ps == null || !ps.sid.equals(sid)) {
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "Session Expired");
        }

        if (subPath.equals("index.m3u8")) {
            return handlePlaylist(ps, "main", ps.originUrl, ps.purifiedM3u8, ps.localPrefix);
        }
        if (subPath.startsWith("seg/") && subPath.endsWith(".ts")) {
            return handleSegment(ps, "main", subPath.substring(4, subPath.length() - 3));
        }
        if (subPath.startsWith("v/")) {
            // Format: v/<idx>/index.m3u8 or v/<idx>/seg/<i>.ts
            String vRest = subPath.substring(2);
            int vSlash = vRest.indexOf('/');
            if (vSlash > 0) {
                String vIdxStr = vRest.substring(0, vSlash);
                String vTail = vRest.substring(vSlash + 1);
                try {
                    int vIdx = Integer.parseInt(vIdxStr);
                    if (vIdx >= 0 && vIdx < ps.variantUrls.size()) {
                        String variantKey = "v" + vIdx;
                        if (vTail.equals("index.m3u8")) {
                            return handlePlaylist(ps, variantKey, ps.variantUrls.get(vIdx), null,
                                    ps.localPrefix + "v/" + vIdx + "/");
                        }
                        if (vTail.startsWith("seg/") && vTail.endsWith(".ts")) {
                            return handleSegment(ps, variantKey, vTail.substring(4, vTail.length() - 3));
                        }
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "Invalid Variant");
        }
        if (subPath.startsWith("video")) {
            return handleDirectFile(ps, session);
        }
        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "Not Found");
    }

    private static NanoHTTPD.Response handlePlaylist(ProxySession ps, String key, String playlistUrl,
                                                     String preloadedContent, String prefix) {
        String raw = preloadedContent;
        String effectiveBaseUrl = playlistUrl;
        if (raw == null) {
            Response resp = null;
            try {
                OkHttpClient client = OkGoHelper.getDefaultClient();
                Request.Builder rb = new Request.Builder().url(playlistUrl);
                for (Map.Entry<String, String> e : ps.headers.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) rb.header(e.getKey(), e.getValue());
                }
                resp = client.newCall(rb.build()).execute();
                if (!resp.isSuccessful() || resp.body() == null) {
                    int code = resp.code();
                    return NanoHTTPD.newFixedLengthResponse(
                            NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, NanoHTTPD.MIME_PLAINTEXT, "Playlist HTTP " + code);
                }
                effectiveBaseUrl = resp.request().url().toString();
                raw = resp.body().string();
            } catch (Throwable t) {
                LOG.e("BufferProxy[" + ps.sid + "] playlist failed url=" + playlistUrl + " err=" + t.getMessage());
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, NanoHTTPD.MIME_PLAINTEXT, "Playlist Fetch Failed");
            } finally {
                if (resp != null) resp.close();
            }
        }

        HlsPlaylistRewriter.RewriteResult rewritten = HlsPlaylistRewriter.rewrite(raw, effectiveBaseUrl, prefix);
        if (rewritten.isMaster) {
            ps.variantUrls = rewritten.variantUrls;
        } else if (!rewritten.isLive && !rewritten.segmentUrls.isEmpty()) {
            SegmentPrefetcher prefetcher = new SegmentPrefetcher(
                    ps.sid, ps.threads, SLAB_POOL, ps.headers, rewritten.segmentUrls);
            SegmentPrefetcher old = ps.prefetchers.put(key, prefetcher);
            if (old != null) old.close();
        }
        return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "application/vnd.apple.mpegurl", rewritten.content);
    }

    private static NanoHTTPD.Response handleSegment(ProxySession ps, String key, String idxStr) {
        SegmentPrefetcher prefetcher = ps.prefetchers.get(key);
        if (prefetcher == null) {
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "No Prefetcher");
        }
        try {
            int idx = Integer.parseInt(idxStr);
            return prefetcher.serveSegment(idx);
        } catch (NumberFormatException e) {
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, NanoHTTPD.MIME_PLAINTEXT, "Bad Index");
        }
    }

    private static NanoHTTPD.Response handleDirectFile(ProxySession ps, NanoHTTPD.IHTTPSession session) {
        RangeStreamer rs = ps.rangeStreamer;
        if (rs == null) {
            synchronized (ps) {
                rs = ps.rangeStreamer;
                if (rs == null) {
                    rs = new RangeStreamer(ps.sid, ps.originUrl, ps.headers, ps.threads, SLAB_POOL);
                    ps.rangeStreamer = rs;
                }
            }
        }
        return rs.serve(session);
    }

    public static void release() {
        ProxySession old = currentSession;
        currentSession = null;
        if (old != null) {
            old.close();
        }
        SLAB_POOL.trimFree();
    }

    public static void onTrimMemory() {
        SLAB_POOL.trimFree();
    }
}
