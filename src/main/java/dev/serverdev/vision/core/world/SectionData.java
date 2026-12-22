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
    private final long[] liquid;
    private final int fillStateId;
    private final boolean hasAir;
    private final boolean hasOccluding;
    private final boolean terrainOnly;

    public SectionData(long[] occluding, long[] nonAir, long[] liquid, int fillStateId, boolean hasAir,
                       boolean hasOccluding, boolean terrainOnly) {
        this.occluding = occluding;
        this.nonAir = nonAir;
        this.liquid = liquid;
        this.fillStateId = fillStateId;
        this.hasAir = hasAir;
        this.hasOccluding = hasOccluding;
        this.terrainOnly = terrainOnly;
    }

    /** True when every non-air block is a natural terrain material. */
    public boolean terrainOnly() {
        return terrainOnly;
    }

    public static int index(int x, int y, int z) {
        return (y << 8) | (z << 4) | x;
    }

    public static SectionData empty(int fillStateId) {
        return new SectionData(new long[64], new long[64], new long[64], fillStateId, true, false, true);
    }

    public long[] occluding() {
        return occluding;
    }

    public long[] nonAir() {
        return nonAir;
    }

    public long[] liquid() {
        return liquid;
    }

    public boolean isLiquidIndex(int i) {
        return (liquid[i >>> 6] & (1L << (i & 63))) != 0;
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
        return build(sectionIndex, source, classifier, defaultFillStateId,
                BlockTransparency.NONE, 0, 0, 0);
    }

    /**
     * Builds section masks with a position-aware transparency rule (for
     * example player-built blocks). Coordinates passed to the rule are world
     * coordinates.
     */
    public static SectionData build(int sectionIndex, BlockIdSource source, BlockClassifier classifier,
                                    int defaultFillStateId, BlockTransparency transparency,
                                    int originX, int baseY, int originZ) {
        long[] occluding = new long[64];
        long[] nonAir = new long[64];
        long[] liquid = new long[64];
        boolean hasAir = false;
        boolean hasOccluding = false;
        boolean terrainOnly = true;
        int[] naturalCounts = new int[8];
        int[] naturalIds = new int[8];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int i = index(x, y, z);
                    int id = source.blockId(x, y, z);
                    int flags = classifier.flags(id);
                    if (transparency != BlockTransparency.NONE && (flags & BlockFlags.AIR) == 0
                            && transparency.isTransparent(originX + x, baseY + y, originZ + z)) {
                        flags = BlockClassifier.transparentFlags(flags);
                    }
                    if ((flags & BlockFlags.OCCLUDING) != 0) {
                        occluding[i >>> 6] |= 1L << (i & 63);
                        hasOccluding = true;
                    }
                    if ((flags & BlockFlags.LIQUID) != 0) {
                        liquid[i >>> 6] |= 1L << (i & 63);
                    }
                    boolean preservable = (flags & BlockFlags.NATURAL) != 0
                            && (flags & BlockFlags.OCCLUDING) != 0
                            && (flags & BlockFlags.LIQUID) == 0
                            && (flags & BlockFlags.VISIBLE_MEDIA) == 0
                            && (flags & BlockFlags.TREE) == 0;
                    if ((flags & BlockFlags.AIR) == 0) {
                        nonAir[i >>> 6] |= 1L << (i & 63);
                        if (!preservable) {
                            terrainOnly = false;
                        }
                    } else {
                        hasAir = true;
                    }
                    // Only full solid natural cubes may become the section
                    // fill: a spike (pointed_dripstone), liquid or transparent
                    // block would make the hidden section visibly wrong.
                    if (preservable) {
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
        return new SectionData(occluding, nonAir, liquid, fill, hasAir, hasOccluding, terrainOnly);
    }

    public static SectionData buildFromBaseChunk(int sectionIndex, com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk chunk,
                                                 BlockClassifier classifier, int defaultFillStateId) {
        return buildFromBaseChunk(sectionIndex, chunk, classifier, defaultFillStateId,
                BlockTransparency.NONE, 0, 0, 0);
    }

    public static SectionData buildFromBaseChunk(int sectionIndex, com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk chunk,
                                                 BlockClassifier classifier, int defaultFillStateId,
                                                 BlockTransparency transparency, int originX, int baseY, int originZ) {
        if (chunk == null) {
            return empty(defaultFillStateId);
        }
        return build(sectionIndex, chunk::getBlockId, classifier, defaultFillStateId,
                transparency, originX, baseY, originZ);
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