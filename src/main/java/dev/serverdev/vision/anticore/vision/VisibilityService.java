package dev.serverdev.vision.anticore.vision;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import dev.serverdev.vision.anticore.AntiCorePlugin;
import dev.serverdev.vision.anticore.api.MaskedChunk;
import dev.serverdev.vision.anticore.config.PluginConfig;
import dev.serverdev.vision.anticore.mask.LayerRegistry;
import dev.serverdev.vision.anticore.packet.PacketGuard;
import dev.serverdev.vision.anticore.world.WorldCache;
import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.visibility.PlayerVisibility;
import dev.serverdev.vision.core.visibility.VisibilityBuffer;
import dev.serverdev.vision.core.visibility.VisibilityEngine;
import dev.serverdev.vision.core.visibility.VisibilitySettings;
import dev.serverdev.vision.core.world.ChunkData;
import dev.serverdev.vision.core.world.WorldData;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Level;

/**
 * Schedules visibility computation, publishes per-player snapshots and resends
 * chunks whose visibility changed.
 *
 * <p>Expensive ray work runs on a small worker pool. The main thread only
 * snapshots player positions, drains finished results, diffs masks and sends
 * the resend packets. Terrain data is read-only from the workers' point of
 * view; block updates are serialized by the per-chunk section lock.</p>
 */
public final class VisibilityService {
    private static final class RuntimeState {
        final VisibilityBuffer buffer = new VisibilityBuffer();
        final Set<Long> pendingResends = new HashSet<>();
        /** Chunks touched by a real block edit; always resent even if the diff is below min-changed-blocks. */
        final Set<Long> forcedResends = new HashSet<>();
        long lastComputeTick = Long.MIN_VALUE / 2;
        final Map<Long, Long> sentChunks = new ConcurrentHashMap<>();
        double eyeX;
        double eyeY;
        double eyeZ;
        double velX;
        double velY;
        double velZ;
        double sampleX;
        double sampleY;
        double sampleZ;
        long sampleTick = Long.MIN_VALUE;
        float yaw;
        float pitch;
        boolean dirty = true;
        boolean inFlight;
        long generation;
        Map<Long, long[]> previous = Map.of();
    }

    private record Computed(UUID playerId, long generation, Map<Long, long[]> masks,
                            double eyeX, double eyeY, double eyeZ, float yaw, float pitch,
                            long nanos, Throwable error) {
    }

    private record DirtyBlock(UUID worldId, int x, int y, int z) {
    }

    private final AntiCorePlugin plugin;
    private final WorldCache worlds;
    private final LayerRegistry layers;
    private volatile PluginConfig config;
    private volatile VisibilityEngine engine;
    private volatile VisibilityEngine lookAheadEngine;
    private final ExecutorService workers;
    private final Map<UUID, PlayerVisibility> states = new ConcurrentHashMap<>();
    private final Map<UUID, RuntimeState> runtimes = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Computed> completed = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<DirtyBlock> dirtyBlocks = new ConcurrentLinkedQueue<>();

    private long tick;
    private int resendBudget;
    private final LongAdder totalComputeNanos = new LongAdder();
    private final LongAdder computeCount = new LongAdder();
    private final LongAdder dirtyComputes = new LongAdder();
    private final LongAdder movedComputes = new LongAdder();
    private final LongAdder blockChangeCalls = new LongAdder();
    private final LongAdder scheduledChunks = new LongAdder();
    private final LongAdder resendCount = new LongAdder();
    private final LongAdder resendNanos = new LongAdder();

    public VisibilityService(AntiCorePlugin plugin, WorldCache worlds, LayerRegistry layers, PluginConfig config) {
        this.plugin = plugin;
        this.worlds = worlds;
        this.layers = layers;
        this.config = config;
        rebuildEngines(config);
        int threads = config.workerThreads();
        this.workers = threads <= 0 ? null : Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "AntiCore-Visibility");
            thread.setDaemon(true);
            return thread;
        });
    }

    public void reload(PluginConfig config) {
        this.config = config;
        rebuildEngines(config);
    }

    private void rebuildEngines(PluginConfig config) {
        VisibilitySettings visibility = config.visibility();
        this.engine = new VisibilityEngine(visibility);
        PluginConfig.LookAhead lookAhead = config.lookAhead();
        this.lookAheadEngine = lookAhead.enabled()
                ? new VisibilityEngine(new VisibilitySettings(visibility.revealRadius(), visibility.nearRadius(),
                visibility.dilationRadius(), lookAhead.rayCount(), visibility.backfillDepth()))
                : null;
    }

    public PlayerVisibility getOrCreate(Player player) {
        return states.computeIfAbsent(player.getUniqueId(), PlayerVisibility::new);
    }

    public PlayerVisibility get(Player player) {
        return states.get(player.getUniqueId());
    }

    public long epoch(Player player) {
        PlayerVisibility visibility = states.get(player.getUniqueId());
        return visibility == null ? 0L : visibility.epoch();
    }

    public void onJoin(Player player) {
        getOrCreate(player);
        RuntimeState runtime = runtimes.computeIfAbsent(player.getUniqueId(), id -> new RuntimeState());
        runtime.dirty = true;
    }

    public void onQuit(Player player) {
        states.remove(player.getUniqueId());
        RuntimeState runtime = runtimes.remove(player.getUniqueId());
        if (runtime != null) {
            runtime.generation++;
            runtime.buffer.clear();
        }
    }

    public void onWorldChange(Player player) {
        PlayerVisibility visibility = getOrCreate(player);
        visibility.clear();
        RuntimeState runtime = runtimes.computeIfAbsent(player.getUniqueId(), id -> new RuntimeState());
        runtime.generation++;
        runtime.inFlight = false;
        runtime.buffer.clear();
        runtime.previous = Map.of();
        runtime.pendingResends.clear();
        runtime.forcedResends.clear();
        runtime.sentChunks.clear();
        runtime.dirty = true;
        runtime.lastComputeTick = Long.MIN_VALUE / 2;
    }

    public void markDirty(Player player) {
        RuntimeState runtime = runtimes.get(player.getUniqueId());
        if (runtime != null) {
            runtime.dirty = true;
        }
    }

    /**
     * Called from the chunk listener. Records when a chunk was last sent so a
     * resend can never be delivered before the initial masked column it is
     * meant to correct.
     */
    public void markChunkSent(Player player, int chunkX, int chunkZ) {
        RuntimeState runtime = runtimes.get(player.getUniqueId());
        if (runtime != null) {
            runtime.dirty = true;
            runtime.sentChunks.put(WorldData.chunkKey(chunkX, chunkZ), System.nanoTime());
        }
    }

    public void onBlockChanged(World world, int x, int y, int z) {
        if (!config.enabled()) {
            return;
        }
        blockChangeCalls.increment();
        dirtyBlocks.add(new DirtyBlock(world.getUID(), x, y, z));
    }

    private void drainDirtyBlocks() {
        if (dirtyBlocks.isEmpty()) {
            return;
        }
        double radius = config.visibility().revealRadius();
        double radiusSq = radius * radius;
        DirtyBlock block;
        while ((block = dirtyBlocks.poll()) != null) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (!player.getWorld().getUID().equals(block.worldId())) {
                    continue;
                }
                Location eye = player.getEyeLocation();
                double dx = eye.getX() - (block.x() + 0.5);
                double dy = eye.getY() - (block.y() + 0.5);
                double dz = eye.getZ() - (block.z() + 0.5);
                if (dx * dx + dy * dy + dz * dz <= radiusSq) {
                    markDirty(player);
                    RuntimeState runtime = runtimes.get(player.getUniqueId());
                    if (runtime != null) {
                        // A real block edit (typically the player digging) moves the visibility
                        // boundary by only a few blocks - far below min-changed-blocks. Force a
                        // resend of the touched chunk(s) so the mining backfill stays real and
                        // digging never runs into stale replacer material.
                        int cx = block.x() >> 4;
                        int cz = block.z() >> 4;
                        runtime.forcedResends.add(WorldData.chunkKey(cx, cz));
                        int margin = Math.max(1, config.visibility().backfillDepth());
                        int lx = block.x() & 15;
                        int lz = block.z() & 15;
                        int minDx = lx < margin ? -1 : 0;
                        int maxDx = lx > 15 - margin ? 1 : 0;
                        int minDz = lz < margin ? -1 : 0;
                        int maxDz = lz > 15 - margin ? 1 : 0;
                        for (int ox = minDx; ox <= maxDx; ox++) {
                            for (int oz = minDz; oz <= maxDz; oz++) {
                                if (ox != 0 || oz != 0) {
                                    runtime.forcedResends.add(WorldData.chunkKey(cx + ox, cz + oz));
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    public void tick() {
        if (!config.enabled()) {
            return;
        }
        long now = System.nanoTime();
        long deadline = now + config.maxComputeMillisPerTick() * 1_000_000L;
        tick++;
        resendBudget = config.resend().maxChunksPerTick();
        drainDirtyBlocks();
        drainCompleted();
        for (Player player : Bukkit.getOnlinePlayers()) {
            try {
                processPlayer(player, deadline);
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING, "Visibility update failed for " + player.getName(), ex);
            }
            if (System.nanoTime() > deadline) {
                break;
            }
        }
        flushResends();
    }

    private void processPlayer(Player player, long deadline) {
        World world = player.getWorld();
        if (!config.worldEnabled(world.getName()) || !layers.hasEnabledLayer(world)) {
            return;
        }
        RuntimeState runtime = runtimes.computeIfAbsent(player.getUniqueId(), id -> new RuntimeState());
        sampleVelocity(player, runtime);
        Location eye = player.getEyeLocation();
        boolean dirty = runtime.dirty;
        boolean due = dirty || tick - runtime.lastComputeTick >= config.updateIntervalTicks();
        boolean movedEnough = false;
        if (due && !dirty) {
            double dx = eye.getX() - runtime.eyeX;
            double dy = eye.getY() - runtime.eyeY;
            double dz = eye.getZ() - runtime.eyeZ;
            movedEnough = Math.sqrt(dx * dx + dy * dy + dz * dz) >= config.movementThreshold();
            due = movedEnough;
        }
        if (!due || runtime.inFlight) {
            return;
        }
        if (dirty) {
            dirtyComputes.increment();
        } else if (movedEnough) {
            movedComputes.increment();
        }
        runtime.eyeX = eye.getX();
        runtime.eyeY = eye.getY();
        runtime.eyeZ = eye.getZ();
        runtime.yaw = eye.getYaw();
        runtime.pitch = eye.getPitch();
        WorldData data = worlds.world(world);
        if (data == null) {
            return;
        }
        UUID playerId = player.getUniqueId();
        long generation = runtime.generation;
        double eyeX = runtime.eyeX;
        double eyeY = runtime.eyeY;
        double eyeZ = runtime.eyeZ;
        float yaw = runtime.yaw;
        float pitch = runtime.pitch;
        double velX = runtime.velX;
        double velY = runtime.velY;
        double velZ = runtime.velZ;
        long hardDeadline = System.nanoTime() + 50_000_000L;
        if (workers == null) {
            Computed computed = compute(playerId, generation, data, eyeX, eyeY, eyeZ, yaw, pitch,
                    velX, velY, velZ, hardDeadline);
            publish(computed);
            return;
        }
        runtime.inFlight = true;
        workers.execute(() -> {
            Computed computed;
            try {
                computed = compute(playerId, generation, data, eyeX, eyeY, eyeZ, yaw, pitch,
                        velX, velY, velZ, hardDeadline);
            } catch (Throwable error) {
                computed = new Computed(playerId, generation, Map.of(), eyeX, eyeY, eyeZ, yaw, pitch, 0L, error);
            }
            completed.add(computed);
        });
    }

    private void sampleVelocity(Player player, RuntimeState runtime) {
        double x = player.getX();
        double y = player.getY();
        double z = player.getZ();
        if (runtime.sampleTick == tick - 1) {
            double dx = x - runtime.sampleX;
            double dy = y - runtime.sampleY;
            double dz = z - runtime.sampleZ;
            if (dx * dx + dy * dy + dz * dz < 64.0) {
                runtime.velX = clamp(dx, -2.0, 2.0);
                runtime.velY = clamp(dy, -2.0, 2.0);
                runtime.velZ = clamp(dz, -2.0, 2.0);
            } else {
                runtime.velX = 0.0;
                runtime.velY = 0.0;
                runtime.velZ = 0.0;
            }
        } else {
            runtime.velX = 0.0;
            runtime.velY = 0.0;
            runtime.velZ = 0.0;
        }
        runtime.sampleX = x;
        runtime.sampleY = y;
        runtime.sampleZ = z;
        runtime.sampleTick = tick;
    }

    private Computed compute(UUID playerId, long generation, WorldData data, double eyeX, double eyeY,
                             double eyeZ, float yaw, float pitch, double velX, double velY, double velZ,
                             long deadline) {
        long start = System.nanoTime();
        Map<Long, long[]> masks = engine.compute(data, eyeX, eyeY, eyeZ, deadline);
        VisibilityEngine lookAhead = this.lookAheadEngine;
        PluginConfig.LookAhead settings = config.lookAhead();
        if (lookAhead != null && settings.enabled()) {
            double px = eyeX + velX * settings.ticks();
            double py = eyeY + velY * settings.ticks();
            double pz = eyeZ + velZ * settings.ticks();
            double dx = px - eyeX;
            double dy = py - eyeY;
            double dz = pz - eyeZ;
            double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (length > 0.5) {
                double scale = Math.min(1.0, settings.maxBlocks() / length);
                px = eyeX + dx * scale;
                py = eyeY + dy * scale;
                pz = eyeZ + dz * scale;
                for (int attempt = 0; attempt < 4; attempt++) {
                    if ((data.flags((int) Math.floor(px), (int) Math.floor(py), (int) Math.floor(pz))
                            & BlockFlags.OCCLUDING) == 0) {
                        masks = merge(masks, lookAhead.compute(data, px, py, pz, deadline));
                        break;
                    }
                    px = (px + eyeX) * 0.5;
                    py = (py + eyeY) * 0.5;
                    pz = (pz + eyeZ) * 0.5;
                }
            }
        }
        return new Computed(playerId, generation, masks, eyeX, eyeY, eyeZ, yaw, pitch,
                System.nanoTime() - start, null);
    }

    private static Map<Long, long[]> merge(Map<Long, long[]> base, Map<Long, long[]> extra) {
        if (extra.isEmpty()) {
            return base;
        }
        Map<Long, long[]> result = new HashMap<>(base);
        for (Map.Entry<Long, long[]> entry : extra.entrySet()) {
            long[] existing = result.get(entry.getKey());
            if (existing == null) {
                result.put(entry.getKey(), entry.getValue());
            } else {
                long[] add = entry.getValue();
                for (int i = 0; i < existing.length; i++) {
                    existing[i] |= add[i];
                }
            }
        }
        return result;
    }

    private void drainCompleted() {
        int drained = 0;
        Computed computed;
        while ((computed = completed.poll()) != null) {
            publish(computed);
            if (++drained >= 4096) {
                break;
            }
        }
    }

    private void publish(Computed computed) {
        RuntimeState runtime = runtimes.get(computed.playerId());
        if (runtime == null) {
            return;
        }
        if (runtime.generation != computed.generation()) {
            // A newer generation owns inFlight now; this result is stale.
            return;
        }
        runtime.inFlight = false;
        if (computed.error() != null) {
            plugin.getLogger().log(Level.WARNING, "Visibility compute failed for " + computed.playerId(),
                    computed.error());
            return;
        }
        Player player = Bukkit.getPlayer(computed.playerId());
        if (player == null || !player.isOnline()) {
            return;
        }
        PlayerVisibility visibility = getOrCreate(player);
        Map<Long, long[]> merged = runtime.buffer.merge(computed.masks(), tick, config.persistenceTicks());
        Map<Long, long[]> previous = runtime.previous;
        visibility.publish(merged, computed.eyeX(), computed.eyeY(), computed.eyeZ(),
                computed.yaw(), computed.pitch());
        runtime.previous = merged;
        runtime.lastComputeTick = tick;
        runtime.dirty = false;
        computeCount.increment();
        totalComputeNanos.add(computed.nanos());
        enqueueResends(runtime, previous, merged, player);
    }

    private void enqueueResends(RuntimeState runtime, Map<Long, long[]> previous, Map<Long, long[]> current,
                                Player player) {
        int minChanged = config.resend().minChangedBlocks();
        Set<Long> changedChunks = new HashSet<>();
        for (Map.Entry<Long, long[]> entry : current.entrySet()) {
            long[] old = previous.get(entry.getKey());
            int changed = old == null ? bitCount(entry.getValue()) : bitDifference(old, entry.getValue());
            if (changed >= minChanged || (old == null && changed > 0)) {
                changedChunks.add(chunkKeyOfSection(entry.getKey()));
            }
        }
        for (Long key : previous.keySet()) {
            if (!current.containsKey(key) && bitCount(previous.get(key)) >= minChanged) {
                changedChunks.add(chunkKeyOfSection(key));
            }
        }
        if (!runtime.forcedResends.isEmpty()) {
            changedChunks.addAll(runtime.forcedResends);
            runtime.forcedResends.clear();
        }
        if (changedChunks.isEmpty()) {
            return;
        }
        scheduledChunks.add(changedChunks.size());
        List<Long> sorted = new ArrayList<>(changedChunks);
        int pcx = player.getLocation().getBlockX() >> 4;
        int pcz = player.getLocation().getBlockZ() >> 4;
        sorted.sort((a, b) -> Integer.compare(distanceSq(a, pcx, pcz), distanceSq(b, pcx, pcz)));
        int limit = Math.min(sorted.size(), config.resend().maxChunksPerUpdate());
        for (int i = 0; i < limit; i++) {
            runtime.pendingResends.add(sorted.get(i));
        }
    }

    private void flushResends() {
        if (resendBudget <= 0) {
            return;
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            RuntimeState runtime = runtimes.get(player.getUniqueId());
            if (runtime == null || runtime.pendingResends.isEmpty()) {
                continue;
            }
            int pcx = player.getLocation().getBlockX() >> 4;
            int pcz = player.getLocation().getBlockZ() >> 4;
            List<Long> keys = new ArrayList<>(runtime.pendingResends);
            keys.sort((a, b) -> Integer.compare(distanceSq(a, pcx, pcz), distanceSq(b, pcx, pcz)));
            long now = System.nanoTime();
            for (Long key : keys) {
                Long sentAt = runtime.sentChunks.get(key);
                if (sentAt == null || now - sentAt < 20_000_000L) {
                    // The initial column has not been written yet (or was
                    // written a moment ago). Wait; otherwise a resend could
                    // arrive before the packet it is meant to correct.
                    continue;
                }
                runtime.pendingResends.remove(key);
                int cx = (int) (key >> 32);
                int cz = key.intValue();
                if (Math.abs(cx - pcx) > 16 || Math.abs(cz - pcz) > 16) {
                    continue;
                }
                if (resendChunk(player, cx, cz)) {
                    // Keep the send record: a later visibility change must be
                    // able to resend this chunk again.
                    resendBudget--;
                    if (resendBudget <= 0) {
                        return;
                    }
                }
            }
        }
    }

    private boolean resendChunk(Player player, int chunkX, int chunkZ) {
        World world = player.getWorld();
        WorldCache.CachedColumn cached = worlds.cachedColumn(world, chunkX, chunkZ);
        if (cached == null) {
            return false;
        }
        PlayerVisibility visibility = states.get(player.getUniqueId());
        MaskedChunk masked = layers.apply(player, cached.data(), cached.column(), cached.light(), visibility);
        if (masked.column() == cached.column() && masked.light() == cached.light()) {
            return false;
        }
        if (plugin.debug()) {
            plugin.getLogger().info("RESEND player=" + player.getName() + " chunk=" + chunkX + "," + chunkZ);
        }
        WrapperPlayServerChunkData wrapper = new WrapperPlayServerChunkData(masked.column(), masked.light());
        long start = System.nanoTime();
        boolean previous = PacketGuard.SELF_SEND.get();
        PacketGuard.SELF_SEND.set(true);
        try {
            PacketEvents.getAPI().getPlayerManager().sendPacketSilently(player, wrapper);
        } finally {
            PacketGuard.SELF_SEND.set(previous);
        }
        resendCount.increment();
        resendNanos.add(System.nanoTime() - start);
        return true;
    }

    public void shutdown() {
        if (workers != null) {
            workers.shutdownNow();
            try {
                workers.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        states.clear();
        runtimes.clear();
        completed.clear();
        dirtyBlocks.clear();
    }

    public VisibilityEngine engine() {
        return engine;
    }

    public int trackedPlayers() {
        return states.size();
    }

    public double averageComputeMillis() {
        long count = computeCount.sum();
        return count == 0 ? 0.0 : totalComputeNanos.sum() / 1_000_000.0 / count;
    }

    public long computeCount() {
        return computeCount.sum();
    }

    public long resendCount() {
        return resendCount.sum();
    }

    public double averageResendMillis() {
        long count = resendCount.sum();
        return count == 0 ? 0.0 : resendNanos.sum() / 1_000_000.0 / count;
    }

    public String computeReasons() {
        return "dirty=" + dirtyComputes.sum() + " moved=" + movedComputes.sum()
                + " blockCalls=" + blockChangeCalls.sum() + " scheduled=" + scheduledChunks.sum();
    }

    public int workerThreads() {
        return config.workerThreads();
    }

    private static double clamp(double value, double min, double max) {
        return value < min ? min : Math.min(value, max);
    }

    private static long chunkKeyOfSection(long sectionKey) {
        int cx = (int) (sectionKey >> 38);
        if ((cx & 0x2000000) != 0) {
            cx |= ~0x3FFFFFF;
        }
        int cz = (int) ((sectionKey << 26) >> 38);
        if ((cz & 0x2000000) != 0) {
            cz |= ~0x3FFFFFF;
        }
        return ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
    }

    private static int bitCount(long[] mask) {
        int total = 0;
        for (long word : mask) {
            total += Long.bitCount(word);
        }
        return total;
    }

    private static int bitDifference(long[] a, long[] b) {
        int total = 0;
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            total += Long.bitCount(a[i] ^ b[i]);
        }
        return total;
    }

    private static int distanceSq(long chunkKey, int cx, int cz) {
        int x = (int) (chunkKey >> 32);
        int z = (int) chunkKey;
        int dx = x - cx;
        int dz = z - cz;
        return dx * dx + dz * dz;
    }
}