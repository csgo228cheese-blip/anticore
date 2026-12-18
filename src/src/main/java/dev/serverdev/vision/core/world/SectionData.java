package dev.serverdev.vision.core.world;

import dev.serverdev.vision.core.block.BlockClassifier;
import dev.serverdev.vision.core.block.BlockFlags;

/**
 * Immutable occupancy masks of a 16x16x16 world section.
 *
 * <p>Index layout is identical to the vanilla chunk palette index:
 * {@code (y << 8) | (z << 4) | x}.</p>
 */
public final class SectionData {
    public static final int VOLUME = 4096;

    private final long[] occluding;
    private final long[] nonAir;
    private final int fillStateId;
    private final boolean hasAir;
    private final boolean hasOccluding;

    public SectionData(long[] occluding, long[] nonAir, int fillStateId, boolean hasAir, boolean hasOccluding) {
        this.occluding = occluding;
        this.nonAir = nonAir;
        this.fillStateId = fillStateId;
        this.hasAir = hasAir;
        this.hasOccluding = hasOccluding;
    }

    public static int index(int x, int y, int z) {
        return (y << 8) | (z << 4) | x;
    }

    public static SectionData empty(int fillStateId) {
        return new SectionData(new long[64], new long[64], fillStateId, true, false);
    }

    public long[] occluding() {
        return occluding;
    }

    public long[] nonAir() {
        return nonAir;
    }

    public int fillStateId() {
        return fillStateId;
    }

    public boolean hasAir() {
        return hasAir;
    }

    public boolean hasOccluding() {
        return hasOccluding;
    }

    public boolean isOccluding(int x, int y, int z) {
        int i = index(x, y, z);
        return (occluding[i >>> 6] & (1L << (i & 63))) != 0;
    }

    public boolean isAir(int x, int y, int z) {
        int i = index(x, y, z);
        return (nonAir[i >>> 6] & (1L << (i & 63))) == 0;
    }

    public boolean isOccludingIndex(int i) {
        return (occluding[i >>> 6] & (1L << (i & 63))) != 0;
    }

    public boolean isAirIndex(int i) {
        return (nonAir[i >>> 6] & (1L << (i & 63))) == 0;
    }

    /**
     * Rebuilds the section from a block id source. Used on chunk load and on
     * (rare) block changes where a full rebuild is simpler and safer than
     * patching masks in place.
     */
    public static SectionData build(int sectionIndex, BlockIdSource source, BlockClassifier classifier, int defaultFillStateId) {
        long[] occluding = new long[64];
        long[] nonAir = new long[64];
        boolean hasAir = false;
        boolean hasOccluding = false;
        int[] naturalCounts = new int[8];
        int[] naturalIds = new int[8];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int i = index(x, y, z);
                    int id = source.blockId(x, y, z);
                    int flags = classifier.flags(id);
                    if ((flags & BlockFlags.OCCLUDING) != 0) {
                        occluding[i >>> 6] |= 1L << (i & 63);
                        hasOccluding = true;
                    }
                    if ((flags & BlockFlags.AIR) == 0) {
                        nonAir[i >>> 6] |= 1L << (i & 63);
                    } else {
                        hasAir = true;
                    }
                    if ((flags & BlockFlags.NATURAL) != 0) {
                        recordNatural(id, naturalIds, naturalCounts);
                    }
                }
            }
        }
        int fill = defaultFillStateId;
        int best = 0;
        for (int k = 0; k < naturalCounts.length; k++) {
            if (naturalCounts[k] > best) {
                best = naturalCounts[k];
                fill = naturalIds[k];
            }
        }
        return new SectionData(occluding, nonAir, fill, hasAir, hasOccluding);
    }

    public static SectionData buildFromBaseChunk(int sectionIndex, com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk chunk,
                                                 BlockClassifier classifier, int defaultFillStateId) {
        if (chunk == null) {
            return empty(defaultFillStateId);
        }
        return build(sectionIndex, chunk::getBlockId, classifier, defaultFillStateId);
    }

    private static void recordNatural(int id, int[] ids, int[] counts) {
        for (int k = 0; k < ids.length; k++) {
            if (ids[k] == id) {
                counts[k]++;
                return;
            }
            if (ids[k] == 0) {
                ids[k] = id;
                counts[k] = 1;
                return;
            }
        }
        // Reservoir-style bounded table: replace the smallest bucket.
        int min = 0;
        for (int k = 1; k < counts.length; k++) {
            if (counts[k] < counts[min]) {
                min = k;
            }
        }
        if (counts[min] < 1) {
            ids[min] = id;
            counts[min] = 1;
        }
    }

    public interface BlockIdSource {
        int blockId(int x, int y, int z);
    }
}