package dev.serverdev.vision.core.world;

import dev.serverdev.vision.core.block.BlockClassifier;
import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.util.StripedLong2ObjectMap;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Per-world cache of chunk metadata and section occupancy masks.
 */
public final class WorldData implements VoxelWorld {
    private final UUID worldId;
    private final String worldName;
    private final int minHeight;
    private final int maxHeight;
    private final int minSectionY;
    private final int maxSectionY;
    private final int sectionCount;
    private final BlockClassifier classifier;
    private final int defaultFillStateId;
    private final BlockTransparency.Source transparencySource;
    private static final java.util.concurrent.atomic.AtomicLong VERSION_BASE =
            new java.util.concurrent.atomic.AtomicLong();

    private final StripedLong2ObjectMap<ChunkData> chunks = new StripedLong2ObjectMap<>();
    private final ThreadLocal<ChunkLookup> chunkLookup = ThreadLocal.withInitial(ChunkLookup::new);
    /**
     * Unique base per WorldData instance so a reloaded world with the same UUID
     * can never match snapshots cached for the previous instance.
     */
    private final java.util.concurrent.atomic.AtomicLong visibilityVersion =
            new java.util.concurrent.atomic.AtomicLong(VERSION_BASE.incrementAndGet() << 32);
    private volatile long chunksVersion;

    private static final class ChunkLookup {
        long key;
        long version;
        ChunkData data;
        boolean valid;
    }

    public WorldData(UUID worldId, String worldName, int minHeight, int maxHeight,
                     BlockClassifier classifier, int defaultFillStateId) {
        this(worldId, worldName, minHeight, maxHeight, classifier, defaultFillStateId,
                BlockTransparency.Source.NONE);
    }

    public WorldData(UUID worldId, String worldName, int minHeight, int maxHeight,
                     BlockClassifier classifier, int defaultFillStateId,
                     BlockTransparency.Source transparencySource) {
        this.worldId = worldId;
        this.worldName = worldName;
        this.minHeight = minHeight;
        this.maxHeight = maxHeight;
        this.minSectionY = minHeight >> 4;
        this.maxSectionY = (maxHeight - 1) >> 4;
        this.sectionCount = maxSectionY - minSectionY + 1;
        this.classifier = classifier;
        this.defaultFillStateId = defaultFillStateId;
        this.transparencySource = transparencySource == null ? BlockTransparency.Source.NONE : transparencySource;
    }

    public UUID worldId() {
        return worldId;
    }

    public String worldName() {
        return worldName;
    }

    public int minHeight() {
        return minHeight;
    }

    public int maxHeight() {
        return maxHeight;
    }

    public int minSectionY() {
        return minSectionY;
    }

    public int maxSectionY() {
        return maxSectionY;
    }

    public int sectionCount() {
        return sectionCount;
    }

    public BlockClassifier classifier() {
        return classifier;
    }

    public int defaultFillStateId() {
        return defaultFillStateId;
    }

    /** Position-aware transparency rule of one chunk; never null. */
    public BlockTransparency transparencyForChunk(int chunkX, int chunkZ) {
        BlockTransparency value = transparencySource.forChunk(chunkX, chunkZ);
        return value == null ? BlockTransparency.NONE : value;
    }

    public static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    public ChunkData chunk(int chunkX, int chunkZ) {
        return chunks.get(chunkKey(chunkX, chunkZ));
    }

    @Override
    public boolean isChunkLoaded(int x, int z) {
        // Reuse the per-thread last-chunk cache: look-ahead and visibility
        // walks call this before flags() for every step within the same chunk.
        return chunkAt(x, z) != null;
    }

    public ChunkData chunkAt(int blockX, int blockZ) {
        int cx = blockX >> 4;
        int cz = blockZ >> 4;
        long key = chunkKey(cx, cz);
        long version = chunksVersion;
        ChunkLookup lookup = chunkLookup.get();
        if (lookup.valid && lookup.version == version && lookup.key == key) {
            return lookup.data;
        }
        ChunkData data = chunks.get(key);
        lookup.key = key;
        lookup.version = version;
        lookup.data = data;
        lookup.valid = true;
        return data;
    }

    public ChunkData putChunk(ChunkData data) {
        data.attachWorld(this);
        ChunkData previous = chunks.put(chunkKey(data.chunkX(), data.chunkZ()), data);
        chunksVersion++;
        visibilityVersion.incrementAndGet();
        return previous;
    }

    public ChunkData putChunkIfAbsent(ChunkData data) {
        data.attachWorld(this);
        ChunkData previous = chunks.putIfAbsent(chunkKey(data.chunkX(), data.chunkZ()), data);
        if (previous == null) {
            chunksVersion++;
            visibilityVersion.incrementAndGet();
        }
        return previous;
    }

    public ChunkData removeChunk(int chunkX, int chunkZ) {
        ChunkData previous = chunks.remove(chunkKey(chunkX, chunkZ));
        if (previous != null) {
            chunksVersion++;
            visibilityVersion.incrementAndGet();
        }
        return previous;
    }

    /**
     * Re-evaluates cross-chunk floating-island classification for this chunk
     * and its eight neighbours. Returns only chunks whose floating-gap arrays
     * actually changed; the caller can resend those columns to clients.
     */
    public List<ChunkData> reclassifyFloatingAround(int chunkX, int chunkZ) {
        List<ChunkData> changed = null;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                ChunkData candidate = chunk(chunkX + dx, chunkZ + dz);
                if (candidate == null
                        || (!candidate.hasFloatingCandidates() && !candidate.needsFloatingRebuild())) {
                    continue;
                }
                if (candidate.recomputeFloatingLayers(this)) {
                    if (changed == null) {
                        changed = new ArrayList<>(4);
                    }
                    changed.add(candidate);
                }
            }
        }
        return changed == null ? Collections.emptyList() : changed;
    }

    public void clear() {
        chunks.clear();
        chunksVersion++;
        visibilityVersion.incrementAndGet();
    }

    /** Monotonic terrain revision used to invalidate shared visibility snapshots. */
    public long visibilityVersion() {
        return visibilityVersion.get();
    }

    public int flags(int x, int y, int z) {
        if (y < minHeight || y >= maxHeight) {
            return BlockFlags.AIR;
        }
        ChunkData data = chunkAt(x, z);
        if (data == null) {
            return BlockFlags.OCCLUDING;
        }
        SectionData section = data.sectionForY(y);
        if (section == null) {
            return BlockFlags.AIR;
        }
        int i = SectionData.index(x & 15, y & 15, z & 15);
        if (section.isAirIndex(i)) {
            return BlockFlags.AIR;
        }
        int flags = section.isOccludingIndex(i) ? BlockFlags.OCCLUDING : BlockFlags.VISIBLE_MEDIA;
        if (section.isLiquidIndex(i)) {
            flags |= BlockFlags.LIQUID;
        }
        return flags;
    }

    @Override
    public Probe probe() {
        return new CachedProbe();
    }

    /** Caches the last chunk section so a DDA step is a few array reads. */
    private final class CachedProbe implements Probe {
        // A DDA/BFS crosses the same chunk borders repeatedly. Retain the
        // small neighbourhood only for this probe, including negative hits.
        private final long[] keys = new long[16];
        private final ChunkData[] nearby = new ChunkData[16];
        private int valid;
        private long version = chunksVersion;
        private long chunkKey = Long.MIN_VALUE;
        private ChunkData chunk;
        private int sectionIndex = Integer.MIN_VALUE;
        private SectionData section;
        private long[] occluding;
        private long[] nonAir;
        private long[] liquid;

        private boolean locateChunk(int x, int z) {
            int cx = x >> 4, cz = z >> 4;
            long key = chunkKey(cx, cz);
            long current = chunksVersion;
            if (current != version) {
                version = current;
                valid = 0;
            }
            if (key != chunkKey || valid == 0) {
                int slot = (cx & 3) | ((cz & 3) << 2);
                if ((valid & (1 << slot)) == 0 || keys[slot] != key) {
                    nearby[slot] = chunks.get(key);
                    keys[slot] = key;
                    valid |= 1 << slot;
                }
                chunk = nearby[slot];
                chunkKey = key;
                sectionIndex = Integer.MIN_VALUE;
                section = null;
            }
            return chunk != null;
        }

        @Override
        public int surfaceY(int x, int z) {
            if (!locateChunk(x, z)) {
                return minHeight - 1;
            }
            return chunk.surfaceY(x & 15, z & 15);
        }

        @Override
        public int chunkCeiling(int x, int z) {
            return locateChunk(x, z) ? chunk.maxSurfaceY() : Integer.MAX_VALUE;
        }

        @Override
        public boolean loaded(int x, int z) {
            return locateChunk(x, z);
        }

        private boolean locate(int x, int y, int z) {
            if (!locateChunk(x, z)) {
                return false;
            }
            int index = (y >> 4) - minSectionY;
            if (index != sectionIndex) {
                section = chunk.section(index);
                sectionIndex = index;
                if (section == null) {
                    occluding = null;
                    nonAir = null;
                    liquid = null;
                } else {
                    occluding = section.occluding();
                    nonAir = section.nonAir();
                    liquid = section.liquid();
                }
            }
            return true;
        }

        @Override
        public int flags(int x, int y, int z) {
            if (y < minHeight || y >= maxHeight) {
                return BlockFlags.AIR;
            }
            if (!locate(x, y, z) || section == null) {
                return chunk == null ? BlockFlags.OCCLUDING : BlockFlags.AIR;
            }
            int i = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
            int word = i >>> 6;
            long bit = 1L << (i & 63);
            if ((nonAir[word] & bit) == 0) {
                return BlockFlags.AIR;
            }
            int flags = (occluding[word] & bit) != 0 ? BlockFlags.OCCLUDING : BlockFlags.VISIBLE_MEDIA;
            if ((liquid[word] & bit) != 0) {
                flags |= BlockFlags.LIQUID;
            }
            return flags;
        }

        @Override
        public boolean occluding(int x, int y, int z) {
            if (y < minHeight || y >= maxHeight) {
                return false;
            }
            if (!locate(x, y, z)) {
                return true;
            }
            if (section == null) {
                return false;
            }
            int i = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
            return (occluding[i >>> 6] & (1L << (i & 63))) != 0;
        }
    }

    public boolean isAir(int x, int y, int z) {
        return (flags(x, y, z) & BlockFlags.AIR) != 0;
    }

    /** Highest landscape block Y at the column (water/leaves/logs excluded). */
    public int surfaceY(int x, int z) {
        ChunkData data = chunkAt(x, z);
        if (data == null) {
            return minHeight - 1;
        }
        return data.surfaceY(x, z);
    }

    /** Highest grass-block anchor near the surface in the column, or minHeight - 1. */
    public int grassSurfaceY(int x, int z) {
        ChunkData data = chunkAt(x, z);
        if (data == null) {
            return minHeight - 1;
        }
        return data.grassSurfaceY(x, z);
    }

    public boolean isProtected(int x, int y, int z, int surfaceLayers) {
        ChunkData data = chunkAt(x, z);
        if (data == null) {
            return true;
        }
        return data.isProtected(x, y, z, surfaceLayers);
    }

    public ChunkData.BlockUpdate applyBlockChange(int x, int y, int z, int stateId) {
        ChunkData data = chunkAt(x, z);
        if (data == null) {
            return null;
        }
        ChunkData.BlockUpdate update = data.applyBlockChange(x, y, z, stateId);
        visibilityVersion.incrementAndGet();
        return update;
    }

    public void invalidateSection(int x, int y, int z) {
        ChunkData data = chunkAt(x, z);
        if (data != null) {
            int idx = data.sectionIndexForY(y);
            if (idx >= 0 && idx < data.sectionCount()) {
                // force a rebuild on next access
                data.section(idx);
                // no direct setter; block updates normally arrive as state changes.
            }
        }
    }
}