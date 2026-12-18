package dev.serverdev.vision.anticore.api;

import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.LightData;
import dev.serverdev.vision.core.visibility.PlayerVisibility;
import dev.serverdev.vision.core.world.ChunkData;
import org.bukkit.World;
import org.bukkit.entity.Player;

/**
 * A consumer-owned transformation of a chunk column on its way to a player.
 *
 * <p>Layers are applied in ascending {@link #order()} for both initial chunk
 * sends and visibility-driven resends. Implementations must be thread-safe:
 * initial sends run on Netty threads, resends on the main thread.</p>
 */
public interface ChunkMaskLayer {
    /** Lower runs first. AntiOre uses 100 so it sees the real ores; AntiFreecam uses 200. */
    default int order() {
        return 0;
    }

    boolean enabled(World world);

    MaskedChunk mask(Player player, ChunkData data, Column column, LightData light, PlayerVisibility visibility);

    default void onBlockChange(World world, int x, int y, int z) {
    }

    default void onChunkUnload(World world, int chunkX, int chunkZ) {
    }

    default void onWorldUnload(World world) {
    }
}