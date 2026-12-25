package dev.serverdev.vision.anticore.listener;

import dev.serverdev.vision.anticore.AntiCorePlugin;
import dev.serverdev.vision.anticore.world.PlayerBuildStore;
import io.papermc.paper.event.packet.PlayerChunkUnloadEvent;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockGrowEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockSpreadEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.server.RemoteServerCommandEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.event.world.WorldUnloadEvent;

public final class SessionListener implements Listener {
    private final AntiCorePlugin plugin;

    public SessionListener(AntiCorePlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        plugin.visibility().onJoin(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        plugin.visibility().onQuit(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (event.getFrom().getWorld() != event.getTo().getWorld()) {
            plugin.visibility().onWorldChange(event.getPlayer());
        } else if (event.getFrom().distanceSquared(event.getTo()) > 1.0) {
            plugin.visibility().onTeleport(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        plugin.visibility().onWorldChange(event.getPlayer());
    }


    // ------------------------------------------------------------------ stale terrain cache

    private void stale(Block block) {
        plugin.worlds().markBlockStale(block.getWorld(), block.getX(), block.getZ());
    }

    private PlayerBuildStore builds() {
        return plugin.playerBuilds();
    }

    private void placed(Block block) {
        PlayerBuildStore store = builds();
        if (store != null) {
            store.add(block.getWorld(), block.getX(), block.getY(), block.getZ());
        }
    }

    private void unplaced(Block block) {
        PlayerBuildStore store = builds();
        if (store != null) {
            store.remove(block.getWorld(), block.getX(), block.getY(), block.getZ());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        placed(event.getBlockPlaced());
        if (event instanceof BlockMultiPlaceEvent multi) {
            for (BlockState state : multi.getReplacedBlockStates()) {
                PlayerBuildStore store = builds();
                if (store != null) {
                    store.add(state.getWorld(), state.getX(), state.getY(), state.getZ());
                }
            }
        }
        stale(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        unplaced(event.getBlock());
        stale(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) {
        unplaced(event.getBlock());
        stale(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockFade(BlockFadeEvent event) {
        unplaced(event.getBlock());
        stale(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockForm(BlockFormEvent event) {
        unplaced(event.getBlock());
        stale(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockGrow(BlockGrowEvent event) {
        unplaced(event.getBlock());
        stale(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockSpread(BlockSpreadEvent event) {
        unplaced(event.getBlock());
        stale(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockFromTo(BlockFromToEvent event) {
        stale(event.getBlock());
        unplaced(event.getToBlock());
        stale(event.getToBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLeavesDecay(LeavesDecayEvent event) {
        unplaced(event.getBlock());
        stale(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent event) {
        unplaced(event.getBlock());
        stale(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        for (Block block : event.blockList()) {
            unplaced(block);
            stale(block);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        for (Block block : event.blockList()) {
            unplaced(block);
            stale(block);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        stale(event.getBlock());
        moveBuilds(event.getBlocks(), event.getDirection());
        for (Block block : event.getBlocks()) {
            stale(block);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        stale(event.getBlock());
        moveBuilds(event.getBlocks(), event.getDirection().getOppositeFace());
        for (Block block : event.getBlocks()) {
            stale(block);
        }
    }

    /**
     * Moves player-build provenance with piston-moved blocks. All sources and
     * destinations are cleared first, then provenance returns at the
     * destination of every moved block that had it.
     */
    private void moveBuilds(java.util.List<Block> blocks, BlockFace offset) {
        PlayerBuildStore store = builds();
        if (store == null || blocks.isEmpty()) {
            return;
        }
        int size = blocks.size();
        boolean[] wasPlaced = new boolean[size];
        Block[] destinations = new Block[size];
        for (int i = 0; i < size; i++) {
            Block block = blocks.get(i);
            World world = block.getWorld();
            wasPlaced[i] = store.touches(world, block.getX(), block.getY(), block.getZ());
            destinations[i] = block.getRelative(offset);
        }
        for (int i = 0; i < size; i++) {
            Block source = blocks.get(i);
            Block destination = destinations[i];
            World world = source.getWorld();
            store.remove(world, source.getX(), source.getY(), source.getZ());
            store.remove(world, destination.getX(), destination.getY(), destination.getZ());
        }
        for (int i = 0; i < size; i++) {
            if (wasPlaced[i]) {
                Block destination = destinations[i];
                store.add(destination.getWorld(), destination.getX(), destination.getY(), destination.getZ());
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onStructureGrow(StructureGrowEvent event) {
        for (org.bukkit.block.BlockState state : event.getBlocks()) {
            PlayerBuildStore store = builds();
            if (store != null) {
                store.remove(state.getWorld(), state.getX(), state.getY(), state.getZ());
            }
            stale(state.getBlock());
        }
    }

    // Console/RCON edits fire no block events. Mark the cached chunks of the
    // world stale on the next tick, after the command has actually run.
    @EventHandler(priority = EventPriority.MONITOR)
    public void onServerCommand(ServerCommandEvent event) {
        staleWorldAfterCommand(event.getCommand(), Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRemoteServerCommand(RemoteServerCommandEvent event) {
        staleWorldAfterCommand(event.getCommand(), Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        staleWorldAfterCommand(event.getMessage(), event.getPlayer().getWorld());
    }

    private void staleWorldAfterCommand(String raw, World world) {
        if (raw == null || world == null) {
            return;
        }
        String command = raw.startsWith("/") ? raw.substring(1) : raw;
        int space = command.indexOf(' ');
        String label = (space < 0 ? command : command.substring(0, space)).toLowerCase(java.util.Locale.ROOT);
        if (label.contains(":")) {
            label = label.substring(label.indexOf(':') + 1);
        }
        if (label.equals("setblock") || label.equals("fill") || label.equals("clone") || label.equals("place")) {
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> plugin.worlds().markAllStale(world));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChunkUnload(PlayerChunkUnloadEvent event) {
        plugin.visibility().forgetChunk(event.getPlayer(), event.getChunk().getX(), event.getChunk().getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        plugin.worlds().removeChunk(event.getWorld(), event.getChunk().getX(), event.getChunk().getZ());
        plugin.layers().onChunkUnload(event.getWorld(), event.getChunk().getX(), event.getChunk().getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldUnload(WorldUnloadEvent event) {
        PlayerBuildStore store = builds();
        if (store != null) {
            store.unloadWorld(event.getWorld());
        }
        plugin.worlds().removeWorld(event.getWorld());
        plugin.layers().onWorldUnload(event.getWorld());
    }
}