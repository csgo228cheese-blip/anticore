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

    /**
     * Returns a copy of this mask with one block replaced. Used for single
     * block-change invalidation so a 4096-block section rebuild is not needed.
     */
    public SectionMask withBlock(int index, boolean full, VoxelBox[] boxes) {
        long[] newBits = bits;
        if (full) {
            if (newBits == null) {
                newBits = new long[64];
            } else {
                newBits = newBits.clone();
            }
            newBits[index >>> 6] |= 1L << (index & 63);
        } else if (newBits != null) {
            newBits = newBits.clone();
            newBits[index >>> 6] &= ~(1L << (index & 63));
        }
        int n = partialKeys.length;
        int existing = -1;
        for (int i = 0; i < n; i++) {
            if (partialKeys[i] == index) {
                existing = i;
                break;
            }
        }
        if (boxes == null || boxes.length == 0) {
            if (existing < 0) {
                return new SectionMask(newBits, partialKeys, partialBoxes);
            }
            int[] keys = new int[n - 1];
            VoxelBox[][] boxArr = new VoxelBox[n - 1][];
            for (int i = 0, o = 0; i < n; i++) {
                if (i == existing) continue;
                keys[o] = partialKeys[i];
                boxArr[o] = partialBoxes[i];
                o++;
            }
            return new SectionMask(newBits, keys, boxArr);
        }
        if (existing >= 0) {
            VoxelBox[][] boxArr = partialBoxes.clone();
            boxArr[existing] = boxes;
            return new SectionMask(newBits, partialKeys, boxArr);
        }
        int insert = 0;
        while (insert < n && partialKeys[insert] < index) {
            insert++;
        }
        int[] keys = new int[n + 1];
        VoxelBox[][] boxArr = new VoxelBox[n + 1][];
        System.arraycopy(partialKeys, 0, keys, 0, insert);
        System.arraycopy(partialBoxes, 0, boxArr, 0, insert);
        keys[insert] = index;
        boxArr[insert] = boxes;
        System.arraycopy(partialKeys, insert, keys, insert + 1, n - insert);
        System.arraycopy(partialBoxes, insert, boxArr, insert + 1, n - insert);
        return new SectionMask(newBits, keys, boxArr);
    }
}

