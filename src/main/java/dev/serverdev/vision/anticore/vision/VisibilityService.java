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
import dev.serverdev.vision.core.visibility.SpaceVisibility;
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
        volatile SpaceVisibility.State space = new SpaceVisibility.State();
        boolean spaceIncomplete;
        /** Sections changed by unpublished partial passes of the current pass. */
        final Set<Long> pendingChanged = new HashSet<>();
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
        /** Next publish must diff every mask (join, teleport, world change). */
        boolean fullDiff = true;
        boolean inFlight;
        long generation;
        Map<Long, long[]> previous = Map.of();
        /** Initial chunk burst: packets are held until visibility for them is ready. */
        boolean joining;
        long joinAtNanos;
        long lastHeldNanos;
        boolean holdEnded;
        final Set<Long> heldChunks = new HashSet<>();
        final List<Long> initialQueue = new ArrayList<>();
    }

    private record Computed(UUID playerId, long generation, Map<Long, long[]> masks,
                            long[] changedSections, boolean passComplete,
                            double eyeX, double eyeY, double eyeZ, float yaw, float pitch,
                            long nanos, boolean incomplete, Throwable error) {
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
    /**
     * Dedicated single resend thread: masks and writes chunk resends off the
     * server thread, in submission order. Encoding a chunk packet on the main
     * thread was the largest AntiCore contribution to movement MSPT.
     */
    private final ExecutorService resendWorker;
    private static final int MAX_QUEUED_RESENDS = 512;
    private final java.util.concurrent.atomic.AtomicInteger queuedResends =
            new java.util.concurrent.atomic.AtomicInteger();

    private long tick;
    private int resendBudget;
    private final LongAdder totalComputeNanos = new LongAdder();
    private final LongAdder computeCount = new LongAdder();
    private final LongAdder dirtyComputes = new LongAdder();
    private final LongAdder movedComputes = new LongAdder();
    private final LongAdder blockChangeCalls = new LongAdder();
    private final LongAdder scheduledChunks = new LongAdder();
    private final LongAdder resendCount = new LongAdder();
    private final LongAdder initialSendCount = new LongAdder();
    private final LongAdder resendNanos = new LongAdder();
    private final LongAdder resendSkippedMissingColumn = new LongAdder();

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
        this.resendWorker = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "AntiCore-Resend");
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
        runtime.pendingChanged.clear();
        runtime.previous = Map.of();
        runtime.dirty = true;
        runtime.fullDiff = false;
        runtime.joining = true;
        runtime.joinAtNanos = System.nanoTime();
        runtime.lastHeldNanos = 0L;
        runtime.holdEnded = false;
        runtime.heldChunks.clear();
        runtime.initialQueue.clear();
    }

    public void onQuit(Player player) {
        states.remove(player.getUniqueId());
        RuntimeState runtime = runtimes.remove(player.getUniqueId());
        if (runtime != null) {
            runtime.generation++;
            runtime.buffer.clear();
            runtime.heldChunks.clear();
            runtime.initialQueue.clear();
        }
    }

    /**
     * Same-world teleport: drop the old visibility snapshot but keep the
     * sent-chunk timestamps, otherwise pending resends for already loaded
     * chunks are skipped forever (sentChunks.get(key) == null).
     */
    public void onTeleport(Player player) {
        PlayerVisibility visibility = getOrCreate(player);
        visibility.clear();
        RuntimeState runtime = runtimes.computeIfAbsent(player.getUniqueId(), id -> new RuntimeState());
        runtime.generation++;
        runtime.inFlight = false;
        // Keep the explored-section buffer: a same-world teleport must not wipe
        // what the player has already mapped.
        runtime.previous = Map.of();
        runtime.pendingChanged.clear();
        runtime.pendingResends.clear();
        runtime.forcedResends.clear();
        runtime.joining = false;
        runtime.holdEnded = false;
        runtime.heldChunks.clear();
        runtime.initialQueue.clear();
        runtime.dirty = true;
        runtime.fullDiff = true;
        runtime.lastComputeTick = Long.MIN_VALUE / 2;
    }

    public void onWorldChange(Player player) {
        PlayerVisibility visibility = getOrCreate(player);
        visibility.clear();
        RuntimeState runtime = runtimes.computeIfAbsent(player.getUniqueId(), id -> new RuntimeState());
        runtime.generation++;
        runtime.inFlight = false;
        runtime.buffer.clear();
        runtime.space = new SpaceVisibility.State();
        runtime.spaceIncomplete = false;
        runtime.previous = Map.of();
        runtime.pendingChanged.clear();
        runtime.pendingResends.clear();
        runtime.forcedResends.clear();
        runtime.sentChunks.clear();
        runtime.joining = false;
        runtime.holdEnded = false;
        runtime.heldChunks.clear();
        runtime.initialQueue.clear();
        runtime.dirty = true;
        runtime.fullDiff = true;
        runtime.lastComputeTick = Long.MIN_VALUE / 2;
    }

    /**
     * Holds an initial chunk packet while the join burst is still arriving.
     * The real column is already cached; the packet is sent once, after a
     * complete visibility pass covers it, instead of being sent masked and
     * then replaced several times while the rest of the view arrives.
     */
    public boolean holdInitialChunk(Player player, int chunkX, int chunkZ) {
        RuntimeState runtime = runtimes.get(player.getUniqueId());
        if (runtime == null || !runtime.joining || !config.enabled()
                || !config.worldEnabled(player.getWorld().getName())
                || !layers.hasEnabledLayer(player.getWorld())) {
            return false;
        }
        runtime.heldChunks.add(WorldData.chunkKey(chunkX, chunkZ));
        runtime.lastHeldNanos = System.nanoTime();
        runtime.space.chunkLoaded();
        runtime.dirty = true;
        return true;
    }

    private static final long JOIN_QUIET_NANOS = 300_000_000L;
    private static final long JOIN_MAX_NANOS = 8_000_000_000L;
    private static final long JOIN_EMPTY_NANOS = 2_000_000_000L;

    private void updateHolds(long now) {
        for (RuntimeState runtime : runtimes.values()) {
            if (!runtime.joining || runtime.holdEnded) {
                continue;
            }
            long age = now - runtime.joinAtNanos;
            boolean quiet = !runtime.heldChunks.isEmpty() && now - runtime.lastHeldNanos >= JOIN_QUIET_NANOS;
            boolean empty = runtime.heldChunks.isEmpty() && age >= JOIN_EMPTY_NANOS;
            if (quiet || empty || age >= JOIN_MAX_NANOS) {
                runtime.holdEnded = true;
                runtime.dirty = true;
                runtime.lastComputeTick = Long.MIN_VALUE / 2;
            }
        }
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
            SpaceVisibility.State space = runtime.space;
            if (space != null) {
                space.chunkLoaded();
            }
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
                RuntimeState runtime = runtimes.get(player.getUniqueId());
                if (runtime != null) {
                    runtime.space.blockChanged(block.x(), block.y(), block.z());
                    markDirty(player);
                }
                Location eye = player.getEyeLocation();
                double dx = eye.getX() - (block.x() + 0.5);
                double dy = eye.getY() - (block.y() + 0.5);
                double dz = eye.getZ() - (block.z() + 0.5);
                if (runtime != null && dx * dx + dy * dy + dz * dz <= radiusSq) {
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

    public void tick() {
        if (!config.enabled()) {
            return;
        }
        long now = System.nanoTime();
        long deadline = now + config.maxComputeMillisPerTick() * 1_000_000L;
        tick++;
        resendBudget = config.resend().maxChunksPerTick();
        updateHolds(now);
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
        prepareResends();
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
        boolean due = dirty || runtime.spaceIncomplete
                || tick - runtime.lastComputeTick >= config.updateIntervalTicks();
        boolean movedEnough = false;
        if (due && !dirty && !runtime.spaceIncomplete) {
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
        SpaceVisibility.State space = runtime.space;
        if (workers == null) {
            Computed computed = compute(playerId, generation, data, space, eyeX, eyeY, eyeZ, yaw, pitch,
                    velX, velY, velZ, System.nanoTime() + 80_000_000L);
            publish(computed);
            return;
        }
        runtime.inFlight = true;
        workers.execute(() -> {
            // Start the budget when the worker actually runs. A queued task
            // whose main-thread deadline already expired used to abort with
            // zero rays and publish an empty (all-stone) snapshot.
            long workerDeadline = System.nanoTime() + 80_000_000L;
            Computed computed;
            try {
                computed = compute(playerId, generation, data, space, eyeX, eyeY, eyeZ, yaw, pitch,
                        velX, velY, velZ, workerDeadline);
            } catch (Throwable error) {
                computed = new Computed(playerId, generation, Map.of(), new long[0], false,
                        eyeX, eyeY, eyeZ, yaw, pitch, 0L, false, error);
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

    private Computed compute(UUID playerId, long generation, WorldData data, SpaceVisibility.State space,
                             double eyeX, double eyeY, double eyeZ, float yaw, float pitch,
                             double velX, double velY, double velZ, long deadline) {
        long start = System.nanoTime();
        SpaceVisibility.Result result = engine.computeSpace(data, space, eyeX, eyeY, eyeZ,
                config.movementThreshold(), deadline, config.maxCachedSections());
        return new Computed(playerId, generation, result.masks(), result.changedSections(),
                result.passComplete(), eyeX, eyeY, eyeZ, yaw, pitch, System.nanoTime() - start,
                result.incomplete(), null);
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
        runtime.spaceIncomplete = computed.incomplete();
        runtime.lastComputeTick = tick;
        if (!computed.passComplete()) {
            // A pass that ran out of budget is an internal step: publishing it
            // would reveal a growing pyramid of chunks. Keep accumulating and
            // send one complete batch when the pass finishes.
            if (!runtime.joining) {
                for (long key : computed.changedSections()) {
                    runtime.pendingChanged.add(key);
                }
            }
            return;
        }
        PlayerVisibility visibility = getOrCreate(player);
        // SpaceVisibility.State already keeps every explored section for the
        // session. The old VisibilityBuffer merged by OR-ing into the freshly
        // computed arrays, which would mutate the copy-on-write snapshot
        // arrays that the published visibility map still references.
        Map<Long, long[]> merged = computed.masks();
        Map<Long, long[]> previous = runtime.previous;
        visibility.publish(merged, computed.eyeX(), computed.eyeY(), computed.eyeZ(),
                computed.yaw(), computed.pitch());
        runtime.previous = merged;
        runtime.dirty = false;
        computeCount.increment();
        totalComputeNanos.add(computed.nanos());
        if (runtime.joining) {
            runtime.pendingChanged.clear();
            if (runtime.holdEnded && !computed.incomplete()) {
                startInitialRelease(runtime, player);
            }
            return;
        }
        long[] changed = computed.changedSections();
        if (!runtime.pendingChanged.isEmpty()) {
            long[] all = new long[changed.length + runtime.pendingChanged.size()];
            System.arraycopy(changed, 0, all, 0, changed.length);
            int i = changed.length;
            for (Long key : runtime.pendingChanged) {
                all[i++] = key;
            }
            runtime.pendingChanged.clear();
            changed = all;
        }
        enqueueResends(runtime, previous, merged, changed, player);
    }

    /**
     * Ends the join hold and queues the buffered chunks for a rate-limited
     * first send, already masked with the complete visibility snapshot.
     */
    private void startInitialRelease(RuntimeState runtime, Player player) {
        runtime.joining = false;
        runtime.holdEnded = false;
        runtime.pendingChanged.clear();
        runtime.pendingResends.clear();
        runtime.initialQueue.clear();
        runtime.initialQueue.addAll(runtime.heldChunks);
        runtime.heldChunks.clear();
        int pcx = player.getLocation().getBlockX() >> 4;
        int pcz = player.getLocation().getBlockZ() >> 4;
        runtime.initialQueue.sort((a, b) -> Integer.compare(distanceSq(a, pcx, pcz), distanceSq(b, pcx, pcz)));
    }

    private void enqueueResends(RuntimeState runtime, Map<Long, long[]> previous, Map<Long, long[]> current,
                                long[] changedSections, Player player) {
        int minChanged = config.resend().minChangedBlocks();
        Set<Long> changedChunks = new HashSet<>();
        long[] keys = changedSections;
        if (runtime.fullDiff) {
            runtime.fullDiff = false;
            keys = new long[current.size()];
            int i = 0;
            for (Long key : current.keySet()) {
                keys[i++] = key;
            }
        }
        for (long sectionKey : keys) {
            long[] now = current.get(sectionKey);
            if (now == null) {
                continue;
            }
            long[] old = previous.get(sectionKey);
            int changed = old == null ? bitCount(now) : bitDifference(old, now);
            int revealed = old == null ? changed : revealedBits(old, now);
            // A single newly visible ore or cave-face block must reach the client
            // even though it is far below min-changed-blocks. Hiding-only changes
            // still go through the threshold to avoid resend churn.
            if (revealed > 0 || changed >= minChanged || (old == null && changed > 0)) {
                changedChunks.add(chunkKeyOfSection(sectionKey));
            }
        }
        for (Map.Entry<Long, long[]> entry : previous.entrySet()) {
            if (!current.containsKey(entry.getKey()) && bitCount(entry.getValue()) >= minChanged) {
                changedChunks.add(chunkKeyOfSection(entry.getKey()));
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

    /**
     * Hands pending chunks to the dedicated resend thread, nearest first.
     * Only quick bookkeeping runs on the main thread; masking and packet
     * encoding happen off-thread and in order.
     */
    private void prepareResends() {
        if (resendBudget <= 0) {
            return;
        }
        drainInitial();
        if (resendBudget <= 0) {
            return;
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            RuntimeState runtime = runtimes.get(player.getUniqueId());
            if (runtime == null || runtime.pendingResends.isEmpty()) {
                continue;
            }
            if (queuedResends.get() >= MAX_QUEUED_RESENDS) {
                return;
            }
            int pcx = player.getLocation().getBlockX() >> 4;
            int pcz = player.getLocation().getBlockZ() >> 4;
            List<Long> keys = new ArrayList<>(runtime.pendingResends);
            keys.sort((a, b) -> Integer.compare(distanceSq(a, pcx, pcz), distanceSq(b, pcx, pcz)));
            long now = System.nanoTime();
            for (Long key : keys) {
                if (resendBudget <= 0 || queuedResends.get() >= MAX_QUEUED_RESENDS) {
                    return;
                }
                Long sentAt = runtime.sentChunks.get(key);
                if (sentAt == null || now - sentAt < 20_000_000L) {
                    // The initial column has not been written yet (or was
                    // written a moment ago). Wait; otherwise a resend could
                    // arrive before the packet it is meant to correct.
                    continue;
                }
                int cx = (int) (key >> 32);
                int cz = key.intValue();
                if (Math.abs(cx - pcx) > 16 || Math.abs(cz - pcz) > 16) {
                    continue;
                }
                runtime.pendingResends.remove(key);
                World world = player.getWorld();
                WorldCache.CachedColumn cached = worlds.cachedColumn(world, cx, cz);
                if (cached == null) {
                    resendSkippedMissingColumn.increment();
                    if (plugin.debug()) {
                        plugin.getLogger().warning("RESEND skipped: cached column missing for "
                                + player.getName() + " chunk=" + cx + "," + cz);
                    }
                    continue;
                }
                PlayerVisibility visibility = states.get(player.getUniqueId());
                UUID playerId = player.getUniqueId();
                UUID worldId = world.getUID();
                var user = PacketEvents.getAPI().getPlayerManager().getUser(player);
                if (user == null) {
                    continue;
                }
                resendBudget--;
                queuedResends.incrementAndGet();
                resendWorker.execute(() -> sendResend(playerId, worldId, user, cached, visibility, cx, cz));
            }
        }
    }

    /** Sends held initial columns at a client-friendly rate, nearest first, already masked. */
    private void drainInitial() {
        int initialBudget = Math.min(resendBudget, 8);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (initialBudget <= 0 || queuedResends.get() >= MAX_QUEUED_RESENDS) {
                return;
            }
            RuntimeState runtime = runtimes.get(player.getUniqueId());
            if (runtime == null || runtime.initialQueue.isEmpty()) {
                continue;
            }
            var user = PacketEvents.getAPI().getPlayerManager().getUser(player);
            if (user == null) {
                continue;
            }
            World world = player.getWorld();
            UUID playerId = player.getUniqueId();
            UUID worldId = world.getUID();
            long generation = runtime.generation;
            long now = System.nanoTime();
            java.util.Iterator<Long> iterator = runtime.initialQueue.iterator();
            while (iterator.hasNext() && initialBudget > 0 && queuedResends.get() < MAX_QUEUED_RESENDS) {
                long key = iterator.next();
                iterator.remove();
                int cx = (int) (key >> 32);
                int cz = (int) key;
                WorldCache.CachedColumn cached = worlds.cachedColumn(world, cx, cz);
                if (cached == null) {
                    resendSkippedMissingColumn.increment();
                    continue;
                }
                runtime.sentChunks.put(key, now);
                resendBudget--;
                initialBudget--;
                queuedResends.incrementAndGet();
                resendWorker.execute(() -> sendInitial(playerId, generation, worldId, user, cached, cx, cz));
            }
        }
    }

    private void sendInitial(UUID playerId, long generation, UUID worldId,
                             com.github.retrooper.packetevents.protocol.player.User user,
                             WorldCache.CachedColumn cached, int chunkX, int chunkZ) {
        try {
            RuntimeState runtime = runtimes.get(playerId);
            if (runtime == null || runtime.generation != generation) {
                return;
            }
            Player player = Bukkit.getPlayer(playerId);
            if (player == null || !player.isOnline() || !player.getWorld().getUID().equals(worldId)) {
                return;
            }
            PlayerVisibility visibility = states.get(playerId);
            MaskedChunk masked = layers.apply(player, cached.data(), cached.column(),
                    cached.light(), visibility);
            WrapperPlayServerChunkData wrapper = new WrapperPlayServerChunkData(masked.column(), masked.light());
            long start = System.nanoTime();
            boolean previous = PacketGuard.SELF_SEND.get();
            PacketGuard.SELF_SEND.set(true);
            try {
                user.sendPacketSilently(wrapper);
            } finally {
                PacketGuard.SELF_SEND.set(previous);
            }
            initialSendCount.increment();
            resendNanos.add(System.nanoTime() - start);
        } catch (Throwable error) {
            plugin.getLogger().log(Level.WARNING,
                    "Initial chunk send failed for " + playerId + " chunk=" + chunkX + "," + chunkZ, error);
        } finally {
            queuedResends.decrementAndGet();
        }
    }

    private void sendResend(UUID playerId, UUID worldId,
                            com.github.retrooper.packetevents.protocol.player.User user,
                            WorldCache.CachedColumn cached, PlayerVisibility visibility,
                            int chunkX, int chunkZ) {
        try {
            Player player = Bukkit.getPlayer(playerId);
            if (player == null || !player.isOnline()) {
                return;
            }
            if (!player.getWorld().getUID().equals(worldId)) {
                return;
            }
            MaskedChunk masked = layers.apply(player, cached.data(), cached.column(),
                    cached.light(), visibility);
            if (masked.column() == cached.column() && masked.light() == cached.light()) {
                return;
            }
            if (plugin.debug()) {
                plugin.getLogger().info("RESEND player=" + player.getName()
                        + " chunk=" + chunkX + "," + chunkZ);
            }
            WrapperPlayServerChunkData wrapper = new WrapperPlayServerChunkData(masked.column(), masked.light());
            long start = System.nanoTime();
            boolean previous = PacketGuard.SELF_SEND.get();
            PacketGuard.SELF_SEND.set(true);
            try {
                user.sendPacketSilently(wrapper);
            } finally {
                PacketGuard.SELF_SEND.set(previous);
            }
            resendCount.increment();
            resendNanos.add(System.nanoTime() - start);
        } catch (Throwable error) {
            plugin.getLogger().log(Level.WARNING,
                    "Resend failed for " + playerId + " chunk=" + chunkX + "," + chunkZ, error);
        } finally {
            queuedResends.decrementAndGet();
        }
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
        resendWorker.shutdownNow();
        try {
            resendWorker.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        queuedResends.set(0);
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

    public long initialSendCount() {
        return initialSendCount.sum();
    }

    public long resendSkippedMissingColumn() {
        return resendSkippedMissingColumn.sum();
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

    /** Bits set in the new mask but not in the old one (newly revealed blocks). */
    private static int revealedBits(long[] oldMask, long[] newMask) {
        int total = 0;
        for (int i = 0; i < Math.min(oldMask.length, newMask.length); i++) {
            total += Long.bitCount(newMask[i] & ~oldMask[i]);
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