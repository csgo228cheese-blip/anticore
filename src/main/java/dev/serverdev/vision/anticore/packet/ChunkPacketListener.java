package dev.serverdev.vision.anticore.packet;

import com.github.retrooper.packetevents.event.PacketListener;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.LightData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import dev.serverdev.vision.anticore.AntiCorePlugin;
import dev.serverdev.vision.anticore.api.MaskedChunk;
import dev.serverdev.vision.anticore.world.WorldCache;
import dev.serverdev.vision.core.visibility.PlayerVisibility;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.concurrent.atomic.LongAdder;

/**
 * Caches the real chunk column and runs every registered mask layer before the
 * packet reaches the player.
 */
public final class ChunkPacketListener implements PacketListener {
    private final AntiCorePlugin plugin;
    private final LongAdder seen = new LongAdder();
    private final LongAdder changed = new LongAdder();
    private final LongAdder maskNanos = new LongAdder();
    private final LongAdder maskCalls = new LongAdder();

    public ChunkPacketListener(AntiCorePlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (PacketGuard.SELF_SEND.get() || !plugin.config().enabled()) {
            return;
        }
        if (event.getPacketType() != PacketType.Play.Server.CHUNK_DATA) {
            return;
        }
        Player player = event.getPlayer();
        if (player == null) {
            return;
        }
        WrapperPlayServerChunkData wrapper = new WrapperPlayServerChunkData(event);
        Column column = wrapper.getColumn();
        if (column == null) {
            return;
        }
        World world = player.getWorld();
        if (!plugin.config().worldEnabled(world.getName())) {
            return;
        }
        // A reload can tear the runtime down while an in-flight packet event
        // is still running on the Netty thread; skip masking in that window.
        WorldCache worlds = plugin.worlds();
        dev.serverdev.vision.anticore.vision.VisibilityService visibilityService = plugin.visibility();
        if (worlds == null || visibilityService == null) {
            return;
        }
        long start = System.nanoTime();
        LightData light = wrapper.getLightData();
        WorldCache.CachedColumn cached = worlds.cacheColumn(world, column, light);
        if (visibilityService.holdInitialChunk(player, column.getX(), column.getZ(), cached)) {
            // The join burst is buffered until a complete visibility pass
            // covers it; holding the packet keeps the real column cached.
            event.setCancelled(true);
            seen.increment();
            return;
        }
        // Never create a session here: queued chunk packets can arrive after the
        // player quit, and re-creating the state would leak it for the rest of
        // the server's uptime. Join creates it on the main thread instead.
        PlayerVisibility visibility = visibilityService.get(player);
        MaskedChunk masked = plugin.layers().apply(player, cached.data(), cached.column(), cached.light(), visibility);
        boolean modified = masked.column() != cached.column();
        if (modified) {
            wrapper.setColumn(masked.column());
        }
        if (masked.light() != cached.light()) {
            wrapper.setLightData(masked.light());
            modified = true;
        }
        if (modified) {
            event.markForReEncode(true);
            changed.increment();
        }
        maskNanos.add(System.nanoTime() - start);
        maskCalls.increment();
        seen.increment();
        visibilityService.markChunkSent(player, column.getX(), column.getZ());
        if (plugin.debug()) {
            plugin.getLogger().info("CHUNK player=" + player.getName() + " chunk=" + column.getX() + "," + column.getZ()
                    + " changed=" + modified + " light=" + (light != null)
                    + " vis=" + (visibility == null ? "null" : Integer.toString(visibility.masks().size())));
        }
    }

    public long seen() {
        return seen.sum();
    }

    public long changed() {
        return changed.sum();
    }

    public double averageMaskMillis() {
        long calls = maskCalls.sum();
        return calls == 0 ? 0.0 : maskNanos.sum() / 1_000_000.0 / calls;
    }
}