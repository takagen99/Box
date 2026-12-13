package com.github.tvbox.osc.server;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class RangeStreamerTest {

    @Test
    public void testParseRangeHeader() {
        RangeStreamer.ByteRange r1 = RangeStreamer.parseRangeHeader("bytes=0-99", 1000);
        assertNotNull(r1);
        assertEquals(0, r1.start);
        assertEquals(99, r1.end);
        assertEquals(100, r1.length());

        RangeStreamer.ByteRange r2 = RangeStreamer.parseRangeHeader("bytes=500-", 1000);
        assertNotNull(r2);
        assertEquals(500, r2.start);
        assertEquals(999, r2.end);

        RangeStreamer.ByteRange r3 = RangeStreamer.parseRangeHeader("bytes=-200", 1000);
        assertNotNull(r3);
        assertEquals(800, r3.start);
        assertEquals(999, r3.end);

        RangeStreamer.ByteRange r4 = RangeStreamer.parseRangeHeader("bytes=0-9999", 1000);
        assertNotNull(r4);
        assertEquals(999, r4.end);

        assertNull(RangeStreamer.parseRangeHeader("bytes=1000-1200", 1000));
        assertNull(RangeStreamer.parseRangeHeader("bytes=500-400", 1000));
    }

    @Test
    public void testPlanChunks() {
        List<RangeStreamer.ByteRange> chunks = RangeStreamer.planChunks(0, 250, 100);
        assertEquals(3, chunks.size());
        assertEquals(0, chunks.get(0).start);
        assertEquals(99, chunks.get(0).end);
        assertEquals(100, chunks.get(1).start);
        assertEquals(199, chunks.get(1).end);
        assertEquals(200, chunks.get(2).start);
        assertEquals(250, chunks.get(2).end);
    }

    @Test
    public void testParseTotalLength() {
        assertEquals(123456L, RangeStreamer.parseTotalLengthFromContentRange("bytes 0-0/123456"));
        assertEquals(-1L, RangeStreamer.parseTotalLengthFromContentRange("bytes 0-0/*"));
        assertEquals(-1L, RangeStreamer.parseTotalLengthFromContentRange(null));
    }
}
