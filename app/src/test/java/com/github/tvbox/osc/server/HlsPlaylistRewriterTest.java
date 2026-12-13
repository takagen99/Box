package com.github.tvbox.osc.server;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HlsPlaylistRewriterTest {

    @Test
    public void testVodPlaylistRewriteAndKeyResolution() {
        String m3u8 = "#EXTM3U\n"
                + "#EXT-X-VERSION:3\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n"
                + "#EXT-X-MAP:URI=\"/init.mp4\"\n"
                + "#EXTINF:6.0,\n"
                + "seg0.ts\n"
                + "#EXTINF:6.0,\n"
                + "/abs/seg1.ts\n"
                + "#EXTINF:6.0,\n"
                + "https://cdn.example.com/full/seg2.ts\n"
                + "#EXT-X-ENDLIST\n";

        HlsPlaylistRewriter.RewriteResult res = HlsPlaylistRewriter.rewrite(
                m3u8, "https://vod.example.com/a/b/index.m3u8", "http://127.0.0.1:9978/buffer/1/");

        assertFalse(res.isMaster);
        assertFalse(res.isLive);
        assertEquals(3, res.segmentUrls.size());
        assertEquals("https://vod.example.com/a/b/seg0.ts", res.segmentUrls.get(0));
        assertEquals("https://vod.example.com/abs/seg1.ts", res.segmentUrls.get(1));
        assertEquals("https://cdn.example.com/full/seg2.ts", res.segmentUrls.get(2));
        assertTrue(res.content.contains("URI=\"https://vod.example.com/a/b/key.bin\""));
        assertTrue(res.content.contains("URI=\"https://vod.example.com/init.mp4\""));
        assertTrue(res.content.contains("http://127.0.0.1:9978/buffer/1/seg/0.ts"));
        assertTrue(res.content.contains("http://127.0.0.1:9978/buffer/1/seg/2.ts"));
    }

    @Test
    public void testMasterPlaylistRewrite() {
        String m3u8 = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=8000000\n"
                + "4k/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=2000000\n"
                + "//cdn2.example.com/1080p/index.m3u8\n";

        HlsPlaylistRewriter.RewriteResult res = HlsPlaylistRewriter.rewrite(
                m3u8, "https://vod.example.com/master.m3u8", "http://127.0.0.1:9978/buffer/2/");

        assertTrue(res.isMaster);
        assertFalse(res.isLive);
        assertEquals(2, res.variantUrls.size());
        assertEquals("https://vod.example.com/4k/index.m3u8", res.variantUrls.get(0));
        assertEquals("https://cdn2.example.com/1080p/index.m3u8", res.variantUrls.get(1));
        assertTrue(res.content.contains("http://127.0.0.1:9978/buffer/2/v/0/index.m3u8"));
        assertTrue(res.content.contains("http://127.0.0.1:9978/buffer/2/v/1/index.m3u8"));
    }

    @Test
    public void testLivePlaylistUntouched() {
        String live = "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:100\n#EXTINF:4.0,\n100.ts\n";
        HlsPlaylistRewriter.RewriteResult res = HlsPlaylistRewriter.rewrite(
                live, "https://live.example.com/ch1/index.m3u8", "http://127.0.0.1:9978/buffer/3/");

        assertTrue(res.isLive);
        assertEquals(live, res.content);
        assertTrue(res.segmentUrls.isEmpty());
    }
}
