package com.github.tvbox.osc.server;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Bounded fixed-size byte[] slab pool for zero-disk in-memory playback buffering.
 * Uses 256 KB slabs to prevent 32-bit heap fragmentation and GC pauses.
 */
public class SlabPool {
    public static final int SLAB_SIZE = 256 * 1024;
    public static final int DEFAULT_MAX_SLABS = 192; // 48 MB hard cap

    private final int slabSize;
    private final int maxSlabs;
    private final ArrayDeque<byte[]> freeSlabs = new ArrayDeque<>();
    private int allocatedCount = 0;

    public SlabPool() {
        this(SLAB_SIZE, DEFAULT_MAX_SLABS);
    }

    public SlabPool(int slabSize, int maxSlabs) {
        if (slabSize <= 0 || maxSlabs <= 0) {
            throw new IllegalArgumentException("slabSize and maxSlabs must be positive");
        }
        this.slabSize = slabSize;
        this.maxSlabs = maxSlabs;
    }

    public int getSlabSize() {
        return slabSize;
    }

    public int getMaxSlabs() {
        return maxSlabs;
    }

    public synchronized int getAllocatedCount() {
        return allocatedCount;
    }

    public synchronized int getFreeCount() {
        return freeSlabs.size();
    }

    public synchronized int getInUseCount() {
        return allocatedCount - freeSlabs.size();
    }

    public synchronized byte[] tryAcquire() {
        if (!freeSlabs.isEmpty()) {
            return freeSlabs.pollFirst();
        }
        if (allocatedCount < maxSlabs) {
            allocatedCount++;
            return new byte[slabSize];
        }
        return null;
    }

    public synchronized byte[] acquire(long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (true) {
            byte[] slab = tryAcquire();
            if (slab != null) {
                return slab;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return null;
            }
            wait(remaining);
        }
    }

    public synchronized void release(byte[] slab) {
        if (slab == null || slab.length != slabSize) {
            return;
        }
        if (freeSlabs.size() < allocatedCount) {
            freeSlabs.addFirst(slab);
            notifyAll();
        }
    }

    public synchronized void releaseAll(List<byte[]> slabs) {
        if (slabs == null || slabs.isEmpty()) {
            return;
        }
        for (byte[] slab : slabs) {
            if (slab != null && slab.length == slabSize && freeSlabs.size() < allocatedCount) {
                freeSlabs.addFirst(slab);
            }
        }
        notifyAll();
    }

    /**
     * Drops idle slabs back to GC when the system reports memory pressure or playback stops.
     */
    public synchronized void trimFree() {
        int dropped = freeSlabs.size();
        freeSlabs.clear();
        allocatedCount = Math.max(0, allocatedCount - dropped);
    }

    /**
     * Chained slab buffer that exposes an InputStream without copying into a contiguous array.
     */
    public static class SlabBuffer {
        private final SlabPool pool;
        private final List<byte[]> slabs;
        private final int totalBytes;
        private volatile boolean released = false;

        public SlabBuffer(SlabPool pool, List<byte[]> slabs, int totalBytes) {
            this.pool = pool;
            this.slabs = new ArrayList<>(slabs);
            this.totalBytes = totalBytes;
        }

        public int size() {
            return totalBytes;
        }

        public boolean isReleased() {
            return released;
        }

        public synchronized void release() {
            if (!released) {
                released = true;
                pool.releaseAll(slabs);
                slabs.clear();
            }
        }

        public InputStream openStream() {
            if (released || totalBytes <= 0) {
                return new ByteArrayInputStream(new byte[0]);
            }
            final List<byte[]> snapshot;
            synchronized (this) {
                if (released) {
                    return new ByteArrayInputStream(new byte[0]);
                }
                snapshot = new ArrayList<>(slabs);
            }
            return new SlabInputStream(snapshot, totalBytes);
        }
    }

    private static class SlabInputStream extends InputStream {
        private final List<byte[]> slabs;
        private final int totalBytes;
        private int globalPos = 0;
        private int slabIdx = 0;
        private int slabOffset = 0;

        SlabInputStream(List<byte[]> slabs, int totalBytes) {
            this.slabs = slabs;
            this.totalBytes = totalBytes;
        }

        @Override
        public int read() {
            if (globalPos >= totalBytes || slabIdx >= slabs.size()) {
                return -1;
            }
            byte[] cur = slabs.get(slabIdx);
            int val = cur[slabOffset++] & 0xFF;
            globalPos++;
            if (slabOffset >= cur.length) {
                slabIdx++;
                slabOffset = 0;
            }
            return val;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (len == 0) {
                return 0;
            }
            if (globalPos >= totalBytes || slabIdx >= slabs.size()) {
                return -1;
            }
            int remainingTotal = totalBytes - globalPos;
            int toCopy = Math.min(len, remainingTotal);
            int copied = 0;
            while (copied < toCopy && slabIdx < slabs.size()) {
                byte[] cur = slabs.get(slabIdx);
                int availInSlab = cur.length - slabOffset;
                int chunk = Math.min(toCopy - copied, availInSlab);
                System.arraycopy(cur, slabOffset, b, off + copied, chunk);
                copied += chunk;
                slabOffset += chunk;
                globalPos += chunk;
                if (slabOffset >= cur.length) {
                    slabIdx++;
                    slabOffset = 0;
                }
            }
            return copied;
        }
    }
}
