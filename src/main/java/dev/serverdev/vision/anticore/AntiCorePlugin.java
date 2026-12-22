package dev.serverdev.vision.anticore;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListener;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import dev.serverdev.vision.anticore.api.AntiCoreApi;
import dev.serverdev.vision.anticore.api.AntiCoreApiImpl;
import dev.serverdev.vision.anticore.command.AntiCoreCommand;
import dev.serverdev.vision.anticore.config.ConfigLoader;
import dev.serverdev.vision.anticore.config.Messages;
import dev.serverdev.vision.anticore.config.PluginConfig;
import dev.serverdev.vision.anticore.entity.EntityInfoService;
import dev.serverdev.vision.anticore.listener.SessionListener;
import dev.serverdev.vision.anticore.mask.LayerRegistry;
import dev.serverdev.vision.anticore.packet.BlockPacketListener;
import dev.serverdev.vision.anticore.packet.ChunkPacketListener;
import dev.serverdev.vision.anticore.vision.VisibilityService;
import dev.serverdev.vision.anticore.world.PlayerBuildStore;
import dev.serverdev.vision.anticore.world.WorldCache;
import dev.serverdev.vision.core.api.VisionService;
import dev.serverdev.vision.core.world.BlockTransparency;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;

public final class AntiCorePlugin extends JavaPlugin {
    private PluginConfig config;
    private Messages messages;
    private WorldCache worlds;
    // Layers are owned by consumer plugins and must survive /anticore reload.
    private final LayerRegistry layers = new LayerRegistry();
    private final EntityInfoService entityInfo = new EntityInfoService();
    private VisibilityService visibility;
    private AntiCoreApiImpl api;
    private ClientVersion clientVersion;
    private ScheduledTask tickTask;
    private final List<PacketListenerCommon> packetListeners = new ArrayList<>();
    private SessionListener sessionListener;
    private ChunkPacketListener chunkListener;
    private PlayerBuildStore playerBuilds;
    private BukkitTask buildsSaveTask;
    private volatile boolean debug;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (!new File(getDataFolder(), "messages.yml").exists()) {
            saveResource("messages.yml", false);
        }
        if (PacketEvents.getAPI() == null) {
            getLogger().severe("PacketEvents is not initialized; disabling AntiCore");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        startRuntime();
        dev.serverdev.vision.anticore.diag.UpdateChecker.check(this, "csgo228cheese-blip/AntiCore");
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
                event.registrar().register("anticore", List.of("acore"), new AntiCoreCommand(this)));
    }

    @Override
    public void onDisable() {
        stopRuntime();
        if (api != null) {
            getServer().getServicesManager().unregister(AntiCoreApi.class, api);
            getServer().getServicesManager().unregister(VisionService.class, api);
            api = null;
        }
    }

    private void startRuntime() {
        config = ConfigLoader.load(this, getLogger());
        messages = Messages.load(this);
        debug = config.debug();
        entityInfo.configure(config.entityInfo().spoofVisible());
        clientVersion = PacketEvents.getAPI().getServerManager().getVersion().toClientVersion();
        PluginConfig.Landscape landscape = config.landscape();
        if (landscape.playerBuildsTransparent()) {
            playerBuilds = new PlayerBuildStore(getLogger(), new File(getDataFolder(), "player-builds"));
        }
        PlayerBuildStore activeBuilds = playerBuilds;
        worlds = new WorldCache(clientVersion, landscape.transparentBlocks(), landscape.opaqueBlocks(),
                world -> activeBuilds == null ? BlockTransparency.Source.NONE : activeBuilds.sourceFor(world));
        visibility = new VisibilityService(this, worlds, layers, config);
        if (api == null) {
            api = new AntiCoreApiImpl(this, worlds, visibility, layers);
            getServer().getServicesManager().register(AntiCoreApi.class, api, this, ServicePriority.Normal);
            getServer().getServicesManager().register(VisionService.class, api, this, ServicePriority.Normal);
        } else {
            // Keep the service object: consumers cache the reference they loaded
            // on enable and would otherwise keep the cleared pre-reload cache.
            api.rebind(worlds, visibility);
        }
        getServer().getPluginManager().registerEvents(sessionListener = new SessionListener(this), this);

        chunkListener = new ChunkPacketListener(this);
        BlockPacketListener blockListener = new BlockPacketListener(this);
        registerPacketListener(chunkListener, PacketListenerPriority.HIGHEST);
        registerPacketListener(blockListener, PacketListenerPriority.HIGHEST);

        tickTask = getServer().getGlobalRegionScheduler().runAtFixedRate(this, task -> {
            try {
                visibility.tick();
            } catch (RuntimeException ex) {
                getLogger().log(Level.SEVERE, "Visibility tick failed", ex);
            }
        }, 1L, 1L);
        if (playerBuilds != null) {
            buildsSaveTask = getServer().getScheduler().runTaskTimerAsynchronously(this, () -> {
                try {
                    playerBuilds.saveDirty();
                } catch (RuntimeException ex) {
                    getLogger().log(Level.WARNING, "Could not persist player builds", ex);
                }
            }, 600L, 600L);
        }
        getLogger().info("AntiCore enabled (workers=" + config.workerThreads()
                + ", reveal-radius=" + config.visibility().revealRadius()
                + ", prediction-depth=" + config.visibility().prediction().depth()
                + ", threshold=" + config.movementThreshold()
                + ", look-ahead=" + config.lookAhead().enabled()
                + " (" + config.lookAhead().ticks() + "t/" + config.lookAhead().maxBlocks() + "b))");
    }

    private void stopRuntime() {
        if (tickTask != null) {
            tickTask.cancel();
            tickTask = null;
        }
        if (buildsSaveTask != null) {
            buildsSaveTask.cancel();
            buildsSaveTask = null;
        }
        if (playerBuilds != null) {
            playerBuilds.close();
            playerBuilds = null;
        }
        for (PacketListenerCommon listener : packetListeners) {
            PacketEvents.getAPI().getEventManager().unregisterListener(listener);
        }
        packetListeners.clear();
        if (sessionListener != null) {
            HandlerList.unregisterAll(sessionListener);
            sessionListener = null;
        }
        if (visibility != null) {
            visibility.shutdown();
            visibility = null;
        }
        if (worlds != null) {
            worlds.clear();
            worlds = null;
        }
        chunkListener = null;
    }

    private void registerPacketListener(PacketListener listener, PacketListenerPriority priority) {
        packetListeners.add(PacketEvents.getAPI().getEventManager().registerListener(listener, priority));
    }

    public void reloadPlugin() {
        stopRuntime();
        startRuntime();
        // The old cache is gone. Re-send the neighbourhood so every registered
        // layer can rebuild its masked view with the new configuration.
        Set<Long> chunks = new HashSet<>();
        int radius = Math.max(2, Math.min(8, getServer().getViewDistance()));
        for (Player player : getServer().getOnlinePlayers()) {
            visibility.onJoin(player);
            int cx = player.getLocation().getBlockX() >> 4;
            int cz = player.getLocation().getBlockZ() >> 4;
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    chunks.add((((long) (cx + dx)) << 32) ^ ((cz + dz) & 0xFFFFFFFFL));
                }
            }
        }
        for (long key : chunks) {
            int cx = (int) (key >> 32);
            int cz = (int) key;
            for (World world : getServer().getWorlds()) {
                if (!world.getPlayers().isEmpty()) {
                    world.refreshChunk(cx, cz);
                }
            }
        }
    }

    public PluginConfig config() {
        return config;
    }

    public Messages messages() {
        return messages;
    }

    public WorldCache worlds() {
        return worlds;
    }

    public LayerRegistry layers() {
        return layers;
    }

    public EntityInfoService entityInfo() {
        return entityInfo;
    }

    public VisibilityService visibility() {
        return visibility;
    }

    public AntiCoreApi anticore() {
        return api;
    }

    public ChunkPacketListener chunkListener() {
        return chunkListener;
    }

    public PlayerBuildStore playerBuilds() {
        return playerBuilds;
    }

    public ClientVersion clientVersion() {
        return clientVersion;
    }

    public boolean debug() {
        return debug;
    }

    public boolean toggleDebug() {
        debug = !debug;
        return debug;
    }
}