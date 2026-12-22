package dev.serverdev.vision.anticore.api;

import dev.serverdev.vision.anticore.AntiCorePlugin;
import dev.serverdev.vision.anticore.entity.EntityInfoService;
import dev.serverdev.vision.anticore.mask.LayerRegistry;
import dev.serverdev.vision.anticore.vision.VisibilityService;
import dev.serverdev.vision.anticore.world.WorldCache;
import dev.serverdev.vision.core.api.VisionService;
import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.visibility.PlayerVisibility;
import dev.serverdev.vision.core.world.ChunkData;
import dev.serverdev.vision.core.world.WorldData;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.UUID;

public final class AntiCoreApiImpl implements AntiCoreApi, VisionService {
    private final AntiCorePlugin plugin;
    private volatile WorldCache worlds;
    private volatile VisibilityService visibility;
    private final LayerRegistry layers;

    public AntiCoreApiImpl(AntiCorePlugin plugin, WorldCache worlds, VisibilityService visibility,
                           LayerRegistry layers) {
        this.plugin = plugin;
        this.worlds = worlds;
        this.visibility = visibility;
        this.layers = layers;
    }

    /**
     * Points an existing service instance at the runtime created by
     * {@code /anticore reload}. Consumers keep the API reference they loaded on
     * enable, so re-creating the object would leave them with a cache that was
     * cleared by the reload.
     */
    public void rebind(WorldCache worlds, VisibilityService visibility) {
        this.worlds = worlds;
        this.visibility = visibility;
    }

    @Override
    public WorldData world(World world) {
        return worlds.world(world);
    }

    @Override
    public ChunkData chunk(World world, int chunkX, int chunkZ) {
        WorldData data = worlds.world(world);
        return data == null ? null : data.chunk(chunkX, chunkZ);
    }

    @Override
    public int flags(World world, int x, int y, int z) {
        WorldData data = worlds.world(world);
        return data == null ? BlockFlags.AIR : data.flags(x, y, z);
    }

    @Override
    public boolean isLiquidState(int stateId) {
        return dev.serverdev.vision.core.block.BlockFlags.isLiquid(worlds.classifier().flags(stateId));
    }

    @Override
    /** Highest landscape block Y at the column (water/leaves/logs excluded). */
    public int surfaceY(World world, int x, int z) {
        WorldData data = worlds.world(world);
        return data == null ? world.getMinHeight() - 1 : data.surfaceY(x, z);
    }

    @Override
    public int grassSurfaceY(World world, int x, int z) {
        WorldData data = worlds.world(world);
        return data == null ? world.getMinHeight() - 1 : data.grassSurfaceY(x, z);
    }

    @Override
    public boolean isEnabled(World world) {
        return plugin.config().enabled() && plugin.config().worldEnabled(world.getName());
    }

    @Override
    public PlayerVisibility visibility(Player player) {
        return visibility.get(player);
    }

    @Override
    public long visibilityEpoch(Player player) {
        return visibility.epoch(player);
    }

    @Override
    public boolean isVisible(Player player, int x, int y, int z) {
        PlayerVisibility state = visibility.get(player);
        return state != null && state.isVisible(x, y, z);
    }

    @Override
    public boolean isHidden(Player player, int x, int y, int z, int surfaceLayers) {
        WorldData data = worlds.world(player.getWorld());
        if (data == null) {
            return false;
        }
        ChunkData chunk = data.chunkAt(x, z);
        if (chunk == null || chunk.isProtected(x, y, z, surfaceLayers)) {
            return false;
        }
        PlayerVisibility state = visibility.get(player);
        return state == null || !state.isVisible(x, y, z);
    }

    @Override
    public void markDirty(Player player) {
        visibility.markDirty(player);
    }

    @Override
    public void registerLayer(Plugin owner, ChunkMaskLayer layer) {
        layers.register(owner, layer);
    }

    @Override
    public void unregisterLayers(Plugin owner) {
        layers.unregister(owner);
    }

    @Override
    public EntityInfoService entityInfo() {
        return plugin.entityInfo();
    }

    @Override
    public boolean strictRaycast() {
        return plugin.config().strictRaycast();
    }

    // ------------------------------------------------------------------ VisionService

    @Override
    public boolean isBlockVisible(UUID playerId, UUID worldId, int x, int y, int z) {
        Player player = Bukkit.getPlayer(playerId);
        return player != null && isVisible(player, x, y, z);
    }

    @Override
    public boolean hasLineOfSight(UUID playerId, UUID worldId,
                                  double startX, double startY, double startZ,
                                  double endX, double endY, double endZ) {
        World world = Bukkit.getWorld(worldId);
        if (world == null) {
            return false;
        }
        WorldData data = worlds.world(world);
        return data != null && visibility.engine().hasLineOfSight(data, startX, startY, startZ, endX, endY, endZ);
    }

    @Override
    public int surfaceY(UUID worldId, int x, int z) {
        World world = Bukkit.getWorld(worldId);
        return world == null ? Integer.MIN_VALUE : surfaceY(world, x, z);
    }
}