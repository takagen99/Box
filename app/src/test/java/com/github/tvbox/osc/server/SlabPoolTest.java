package com.github.tvbox.osc.server;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SlabPoolTest {

    @Test
    public void testAcquireReuseAndCap() throws Exception {
        SlabPool pool = new SlabPool(1024, 2);
        byte[] a = pool.tryAcquire();
        byte[] b = pool.tryAcquire();
        assertNotNull(a);
        assertNotNull(b);
        assertEquals(2, pool.getAllocatedCount());
        assertEquals(2, pool.getInUseCount());
        assertNull(pool.tryAcquire());
        assertNull(pool.acquire(20));

        pool.release(a);
        assertEquals(1, pool.getInUseCount());
        assertEquals(1, pool.getFreeCount());

        byte[] reused = pool.tryAcquire();
        assertNotNull(reused);
        assertEquals(2, pool.getAllocatedCount());

        pool.release(reused);
        pool.release(b);
        pool.trimFree();
        assertEquals(0, pool.getAllocatedCount());
        assertEquals(0, pool.getFreeCount());
    }

    @Test
    public void testSlabBufferStreamAndRelease() throws Exception {
        SlabPool pool = new SlabPool(4, 4);
        byte[] s1 = pool.tryAcquire();
        byte[] s2 = pool.tryAcquire();
        System.arraycopy(new byte[]{1, 2, 3, 4}, 0, s1, 0, 4);
        System.arraycopy(new byte[]{5, 6, 0, 0}, 0, s2, 0, 4);

        SlabPool.SlabBuffer buf = new SlabPool.SlabBuffer(pool, Arrays.asList(s1, s2), 6);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream is = buf.openStream()) {
            byte[] tmp = new byte[3];
            int n;
            while ((n = is.read(tmp)) != -1) {
                out.write(tmp, 0, n);
            }
        }
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6}, out.toByteArray());

        buf.release();
        assertTrue(buf.isReleased());
        assertEquals(0, pool.getInUseCount());
        assertEquals(2, pool.getFreeCount());
    }
}
