package dev.serverdev.vision.anticore.mask;

import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.LightData;
import dev.serverdev.vision.anticore.api.ChunkMaskLayer;
import dev.serverdev.vision.anticore.api.MaskedChunk;
import dev.serverdev.vision.core.visibility.PlayerVisibility;
import dev.serverdev.vision.core.world.ChunkData;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Ordered set of consumer chunk transformations. Initial chunk sends run on
 * Netty threads and resends run on the main thread, so the registry and every
 * layer must be thread-safe.
 */
public final class LayerRegistry {
    private record Entry(Plugin owner, ChunkMaskLayer layer) {
    }

    private final List<Entry> entries = new CopyOnWriteArrayList<>();

    public void register(Plugin owner, ChunkMaskLayer layer) {
        entries.removeIf(entry -> entry.owner() == owner && entry.layer().getClass() == layer.getClass());
        entries.add(new Entry(owner, layer));
        List<Entry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparingInt(entry -> entry.layer().order()));
        entries.clear();
        entries.addAll(sorted);
    }

    public void unregister(Plugin owner) {
        entries.removeIf(entry -> entry.owner() == owner);
    }

    public boolean hasEnabledLayer(World world) {
        for (Entry entry : entries) {
            if (entry.layer().enabled(world)) {
                return true;
            }
        }
        return false;
    }

    public MaskedChunk apply(Player player, ChunkData data, Column column, LightData light,
                             PlayerVisibility visibility) {
        Column currentColumn = column;
        LightData currentLight = light;
        for (Entry entry : entries) {
            ChunkMaskLayer layer = entry.layer();
            if (!layer.enabled(player.getWorld())) {
                continue;
            }
            MaskedChunk result = layer.mask(player, data, currentColumn, currentLight, visibility);
            if (result != null) {
                currentColumn = result.column() == null ? currentColumn : result.column();
                currentLight = result.light() == null ? currentLight : result.light();
            }
        }
        return new MaskedChunk(currentColumn, currentLight);
    }

    public void onBlockChange(World world, int x, int y, int z, ChunkData.BlockUpdate update) {
        for (Entry entry : entries) {
            entry.layer().onBlockChange(world, x, y, z, update);
        }
    }

    public void onChunkUnload(World world, int chunkX, int chunkZ) {
        for (Entry entry : entries) {
            entry.layer().onChunkUnload(world, chunkX, chunkZ);
        }
    }

    public void onWorldUnload(World world) {
        for (Entry entry : entries) {
            entry.layer().onWorldUnload(world);
        }
    }

    public int size() {
        return entries.size();
    }
}