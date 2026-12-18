package dev.serverdev.vision.anticore.world;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.LightData;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import dev.serverdev.vision.core.block.BlockClassifier;
import dev.serverdev.vision.core.world.ChunkData;
import dev.serverdev.vision.core.world.WorldData;
import org.bukkit.World;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Owns per-world terrain metadata. The first received column of a chunk is the
 * authoritative real snapshot; later (already masked) columns are ignored.
 */
public final class WorldCache {
    public record CachedColumn(Column column, LightData light, ChunkData data, long cachedAt) {
    }

    private final BlockClassifier classifier;
    private final int fallbackFillState;
    private final Map<UUID, WorldData> worlds = new ConcurrentHashMap<>();
    private final Map<UUID, Map<Long, CachedColumn>> columns = new ConcurrentHashMap<>();

    public WorldCache(ClientVersion version) {
        this.classifier = new BlockClassifier(version);
        WrappedBlockState stone = WrappedBlockState.getByString(version, "minecraft:stone");
        this.fallbackFillState = stone == null ? 1 : stone.getGlobalId();
    }

    public WorldData world(World world) {
        return worlds.computeIfAbsent(world.getUID(), id -> new WorldData(id, world.getName(),
                world.getMinHeight(), world.getMaxHeight(), classifier, fallbackFillState));
    }

    public WorldData world(UUID worldId) {
        return worlds.get(worldId);
    }

    public CachedColumn cacheColumn(World world, Column column, LightData light) {
        WorldData data = world(world);
        long key = WorldData.chunkKey(column.getX(), column.getZ());
        Map<Long, CachedColumn> worldColumns = columns.computeIfAbsent(world.getUID(),
                id -> new ConcurrentHashMap<>());
        CachedColumn existing = worldColumns.get(key);
        if (existing != null && sameHeightmaps(existing.column(), column)) {
            // The same chunk is sent to every player in view. Reusing the parsed
            // ChunkData avoids rebuilding the surface scan for every viewer;
            // block changes are applied to the shared data as they arrive.
            return existing;
        }
        ChunkData created = new ChunkData(column.getX(), column.getZ(), data.minSectionY(), data.sectionCount(),
                column.getChunks().clone(), classifier, data.defaultFillStateId());
        data.putChunk(created);
        CachedColumn cached = new CachedColumn(column, light, created, System.currentTimeMillis());
        worldColumns.put(key, cached);
        return cached;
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
        Map<Long, CachedColumn> worldColumns = columns.get(world.getUID());
        if (worldColumns == null) {
            return null;
        }
        return worldColumns.get(WorldData.chunkKey(chunkX, chunkZ));
    }

    public void applyBlockChange(World world, int x, int y, int z, int stateId) {
        WorldData data = worlds.get(world.getUID());
        if (data != null) {
            data.applyBlockChange(x, y, z, stateId);
        }
    }

    public void removeChunk(World world, int chunkX, int chunkZ) {
        WorldData data = worlds.get(world.getUID());
        if (data != null) {
            data.removeChunk(chunkX, chunkZ);
        }
        Map<Long, CachedColumn> worldColumns = columns.get(world.getUID());
        if (worldColumns != null) {
            worldColumns.remove(WorldData.chunkKey(chunkX, chunkZ));
        }
    }

    public void removeWorld(World world) {
        worlds.remove(world.getUID());
        columns.remove(world.getUID());
    }

    public void clear() {
        worlds.clear();
        columns.clear();
    }

    public int cachedChunks() {
        int total = 0;
        for (Map<Long, CachedColumn> map : columns.values()) {
            total += map.size();
        }
        return total;
    }

    public int worldCount() {
        return worlds.size();
    }
}