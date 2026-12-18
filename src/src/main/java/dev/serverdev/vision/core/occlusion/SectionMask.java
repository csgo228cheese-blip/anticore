package dev.serverdev.vision.core.occlusion;

/**
 * Immutable occlusion description of one 16x16x16 block section.
 * Full opaque cubes are stored in a 4096-bit mask; partial shapes (slabs, stairs, walls, ...)
 * are stored in a sparse, index-sorted table.
 */
public final class SectionMask {
    private static final int[] NO_KEYS = new int[0];
    private static final VoxelBox[][] NO_BOXES = new VoxelBox[0][];

    public static final SectionMask EMPTY = new SectionMask(null, null, null);

    private final long[] bits;          // 64 longs = 4096 bits, null when no full cube
    private final int[] partialKeys;    // sorted local block indices
    private final VoxelBox[][] partialBoxes;

    public SectionMask(long[] bits, int[] partialKeys, VoxelBox[][] partialBoxes) {
        this.bits = bits;
        this.partialKeys = partialKeys == null ? NO_KEYS : partialKeys;
        this.partialBoxes = partialBoxes == null ? NO_BOXES : partialBoxes;
    }

    public static int index(int lx, int ly, int lz) {
        return (ly << 8) | (lz << 4) | lx;
    }

    public boolean isEmpty() {
        return bits == null && partialKeys.length == 0;
    }

    public boolean hasFull() {
        return bits != null;
    }

    public int partialCount() {
        return partialKeys.length;
    }

    public boolean isFull(int index) {
        long[] b = this.bits;
        if (b == null) return false;
        return (b[index >>> 6] & (1L << (index & 63))) != 0L;
    }

    /**
     * @return the partial boxes of the block at local index, or null if the block is not a partial occluder.
     */
    public VoxelBox[] partial(int index) {
        int[] keys = this.partialKeys;
        if (keys.length == 0) return null;
        int lo = 0;
        int hi = keys.length - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int k = keys[mid];
            if (k < index) {
                lo = mid + 1;
            } else if (k > index) {
                hi = mid - 1;
            } else {
                return partialBoxes[mid];
            }
        }
        return null;
    }

    public int fullBlockCount() {
        if (bits == null) return 0;
        int c = 0;
        for (long l : bits) c += Long.bitCount(l);
        return c;
    }
}

