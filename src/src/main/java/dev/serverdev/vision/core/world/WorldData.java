package dev.serverdev.vision.core.world;

import dev.serverdev.vision.core.block.BlockClassifier;
import dev.serverdev.vision.core.block.BlockFlags;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-world cache of chunk metadata and section occupancy masks.
 */
public final class WorldData {
    private final UUID worldId;
    private final String worldName;
    private final int minHeight;
    private final int maxHeight;
    private final int minSectionY;
    private final int maxSectionY;
    private final int sectionCount;
    private final BlockClassifier classifier;
    private final int defaultFillStateId;
    private final ConcurrentHashMap<Long, ChunkData> chunks = new ConcurrentHashMap<>();

    public WorldData(UUID worldId, String worldName, int minHeight, int maxHeight,
                     BlockClassifier classifier, int defaultFillStateId) {
        this.worldId = worldId;
        this.worldName = worldName;
        this.minHeight = minHeight;
        this.maxHeight = maxHeight;
        this.minSectionY = minHeight >> 4;
        this.maxSectionY = (maxHeight - 1) >> 4;
        this.sectionCount = maxSectionY - minSectionY + 1;
        this.classifier = classifier;
        this.defaultFillStateId = defaultFillStateId;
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

    public static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    public ChunkData chunk(int chunkX, int chunkZ) {
        return chunks.get(chunkKey(chunkX, chunkZ));
    }

    public ChunkData chunkAt(int blockX, int blockZ) {
        return chunks.get(chunkKey(blockX >> 4, blockZ >> 4));
    }

    public ChunkData putChunk(ChunkData data) {
        return chunks.put(chunkKey(data.chunkX(), data.chunkZ()), data);
    }

    public ChunkData putChunkIfAbsent(ChunkData data) {
        return chunks.putIfAbsent(chunkKey(data.chunkX(), data.chunkZ()), data);
    }

    public ChunkData removeChunk(int chunkX, int chunkZ) {
        return chunks.remove(chunkKey(chunkX, chunkZ));
    }

    public void clear() {
        chunks.clear();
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
        if (section.isOccludingIndex(i)) {
            return BlockFlags.OCCLUDING;
        }
        return BlockFlags.VISIBLE_MEDIA;
    }

    public boolean isAir(int x, int y, int z) {
        return (flags(x, y, z) & BlockFlags.AIR) != 0;
    }

    public int surfaceY(int x, int z) {
        ChunkData data = chunkAt(x, z);
        if (data == null) {
            return minHeight - 1;
        }
        return data.surfaceY(x, z);
    }

    public boolean isProtected(int x, int y, int z, int surfaceLayers) {
        ChunkData data = chunkAt(x, z);
        if (data == null) {
            return true;
        }
        return data.isProtected(x, y, z, surfaceLayers);
    }

    public void applyBlockChange(int x, int y, int z, int stateId) {
        ChunkData data = chunkAt(x, z);
        if (data != null) {
            data.applyBlockChange(x, y, z, stateId);
        }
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