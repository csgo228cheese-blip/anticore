package dev.serverdev.vision.anticore.packet;

import com.github.retrooper.packetevents.event.PacketListener;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange;
import dev.serverdev.vision.anticore.AntiCorePlugin;
import dev.serverdev.vision.core.block.BlockFlags;
import org.bukkit.World;

/**
 * Keeps the shared terrain cache in sync with block changes. Actual packet
 * filtering stays in the consumer plugins.
 */
public final class BlockPacketListener implements PacketListener {
    private final AntiCorePlugin plugin;

    public BlockPacketListener(AntiCorePlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (PacketGuard.SELF_SEND.get() || !plugin.config().enabled()) {
            return;
        }
        Object player = event.getPlayer();
        if (player == null) {
            return;
        }
        var type = event.getPacketType();
        if (type == PacketType.Play.Server.BLOCK_CHANGE) {
            WrapperPlayServerBlockChange wrapper = new WrapperPlayServerBlockChange(event);
            apply((org.bukkit.entity.Player) player, wrapper.getBlockPosition(), wrapper.getBlockId());
        } else if (type == PacketType.Play.Server.MULTI_BLOCK_CHANGE) {
            WrapperPlayServerMultiBlockChange wrapper = new WrapperPlayServerMultiBlockChange(event);
            WrapperPlayServerMultiBlockChange.EncodedBlock[] blocks = wrapper.getBlocks();
            if (blocks == null) {
                return;
            }
            org.bukkit.entity.Player bukkitPlayer = (org.bukkit.entity.Player) player;
            for (WrapperPlayServerMultiBlockChange.EncodedBlock block : blocks) {
                apply(bukkitPlayer, new Vector3i(block.getX(), block.getY(), block.getZ()), block.getBlockId());
            }
        }
    }

    private void apply(org.bukkit.entity.Player player, Vector3i position, int stateId) {
        World world = player.getWorld();
        var worlds = plugin.worlds();
        var visibility = plugin.visibility();
        if (worlds == null || visibility == null) {
            // In-flight event during /anticore reload: the runtime is being
            // replaced and the refreshed chunks will rebuild the cache.
            return;
        }
        int x = position.getX();
        int y = position.getY();
        int z = position.getZ();
        dev.serverdev.vision.core.world.ChunkData.BlockUpdate update =
                worlds.applyBlockChange(world, x, y, z, stateId);
        if (update == null) {
            return;
        }
        plugin.layers().onBlockChange(world, x, y, z, update);
        var classifier = worlds.world(world).classifier();
        int oldFlags = classifier.flags(update.oldStateId());
        int newFlags = classifier.flags(stateId);
        boolean occlusionChanged = ((oldFlags ^ newFlags) & BlockFlags.OCCLUDING) != 0;
        boolean transparentOverride = ((oldFlags | newFlags) & BlockFlags.TRANSPARENT_OVERRIDE) != 0;
        var builds = plugin.playerBuilds();
        boolean buildTouched = builds != null && builds.touches(world, x, y, z);
        if (occlusionChanged || transparentOverride || buildTouched) {
            visibility.onBlockChanged(world, x, y, z);
        }
        if (plugin.debug()) {
            WrappedBlockState state = WrappedBlockState.getByGlobalId(
                    plugin.clientVersion(), stateId, false);
            plugin.getLogger().info("BLOCK " + x + "," + y + "," + z + " -> "
                    + (state == null ? stateId : state.getType().getName()));
        }
    }
}