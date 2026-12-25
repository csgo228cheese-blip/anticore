package dev.serverdev.vision.anticore.world;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.LightData;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import dev.serverdev.vision.core.block.BlockClassifier;
import dev.serverdev.vision.core.world.BlockTransparency;
import dev.serverdev.vision.core.world.ChunkData;
import dev.serverdev.vision.core.world.WorldData;
import org.bukkit.World;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Owns per-world terrain metadata. The first received column of a chunk is the
 * authoritative real snapshot; later (already masked) columns are ignored.
 */
public final class WorldCache {
    private static final int MAX_CHUNKS_PER_WORLD = 32_768;
    private static final long MIN_EVICT_AGE_MILLIS = 30_000L;

    public record CachedColumn(Column column, LightData light, ChunkData data, long cachedAt) {
    }

    public record RefreshRequest(World world, int chunkX, int chunkZ) {
    }

    private final BlockClassifier classifier;
    private final Function<World, BlockTransparency.Source> transparencySources;
    private final java.util.concurrent.atomic.LongAdder evictedChunks = new java.util.concurrent.atomic.LongAdder();
    private final int fallbackFillState;
    private final Map<UUID, WorldData> worlds = new ConcurrentHashMap<>();
    private final Map<UUID, ColumnStore> columns = new ConcurrentHashMap<>();
    private final Map<UUID, java.util.Set<Long>> stale = new ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<RefreshRequest> refreshes =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.Set<RefreshRequest> floatingDirtySet = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ConcurrentLinkedQueue<RefreshRequest> floatingDirtyQueue =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    public WorldCache(ClientVersion version) {
        this(version, Set.of(), Set.of(), world -> BlockTransparency.Source.NONE);
    }

    public WorldCache(ClientVersion version, Set<String> transparentBlocks, Set<String> opaqueBlocks,
                      Function<World, BlockTransparency.Source> transparencySources) {
        this.classifier = new BlockClassifier(version, transparentBlocks, opaqueBlocks);
        this.transparencySources = transparencySources == null
                ? world -> BlockTransparency.Source.NONE : transparencySources;
        WrappedBlockState stone = WrappedBlockState.getByString(version, "minecraft:stone");
        this.fallbackFillState = stone == null ? 1 : stone.getGlobalId();
    }

    public WorldData world(World world) {
        return worlds.computeIfAbsent(world.getUID(), id -> new WorldData(id, world.getName(),
                world.getMinHeight(), world.getMaxHeight(), classifier, fallbackFillState,
                transparencySources.apply(world)));
    }

    public BlockClassifier classifier() {
        return classifier;
    }

    public WorldData world(UUID worldId) {
        return worlds.get(worldId);
    }

    public CachedColumn cacheColumn(World world, Column column, LightData light) {
        WorldData data = world(world);
        long key = WorldData.chunkKey(column.getX(), column.getZ());
        ColumnStore worldColumns = columns.computeIfAbsent(world.getUID(),
                id -> new ColumnStore());
        CachedColumn existing = worldColumns.byKey.get(key);
        boolean staleChunk = isStale(world, key);
        if (!staleChunk && existing != null && sameHeightmaps(existing.column(), column)) {
            // The same chunk is sent to every player in view. Reusing the parsed
            // ChunkData avoids rebuilding the surface scan for every viewer;
            // block changes are applied to the shared data as they arrive.
            return existing;
        }
        clearStale(world, key);
        // Share the column's BaseChunk[] array: ChunkData#applyBlockChange may need to
        // replace a null (empty) section, and the cached real column must see that
        // replacement too. Section objects themselves are mutated in place.
        ChunkData created = new ChunkData(column.getX(), column.getZ(), data.minSectionY(), data.sectionCount(),
                column.getChunks(), classifier, data.defaultFillStateId(),
                data.transparencyForChunk(column.getX(), column.getZ()));
        CachedColumn cached;
        synchronized (worldColumns) {
            data.putChunk(created);
            cached = new CachedColumn(column, light, created, System.currentTimeMillis());
            Long victim = worldColumns.put(key, cached, MAX_CHUNKS_PER_WORLD, MIN_EVICT_AGE_MILLIS);
            if (victim != null) {
                data.removeChunk((int) (victim >> 32), victim.intValue());
                clearStale(world, victim);
                evictedChunks.increment();
            }
        }
        enqueueChanged(world, data.reclassifyFloatingAround(created.chunkX(), created.chunkZ()), created);
        return cached;
    }

    private void enqueueChanged(World world, List<ChunkData> changed, ChunkData skip) {
        if (changed == null || changed.isEmpty()) {
            return;
        }
        for (ChunkData data : changed) {
            if (data == skip) {
                continue;
            }
            refreshes.add(new RefreshRequest(world, data.chunkX(), data.chunkZ()));
        }
    }

    /** Re-sends every changed column; used after a deferred floating reclassification. */
    public void requestRefreshes(World world, List<ChunkData> changed, ChunkData skip) {
        enqueueChanged(world, changed, skip);
    }

    public RefreshRequest pollRefresh() {
        return refreshes.poll();
    }

    public void clearRefreshes() {
        refreshes.clear();
    }

    private void markFloatingDirty(World world, int chunkX, int chunkZ) {
        RefreshRequest request = new RefreshRequest(world, chunkX, chunkZ);
        if (floatingDirtySet.add(request)) {
            floatingDirtyQueue.add(request);
        }
    }

    /**
     * Returns the next chunk whose local landscape bitsets were invalidated by
     * a block edit, once per chunk/world even if a fill changed many blocks.
     */
    public RefreshRequest pollFloatingDirty() {
        while (true) {
            RefreshRequest request = floatingDirtyQueue.poll();
            if (request == null) {
                return null;
            }
            if (floatingDirtySet.remove(request)) {
                return request;
            }
        }
    }

    private static boolean sameHeightmaps(Column a, Column b) {
        if (a == null || b == null || a.hasHeightMaps() != b.hasHeightMaps()) {
            return false;
        }
        if (!a.hasHeightMaps()) {
            return false;
        }
        Map<com.github.retrooper.packetevents.protocol.world.chunk.HeightmapType, long[]> left = a.getHeightmaps();
        Map<com.github.retrooper.packetevents.protocol.world.chunk.HeightmapType, long[]> right = b.getHeightmaps();
        if (left == null || right == null) {
            return left == right;
        }
        if (!left.keySet().equals(right.keySet())) {
            return false;
        }
        for (Map.Entry<com.github.retrooper.packetevents.protocol.world.chunk.HeightmapType, long[]> entry : left.entrySet()) {
            long[] other = right.get(entry.getKey());
            if (other == null || !java.util.Arrays.equals(entry.getValue(), other)) {
                return false;
            }
        }
        return true;
    }

    public CachedColumn cachedColumn(World world, int chunkX, int chunkZ) {
        ColumnStore worldColumns = columns.get(world.getUID());
        if (worldColumns == null) {
            return null;
        }
        return worldColumns.byKey.get(WorldData.chunkKey(chunkX, chunkZ));
    }

    public dev.serverdev.vision.core.world.ChunkData.BlockUpdate applyBlockChange(World world, int x, int y, int z, int stateId) {
        WorldData data = worlds.get(world.getUID());
        if (data == null) {
            return null;
        }
        // A packet-carried change updates the shared column directly; the chunk
        // is no longer stale for the next incoming real column packet.
        clearStale(world, WorldData.chunkKey(x >> 4, z >> 4));
        dev.serverdev.vision.core.world.ChunkData.BlockUpdate update = data.applyBlockChange(x, y, z, stateId);
        dev.serverdev.vision.core.world.ChunkData chunk = data.chunk(x >> 4, z >> 4);
        if (update != null && chunk != null && chunk.needsFloatingRebuild()) {
            markFloatingDirty(world, x >> 4, z >> 4);
        }
        return update;
    }

    /** Marks a chunk whose server-side blocks may have changed without a packet update. */
    public void markChunkStale(World world, int chunkX, int chunkZ) {
        stale.computeIfAbsent(world.getUID(), id -> ConcurrentHashMap.newKeySet())
                .add(WorldData.chunkKey(chunkX, chunkZ));
    }

    public void markBlockStale(World world, int x, int z) {
        markChunkStale(world, x >> 4, z >> 4);
    }

    public void markAllStale(World world) {
        ColumnStore worldColumns = columns.get(world.getUID());
        if (worldColumns == null || worldColumns.byKey.isEmpty()) {
            return;
        }
        if (world.getPlayers().isEmpty()) {
            // Console fills in an empty world produce no packet updates.
            // A new viewer must not seed a pass from old columns before
            // their replacement packets arrive.
            removeWorld(world);
            return;
        }
        java.util.Set<Long> set = stale.computeIfAbsent(world.getUID(), id -> ConcurrentHashMap.newKeySet());
        set.addAll(worldColumns.byKey.keySet());
    }

    private boolean isStale(World world, long key) {
        java.util.Set<Long> set = stale.get(world.getUID());
        return set != null && set.contains(key);
    }

    private void clearStale(World world, long key) {
        java.util.Set<Long> set = stale.get(world.getUID());
        if (set != null) {
            set.remove(key);
        }
    }

    public void removeChunk(World world, int chunkX, int chunkZ) {
        WorldData data = worlds.get(world.getUID());
        ColumnStore worldColumns = columns.get(world.getUID());
        if (worldColumns == null) {
            if (data != null) {
                data.removeChunk(chunkX, chunkZ);
            }
            return;
        }
        // Keep terrain and both column indexes consistent with concurrent packet
        // writes. The next load will reclassify the neighbourhood.
        synchronized (worldColumns) {
            long key = WorldData.chunkKey(chunkX, chunkZ);
            if (data != null) {
                data.removeChunk(chunkX, chunkZ);
            }
            worldColumns.remove(key);
            clearStale(world, key);
        }
    }

    public void removeWorld(World world) {
        worlds.remove(world.getUID());
        columns.remove(world.getUID());
        stale.remove(world.getUID());
    }

    public void clear() {
        worlds.clear();
        columns.clear();
        stale.clear();
        refreshes.clear();
        floatingDirtySet.clear();
        floatingDirtyQueue.clear();
    }

    // Packet reads stay concurrent. Writers hold the store lock across both
    // indexes and WorldData mutations. A replacement gets a fresh age, while
    // a cache hit keeps its original age. No full scan at the soft limit.
    static final class ColumnStore {
        private final ConcurrentHashMap<Long, CachedColumn> byKey = new ConcurrentHashMap<>();
        private final java.util.LinkedHashMap<Long, CachedColumn> byAge = new java.util.LinkedHashMap<>();

        Long put(Long key, CachedColumn value, int limit, long minAge) {
            byKey.put(key, value);
            byAge.putLast(key, value);
            if (byAge.size() <= limit) {
                return null;
            }
            var oldest = byAge.firstEntry();
            if (value.cachedAt() - oldest.getValue().cachedAt() < minAge) {
                return null;
            }
            remove(oldest.getKey());
            return oldest.getKey();
        }

        void remove(Long key) {
            byKey.remove(key);
            byAge.remove(key);
        }

        int size() {
            return byKey.size();
        }
    }

    public int maxChunksPerWorld() {
        return MAX_CHUNKS_PER_WORLD;
    }

    public long evictedChunks() {
        return evictedChunks.sum();
    }

    public int cachedChunks() {
        int total = 0;
        for (ColumnStore map : columns.values()) {
            total += map.size();
        }
        return total;
    }

    public int worldCount() {
        return worlds.size();
    }
}