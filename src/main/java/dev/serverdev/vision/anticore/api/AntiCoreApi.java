package dev.serverdev.vision.anticore.api;

import dev.serverdev.vision.anticore.entity.EntityInfoService;
import dev.serverdev.vision.core.visibility.PlayerVisibility;
import dev.serverdev.vision.core.world.ChunkData;
import dev.serverdev.vision.core.world.WorldData;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Shared terrain and visibility service published by AntiCore through Bukkit's
 * {@code ServicesManager}.
 */
public interface AntiCoreApi {
    WorldData world(World world);

    ChunkData chunk(World world, int chunkX, int chunkZ);

    /** Block flags at a world position; {@code BlockFlags.AIR} for unloaded Y. */
    int flags(World world, int x, int y, int z);

    /** Protocol state id is water/lava/bubble column. */
    boolean isLiquidState(int stateId);

    /** Highest landscape block Y at the column (water/leaves/logs excluded), or {@code minHeight - 1} if unknown. */
    int surfaceY(World world, int x, int z);

    /** Highest grass-block anchor near the surface, or {@code minHeight - 1} when none. */
    int grassSurfaceY(World world, int x, int z);

    boolean isEnabled(World world);

    PlayerVisibility visibility(Player player);

    /** Increments every time a new visibility snapshot is published for the player. */
    long visibilityEpoch(Player player);

    boolean isVisible(Player player, int x, int y, int z);

    /** True when the block is below the protected surface band and not visible. */
    boolean isHidden(Player player, int x, int y, int z, int surfaceLayers);

    /** Requests a fresh visibility computation for the player on the next tick. */
    void markDirty(Player player);

    /** Registers a chunk mask layer. Layers are called in ascending {@link ChunkMaskLayer#order()}. */
    void registerLayer(Plugin owner, ChunkMaskLayer layer);

    /** Unregisters all layers owned by the plugin. */
    void unregisterLayers(Plugin owner);

    /** Player-information hiding and decoy service. */
    EntityInfoService entityInfo();

    /** True when line-of-sight rays test the target's own block cell (strict endpoint handling). */
    boolean strictRaycast();
}