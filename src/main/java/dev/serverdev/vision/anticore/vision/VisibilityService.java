package dev.serverdev.vision.anticore.vision;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.netty.channel.ChannelHelper;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange;
import dev.serverdev.vision.anticore.AntiCorePlugin;
import dev.serverdev.vision.anticore.api.MaskedChunk;
import dev.serverdev.vision.anticore.config.PluginConfig;
import dev.serverdev.vision.anticore.mask.LayerRegistry;
import dev.serverdev.vision.anticore.packet.PacketGuard;
import dev.serverdev.vision.anticore.world.WorldCache;
import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.prediction.MovementLookAhead;
import dev.serverdev.vision.core.prediction.PredictionSettings;
import dev.serverdev.vision.core.util.Long2LongMap;
import dev.serverdev.vision.core.util.LongHashSet;
import dev.serverdev.vision.core.visibility.PlayerVisibility;
import dev.serverdev.vision.core.visibility.SharedVisibilityCache;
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
import java.util.Iterator;
import java.util.LinkedHashMap;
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
    /** Client state before the queued incremental resend: old masks and eye. */
    private record PendingBase(Map<Long, long[]> masks, double eyeX, double eyeY, double eyeZ) {
    }

    private static final java.util.concurrent.atomic.AtomicLong SESSION_SEQUENCE =
            new java.util.concurrent.atomic.AtomicLong();

    private static final class LookAheadPass {
        final SpaceVisibility.State scratch = new SpaceVisibility.State();
        MovementLookAhead.Eye emptyEye;
        long terrainVersion;
    }

    private static final class RuntimeState {
        /**
         * Unique per join. A counter that restarted at zero for every runtime
         * let queued sends from a fast previous session pass the generation
         * check against the new session and steal the single resend worker.
         */
        volatile long generation = SESSION_SEQUENCE.incrementAndGet();
        final VisibilityBuffer buffer = new VisibilityBuffer();
        /**
         * Null while the player is served by the shared snapshot cache; a
         * state is created lazily only when this player needs a private pass.
         */
        volatile SpaceVisibility.State space;
        /** Reused scratch state for the movement look-ahead pass; owned by one worker. */
        LookAheadPass lookAheadSpace;
        boolean spaceIncomplete;
        /** Sections changed by unpublished partial passes of the current pass. */
        final Set<Long> pendingChanged = new HashSet<>();
        /** Chunks awaiting incremental block updates, with their last-sent base masks. */
        final Map<Long, PendingBase> pendingResends = new LinkedHashMap<>();
        /** O(1) snapshot view of the current published visibility for resend workers. */
        PlayerVisibility cachedTargetView;
        long cachedTargetEpoch = Long.MIN_VALUE;
        long lastComputeTick = Long.MIN_VALUE / 2;
        // Chunk packets can arrive on Netty while the main thread drains resends.
        private final Long2LongMap sentChunks = new Long2LongMap(32);

        synchronized void sent(long key, long time) {
            sentChunks.put(key, time);
        }

        synchronized long sentAt(long key) {
            return sentChunks.get(key);
        }

        synchronized void forget(long key) {
            sentChunks.remove(key);
        }

        synchronized void resetSent() {
            sentChunks.clear();
        }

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
        volatile boolean dirty = true;
        /** Next publish must diff every mask (join, teleport, world change). */
        boolean fullDiff = true;
        volatile boolean inFlight;
        // A non-null world offers the idle private state to a single edit.
        // Changes of ownership are serialized, never the BFS or packet I/O.
        volatile UUID editWorld;
        volatile DirtyBlock earlyEdit;

        synchronized void invalidate() {
            editWorld = null;
            earlyEdit = null;
            generation = SESSION_SEQUENCE.incrementAndGet();
            if (inFlight) space = null;
            inFlight = false;
        }

        synchronized boolean takeForTick() {
            if (inFlight) return false;
            editWorld = null;
            return true;
        }

        Map<Long, long[]> previous = Map.of();
        double previousEyeX;
        double previousEyeY;
        double previousEyeZ;
        /** Initial chunk burst: packets are held until visibility for them is ready. */
        boolean joining;
        long joinAtNanos;
        long lastHeldNanos;
        boolean holdEnded;
        /** Shared cache claim held while this runtime builds the first stable snapshot. */
        boolean claimHeld;
        UUID claimWorldId;
        double claimEyeX;
        double claimEyeY;
        double claimEyeZ;
        final Set<Long> heldChunks = new HashSet<>();
        final Map<Long, WorldCache.CachedColumn> heldColumns = new HashMap<>();
        final List<Long> initialQueue = new ArrayList<>();
        final Map<Long, WorldCache.CachedColumn> initialColumns = new HashMap<>();
    }

    private record Computed(UUID playerId, long generation, Map<Long, long[]> masks,
                            PlayerVisibility.Prepared prepared,
                            long[] changedSections, boolean passComplete,
                            double eyeX, double eyeY, double eyeZ, float yaw, float pitch,
                            long nanos, boolean incomplete, Throwable error, boolean fromCache,
                            boolean cacheable, boolean cacheReady) {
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
    private final SharedVisibilityCache sharedCache;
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
    private int playerCursor;
    private int resendCursor;
    private int initialCursor;
    private final LongAdder totalComputeNanos = new LongAdder();
    private final LongAdder computeCount = new LongAdder();
    private final LongAdder earlyEdits = new LongAdder();
    private final LongAdder dirtyComputes = new LongAdder();
    private final LongAdder movedComputes = new LongAdder();
    private final LongAdder blockChangeCalls = new LongAdder();
    private final LongAdder scheduledChunks = new LongAdder();
    private final LongAdder resendCount = new LongAdder();
    private final LongAdder initialSendCount = new LongAdder();
    private final LongAdder resendNanos = new LongAdder();
    private final LongAdder resendSkippedMissingColumn = new LongAdder();
    private final LongAdder lookAheadSkipped = new LongAdder();
    private final LongAdder lookAheadRuns = new LongAdder();
    private final LongAdder lookAheadMerges = new LongAdder();
    private final LongAdder lookAheadNanos = new LongAdder();
    private static final long LOOK_AHEAD_BUDGET_NANOS = 12_000_000L;

    public VisibilityService(AntiCorePlugin plugin, WorldCache worlds, LayerRegistry layers, PluginConfig config) {
        this.plugin = plugin;
        this.worlds = worlds;
        this.layers = layers;
        this.config = config;
        PluginConfig.SharedCache cacheConfig = config.sharedCache();
        this.sharedCache = new SharedVisibilityCache(cacheConfig.enabled(), cacheConfig.maxEntries(),
                cacheConfig.cellSize());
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
        PluginConfig.SharedCache cacheConfig = config.sharedCache();
        sharedCache.configure(cacheConfig.enabled(), cacheConfig.maxEntries(), cacheConfig.cellSize());
        sharedCache.clear();
        rebuildEngines(config);
    }

    private void rebuildEngines(PluginConfig config) {
        VisibilitySettings visibility = config.visibility();
        this.engine = new VisibilityEngine(visibility);
        PluginConfig.LookAhead lookAhead = config.lookAhead();
        PredictionSettings p = visibility.prediction();
        PredictionSettings noCornerShell = new PredictionSettings(false, p.depth(), p.eyeRadius(), p.maxCells());
        this.lookAheadEngine = lookAhead.enabled()
                ? new VisibilityEngine(new VisibilitySettings(visibility.revealRadius(), visibility.nearRadius(),
                visibility.dilationRadius(), lookAhead.rayCount(), visibility.backfillDepth(), noCornerShell))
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
        releaseClaim(runtime);
        runtime.invalidate();
        runtime.pendingChanged.clear();
        runtime.pendingResends.clear();
        runtime.previous = Map.of();
        runtime.previousEyeX = 0.0;
        runtime.previousEyeY = 0.0;
        runtime.previousEyeZ = 0.0;
        runtime.space = null;
        runtime.lookAheadSpace = null;
        runtime.spaceIncomplete = false;
        runtime.dirty = true;
        runtime.fullDiff = false;
        runtime.joining = true;
        runtime.joinAtNanos = System.nanoTime();
        runtime.lastHeldNanos = 0L;
        runtime.holdEnded = false;
        runtime.heldChunks.clear();
        runtime.heldColumns.clear();
        runtime.initialQueue.clear();
        runtime.initialColumns.clear();
    }

    public void onQuit(Player player) {
        states.remove(player.getUniqueId());
        RuntimeState runtime = runtimes.remove(player.getUniqueId());
        if (runtime != null) {
            releaseClaim(runtime);
            runtime.invalidate();
            runtime.buffer.clear();
            runtime.heldChunks.clear();
            runtime.heldColumns.clear();
            runtime.initialQueue.clear();
            runtime.initialColumns.clear();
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
        releaseClaim(runtime);
        runtime.invalidate();
        // Keep the explored-section buffer: a same-world teleport must not wipe
        // what the player has already mapped.
        runtime.previous = Map.of();
        runtime.previousEyeX = 0.0;
        runtime.previousEyeY = 0.0;
        runtime.previousEyeZ = 0.0;
        runtime.pendingChanged.clear();
        runtime.pendingResends.clear();
        // Paper already considers held initial packets sent. A same-world
        // teleport keeps overlapping columns, so discarding either queue here
        // would leave permanent holes. Unload events retire columns we leave.
        runtime.spaceIncomplete = false;
        runtime.lookAheadSpace = null;
        runtime.velX = 0.0;
        runtime.velY = 0.0;
        runtime.velZ = 0.0;
        runtime.sampleTick = Long.MIN_VALUE;
        runtime.dirty = true;
        runtime.fullDiff = true;
        runtime.lastComputeTick = Long.MIN_VALUE / 2;
    }

    public void onWorldChange(Player player) {
        PlayerVisibility visibility = getOrCreate(player);
        visibility.clear();
        RuntimeState runtime = runtimes.computeIfAbsent(player.getUniqueId(), id -> new RuntimeState());
        releaseClaim(runtime);
        runtime.invalidate();
        runtime.buffer.clear();
        runtime.space = null;
        runtime.lookAheadSpace = null;
        runtime.spaceIncomplete = false;
        runtime.previous = Map.of();
        runtime.pendingChanged.clear();
        runtime.pendingResends.clear();
        runtime.resetSent();
        runtime.joining = false;
        runtime.holdEnded = false;
        runtime.heldChunks.clear();
        runtime.heldColumns.clear();
        runtime.initialQueue.clear();
        runtime.initialColumns.clear();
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
    public boolean holdInitialChunk(Player player, int chunkX, int chunkZ, WorldCache.CachedColumn cached) {
        RuntimeState runtime = runtimes.get(player.getUniqueId());
        if (runtime == null || !runtime.joining || !config.enabled()
                || !config.worldEnabled(player.getWorld().getName())
                || !layers.hasEnabledLayer(player.getWorld())) {
            return false;
        }
        long key = WorldData.chunkKey(chunkX, chunkZ);
        runtime.heldChunks.add(key);
        if (cached != null) {
            runtime.heldColumns.put(key, cached);
        }
        runtime.lastHeldNanos = System.nanoTime();
        if (runtime.space != null) {
            runtime.space.chunkLoaded();
        }
        runtime.dirty = true;
        return true;
    }

    private static final long JOIN_QUIET_NANOS = 100_000_000L;
    private static final long JOIN_MAX_NANOS = 500_000_000L;
    private static final long JOIN_EMPTY_NANOS = 500_000_000L;
    /** Initial columns are sent faster than incremental resends to avoid a login void. */
    private static final int INITIAL_CHUNKS_PER_TICK = 128;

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
            runtime.sent(WorldData.chunkKey(chunkX, chunkZ), System.nanoTime());
        }
    }

    /** Bound client delivery bookkeeping to the player's current view. */
    public void forgetChunk(Player player, int chunkX, int chunkZ) {
        RuntimeState runtime = runtimes.get(player.getUniqueId());
        if (runtime == null) return;
        long key = WorldData.chunkKey(chunkX, chunkZ);
        runtime.forget(key);
        runtime.pendingResends.remove(key);
        runtime.heldChunks.remove(key);
        runtime.heldColumns.remove(key);
        if (runtime.initialColumns.remove(key) != null) runtime.initialQueue.remove(key);
    }

    public void onBlockChanged(World world, int x, int y, int z) {
        if (!config.enabled()) {
            return;
        }
        blockChangeCalls.increment();
        DirtyBlock edit = new DirtyBlock(world.getUID(), x, y, z);
        // Give the first edit of a burst a head start between server ticks.
        // The normal queue still covers busy players and subsequent edits.
        if (workers != null && dirtyBlocks.isEmpty()) {
            WorldData data = worlds.world(edit.worldId());
            if (data != null) {
                double radius = config.visibility().revealRadius();
                runtimes.forEach((id, runtime) -> startEdit(id, runtime, data, edit, radius * radius));
            }
        }
        dirtyBlocks.add(edit);
    }

    private void startEdit(UUID id, RuntimeState runtime, WorldData data, DirtyBlock edit, double radiusSq) {
        if (!edit.worldId().equals(runtime.editWorld)) return;
        synchronized (runtime) {
            if (!edit.worldId().equals(runtime.editWorld) || runtime.dirty || runtime.inFlight) return;
            double dx = runtime.eyeX - (edit.x() + 0.5);
            double dy = runtime.eyeY - (edit.y() + 0.5);
            double dz = runtime.eyeZ - (edit.z() + 0.5);
            if (dx * dx + dy * dy + dz * dz > radiusSq) return;
            runtime.editWorld = null;
            runtime.inFlight = true;
            runtime.space.blockChanged(edit.x(), edit.y(), edit.z());
            try {
                // Use only the captured eye. Never extrapolate stale velocity
                // or call Bukkit from the packet/compute thread.
                submit(id, runtime.generation, data, runtime.space, null,
                        runtime.eyeX, runtime.eyeY, runtime.eyeZ, runtime.yaw, runtime.pitch, 0, 0, 0);
                runtime.earlyEdit = edit;
                earlyEdits.increment();
                dirtyComputes.increment();
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                runtime.inFlight = false;
                runtime.dirty = true;
            }
        }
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
                if (runtime == null) {
                    continue;
                }
                if (runtime.earlyEdit == block) {
                    runtime.earlyEdit = null;
                    continue;
                }
                Location eye = player.getEyeLocation();
                double dx = eye.getX() - (block.x() + 0.5);
                double dy = eye.getY() - (block.y() + 0.5);
                double dz = eye.getZ() - (block.z() + 0.5);
                if (dx * dx + dy * dy + dz * dz > radiusSq) {
                    continue;
                }
                if (runtime.space != null) {
                    runtime.space.blockChanged(block.x(), block.y(), block.z());
                }
                markDirty(player);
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
        drainFloatingDirty();
        drainChunkRefreshes();
        drainCompleted();
        // Rotate the starting player every tick. Breaking at the soft deadline
        // from a fixed start let early players consume the whole budget and
        // starved later players of visibility updates (their ores/terrain
        // stayed stale while everyone earlier looked fine).
        List<Player> online = new ArrayList<>(Bukkit.getOnlinePlayers());
        int playerCount = online.size();
        int playerStart = playerCount == 0 ? 0 : Math.floorMod(playerCursor++, playerCount);
        for (int i = 0; i < playerCount; i++) {
            Player player = online.get((playerStart + i) % playerCount);
            try {
                processPlayer(player, deadline);
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING, "Visibility update failed for " + player.getName(), ex);
            }
            if (System.nanoTime() > deadline) {
                break;
            }
        }
        drainInitial(online);
        prepareResends(online);
    }

    /**
     * Landscape block edits can turn ordinary terrain into a floating island
     * or carve a new cave. Rebuild the local landscape/grounded bitsets once per
     * dirty chunk per tick (coalesced across fills), then re-run the cross-chunk
     * classification and refresh every column whose gap changed.
     */
    private void drainFloatingDirty() {
        for (int i = 0; i < 8; i++) {
            WorldCache.RefreshRequest request = worlds.pollFloatingDirty();
            if (request == null) {
                return;
            }
            World world = request.world();
            if (world == null) {
                continue;
            }
            WorldData data = worlds.world(world);
            if (data == null || data.chunk(request.chunkX(), request.chunkZ()) == null) {
                continue;
            }
            List<ChunkData> changed = data.reclassifyFloatingAround(request.chunkX(), request.chunkZ());
            worlds.requestRefreshes(world, changed, null);
        }
    }

    /**
     * A chunk arriving or changing can turn a previously ambiguous cave roof
     * into a confirmed floating island (or the reverse). Re-mask the affected
     * columns for their viewers so their client terrain matches the new
     * classification.
     */
    private void drainChunkRefreshes() {
        for (int i = 0; i < 8; i++) {
            WorldCache.RefreshRequest request = worlds.pollRefresh();
            if (request == null) {
                return;
            }
            World world = request.world();
            if (world == null || world.getPlayers().isEmpty()) {
                continue;
            }
            try {
                world.refreshChunk(request.chunkX(), request.chunkZ());
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.FINE, "Chunk refresh failed at "
                        + request.chunkX() + "," + request.chunkZ(), ex);
            }
        }
    }

    private void processPlayer(Player player, long deadline) {
        World world = player.getWorld();
        if (!config.worldEnabled(world.getName()) || !layers.hasEnabledLayer(world)) {
            return;
        }
        RuntimeState runtime = runtimes.computeIfAbsent(player.getUniqueId(), id -> new RuntimeState());
        sampleVelocity(player, runtime);
        Location eye = player.getEyeLocation();
        if (runtime.inFlight) return;
        boolean dirty = runtime.dirty;
        boolean due = dirty || runtime.spaceIncomplete
                || tick - runtime.lastComputeTick >= config.updateIntervalTicks();
        boolean movedEnough = false;
        if (due && !dirty && !runtime.spaceIncomplete) {
            double dx = eye.getX() - runtime.eyeX;
            double dy = eye.getY() - runtime.eyeY;
            double dz = eye.getZ() - runtime.eyeZ;
            double threshold = config.movementThreshold();
            movedEnough = dx * dx + dy * dy + dz * dz >= threshold * threshold;
            due = movedEnough;
        }
        if (!due || !runtime.takeForTick()) {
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
        // Consume before dispatch. Edits arriving during a worker pass must
        // survive its publication, even when the observer stands still.
        runtime.dirty = false;
        UUID playerId = player.getUniqueId();
        UUID worldId = world.getUID();
        long generation = runtime.generation;
        double eyeX = runtime.eyeX;
        double eyeY = runtime.eyeY;
        double eyeZ = runtime.eyeZ;
        float yaw = runtime.yaw;
        float pitch = runtime.pitch;
        double velX = runtime.velX;
        double velY = runtime.velY;
        double velZ = runtime.velZ;
        long terrainVersion = data.visibilityVersion();
        SpaceVisibility.State space = runtime.space;
        if (space == null) {
            if (sharedCache.storing()) {
                SharedVisibilityCache.Snapshot hit = sharedCache.get(worldId, terrainVersion, eyeX, eyeY, eyeZ);
                if (hit != null) {
                    publishCached(player, runtime, hit, eyeX, eyeY, eyeZ, yaw, pitch);
                    return;
                }
                if (!sharedCache.tryBegin(worldId, terrainVersion, eyeX, eyeY, eyeZ)) {
                    runtime.dirty = true;
                    // Another player is already computing this eye cell; retry
                    // on a later tick and take that cache hit.
                    return;
                }
                runtime.claimHeld = true;
                runtime.claimWorldId = worldId;
                runtime.claimEyeX = eyeX;
                runtime.claimEyeY = eyeY;
                runtime.claimEyeZ = eyeZ;
            }
            space = new SpaceVisibility.State();
            runtime.space = space;
            if (!runtime.joining) {
                // A cache-backed player had no private state before; the first
                // private pass must diff against the cached client snapshot.
                runtime.fullDiff = true;
            }
        }
        final SpaceVisibility.State passSpace = space;
        LookAheadPass lookAheadSpace = lookAheadEngine == null ? null : runtime.lookAheadSpace;
        if (lookAheadEngine != null && lookAheadSpace == null && (velX != 0 || velY != 0 || velZ != 0)) {
            lookAheadSpace = new LookAheadPass();
            runtime.lookAheadSpace = lookAheadSpace;
        }
        final LookAheadPass passLookAhead = lookAheadSpace;
        if (workers == null) {
            Computed computed;
            try {
                computed = compute(playerId, generation, data, passSpace, passLookAhead, eyeX, eyeY, eyeZ, yaw, pitch,
                        velX, velY, velZ, System.nanoTime() + 80_000_000L);
            } catch (RuntimeException | Error error) {
                runtime.dirty = true;
                releaseClaim(runtime);
                throw error;
            }
            publish(computed);
            return;
        }
        runtime.inFlight = true;
        try {
            submit(playerId, generation, data, passSpace, passLookAhead, eyeX, eyeY, eyeZ,
                    yaw, pitch, velX, velY, velZ);
        } catch (RuntimeException error) {
            runtime.inFlight = false;
            runtime.dirty = true;
            releaseClaim(runtime);
            throw error;
        }
    }

    private void submit(UUID playerId, long generation, WorldData data, SpaceVisibility.State passSpace,
                        LookAheadPass passLookAhead, double eyeX, double eyeY, double eyeZ,
                        float yaw, float pitch, double velX, double velY, double velZ) {
        workers.execute(() -> {
            // Start the budget when the worker actually runs. A queued task
            // whose main-thread deadline already expired used to abort with
            // zero rays and publish an empty (all-stone) snapshot.
            long workerDeadline = System.nanoTime() + 80_000_000L;
            Computed computed;
            try {
                computed = compute(playerId, generation, data, passSpace, passLookAhead, eyeX, eyeY, eyeZ,
                        yaw, pitch, velX, velY, velZ, workerDeadline);
            } catch (Throwable error) {
                computed = new Computed(playerId, generation, Map.of(),
                        PlayerVisibility.prepare(Map.of()), new long[0], false,
                        eyeX, eyeY, eyeZ, yaw, pitch, 0L, false, error, false, false, false);
            }
            completed.add(computed);
        });
    }

    private void releaseClaim(RuntimeState runtime) {
        if (runtime.claimHeld) {
            sharedCache.end(runtime.claimWorldId, 0L, runtime.claimEyeX, runtime.claimEyeY, runtime.claimEyeZ);
            runtime.claimHeld = false;
        }
    }

    private void publishCached(Player player, RuntimeState runtime, SharedVisibilityCache.Snapshot snapshot,
                               double eyeX, double eyeY, double eyeZ, float yaw, float pitch) {
        if (!runtime.joining && runtime.previous != snapshot.masks()) {
            // Only a different cached snapshot needs a full client diff; a
            // repeated hit for the same snapshot (for example after initial
            // chunk sends mark the runtime dirty) is a no-op.
            runtime.fullDiff = true;
        }
        Computed computed = new Computed(player.getUniqueId(), runtime.generation, snapshot.masks(),
                PlayerVisibility.prepare(snapshot.masks()), new long[0],
                true, eyeX, eyeY, eyeZ, yaw, pitch, 0L, false, null, true, true, true);
        publish(computed);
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
                             LookAheadPass lookAheadSpace, double eyeX, double eyeY, double eyeZ,
                             float yaw, float pitch, double velX, double velY, double velZ, long deadline) {
        long start = System.nanoTime();
        long terrainVersion = data.visibilityVersion();
        SpaceVisibility.Result result = engine.computeSpace(data, space, eyeX, eyeY, eyeZ,
                config.movementThreshold(), deadline, config.maxCachedSections());
        if (result.passComplete() && !result.incomplete()) {
            result = mergeLookAhead(data, space, lookAheadSpace, result, eyeX, eyeY, eyeZ,
                    velX, velY, velZ);
        }
        Map<Long, long[]> masks = result.masks();
        boolean cacheReady = false;
        if (result.passComplete() && result.cacheable() && sharedCache.storing()) {
            SharedVisibilityCache.Snapshot snapshot = sharedCache.put(data.worldId(), terrainVersion,
                    space.passEyeX(), space.passEyeY(), space.passEyeZ(), masks);
            if (snapshot != null) {
                masks = snapshot.masks();
                cacheReady = data.visibilityVersion() == terrainVersion;
            }
        }
        return new Computed(playerId, generation, masks, PlayerVisibility.prepare(masks),
                result.changedSections(),
                result.passComplete(), eyeX, eyeY, eyeZ, yaw, pitch, System.nanoTime() - start,
                result.incomplete(), null, false, result.cacheable(), cacheReady);
    }

    /**
     * Runs a second line-of-sight pass at the velocity-extrapolated eye and
     * merges its media into the normal snapshot. The merge never touches the
     * core expansion set and the bounded look-ahead budget skips a prediction
     * rather than delaying the normal publish.
     */
    private SpaceVisibility.Result mergeLookAhead(WorldData data, SpaceVisibility.State space,
                                                  LookAheadPass lookAheadSpace,
                                                  SpaceVisibility.Result base,
                                                  double eyeX, double eyeY, double eyeZ,
                                                  double velX, double velY, double velZ) {
        PluginConfig.LookAhead lookAhead = config.lookAhead();
        if (!lookAhead.enabled() || lookAheadEngine == null || lookAheadSpace == null) {
            return base;
        }
        MovementLookAhead.Eye predicted = MovementLookAhead.predict(data, eyeX, eyeY, eyeZ,
                velX, velY, velZ, lookAhead.ticks(), lookAhead.maxBlocks());
        if (predicted == null) {
            return base;
        }
        // An empty prediction in an already explored room may skip one
        // repeat in the same voxel. Never suppress the real-eye pass.
        long revision = data.visibilityVersion();
        MovementLookAhead.Eye last = lookAheadSpace.emptyEye;
        lookAheadSpace.emptyEye = null;
        if (last != null && revision == lookAheadSpace.terrainVersion
                && base.changedSections().length == 0 && last.sameCell(predicted)) {
            lookAheadSkipped.increment();
            return base;
        }
        long lookStart = System.nanoTime();
        lookAheadSpace.scratch.clear();
        SpaceVisibility.Result ahead = lookAheadEngine.computeSpace(data, lookAheadSpace.scratch,
                predicted.x(), predicted.y(), predicted.z(), config.movementThreshold(),
                lookStart + LOOK_AHEAD_BUDGET_NANOS, config.maxCachedSections());
        lookAheadRuns.increment();
        lookAheadNanos.add(System.nanoTime() - lookStart);
        if (!ahead.passComplete() || ahead.incomplete() || ahead.masks().isEmpty()) {
            return base;
        }
        SpaceVisibility.Result merged = SpaceVisibility.mergeMedia(space, base, ahead.masks());
        if (merged != base) {
            lookAheadMerges.increment();
        } else if (data.visibilityVersion() == revision) {
            lookAheadSpace.emptyEye = predicted;
            lookAheadSpace.terrainVersion = revision;
        }
        return merged;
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
            runtime.dirty = true;
            releaseClaim(runtime);
            plugin.getLogger().log(Level.WARNING, "Visibility compute failed for " + computed.playerId(),
                    computed.error());
            return;
        }
        if (runtime.claimHeld) {
            if (!computed.cacheable() || computed.cacheReady()) {
                releaseClaim(runtime);
            } else {
                // The terrain revision changed while this pass ran (initial
                // chunks or an edit). Keep the claim and one builder state so
                // waiters at this cell do not each start a duplicate state;
                // the next pass will publish the stable snapshot.
                runtime.dirty = true;
            }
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
        double previousEyeX = runtime.previousEyeX;
        double previousEyeY = runtime.previousEyeY;
        double previousEyeZ = runtime.previousEyeZ;
        PlayerVisibility.Prepared prepared = computed.prepared();
        if (prepared == null) {
            prepared = PlayerVisibility.prepare(merged);
        }
        visibility.publishPrepared(prepared, computed.eyeX(), computed.eyeY(), computed.eyeZ(),
                computed.yaw(), computed.pitch());
        if (!computed.fromCache()) {
            computeCount.increment();
            totalComputeNanos.add(computed.nanos());
        }
        runtime.previous = merged;
        runtime.previousEyeX = computed.eyeX();
        runtime.previousEyeY = computed.eyeY();
        runtime.previousEyeZ = computed.eyeZ();
        if (runtime.joining) {
            runtime.pendingChanged.clear();
            // A completed BFS pass is enough to mask the held columns even if
            // more chunks arrived while it ran. Waiting for a completely quiet
            // pass kept the client on the loading screen for the full join
            // window whenever the server was still generating chunks.
            if (runtime.holdEnded) {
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
        enqueueResends(runtime, previous, previousEyeX, previousEyeY, previousEyeZ, merged, changed, player);
        if (!runtime.spaceIncomplete && runtime.space != null && !runtime.dirty) {
            runtime.editWorld = player.getWorld().getUID();
        }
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
        runtime.initialColumns.clear();
        runtime.initialQueue.addAll(runtime.heldChunks);
        runtime.initialColumns.putAll(runtime.heldColumns);
        runtime.heldChunks.clear();
        runtime.heldColumns.clear();
        int pcx = player.getLocation().getBlockX() >> 4;
        int pcz = player.getLocation().getBlockZ() >> 4;
        // Pop the nearest column from the tail without shifting the remaining list.
        runtime.initialQueue.sort((a, b) -> Integer.compare(distanceSq(b, pcx, pcz), distanceSq(a, pcx, pcz)));
    }

    private void enqueueResends(RuntimeState runtime, Map<Long, long[]> previous,
                                double previousEyeX, double previousEyeY, double previousEyeZ,
                                Map<Long, long[]> current, long[] changedSections, Player player) {
        LongHashSet changedChunks = new LongHashSet(8);
        if (runtime.fullDiff) {
            runtime.fullDiff = false;
            for (Long key : current.keySet()) {
                enqueueSection(runtime, key, previous, previousEyeX, previousEyeY, previousEyeZ, changedChunks);
            }
            for (Long key : previous.keySet()) {
                if (!current.containsKey(key)) {
                    enqueueSection(runtime, key, previous, previousEyeX, previousEyeY, previousEyeZ, changedChunks);
                }
            }
        } else {
            for (long key : changedSections) {
                enqueueSection(runtime, key, previous, previousEyeX, previousEyeY, previousEyeZ, changedChunks);
            }
        }
        if (!changedChunks.isEmpty()) {
            scheduledChunks.add(changedChunks.size());
        }
    }

    // Coalesce every change since the client's last state into one base
    // snapshot per chunk. A pending chunk keeps its oldest base; a newer
    // publish only adds sections that were not pending yet.
    private static void enqueueSection(RuntimeState runtime, long sectionKey, Map<Long, long[]> previous,
                                       double previousEyeX, double previousEyeY, double previousEyeZ,
                                       LongHashSet changedChunks) {
        long chunkKey = chunkKeyOfSection(sectionKey);
        PendingBase base = runtime.pendingResends.get(chunkKey);
        if (base == null) {
            base = new PendingBase(new HashMap<>(), previousEyeX, previousEyeY, previousEyeZ);
            runtime.pendingResends.put(chunkKey, base);
        }
        if (!base.masks().containsKey(sectionKey)) {
            base.masks().put(sectionKey, previous.get(sectionKey));
        }
        changedChunks.add(chunkKey);
    }

    /**
     * Hands pending chunks to the dedicated resend thread, nearest first.
     * Only quick bookkeeping runs on the main thread; masking and packet
     * encoding happen off-thread and in order.
     */
    private void prepareResends(List<Player> online) {
        if (resendBudget <= 0) {
            return;
        }
        // Rotate the player whose pending chunks get the first share of the
        // per-tick budget; otherwise one moving player's backlog can consume
        // every resend slot and leave other players' ore/visibility updates
        // queued forever.
        int playerCount = online.size();
        int playerStart = playerCount == 0 ? 0 : Math.floorMod(resendCursor++, playerCount);
        for (int pi = 0; pi < playerCount; pi++) {
            Player player = online.get((playerStart + pi) % playerCount);
            RuntimeState runtime = runtimes.get(player.getUniqueId());
            if (runtime == null || runtime.pendingResends.isEmpty()) {
                continue;
            }
            if (queuedResends.get() >= MAX_QUEUED_RESENDS) {
                return;
            }
            PlayerVisibility currentVisibility = states.get(player.getUniqueId());
            if (currentVisibility == null) {
                continue;
            }
            UUID playerId = player.getUniqueId();
            long visibilityEpoch = currentVisibility.epoch();
            if (runtime.cachedTargetView == null || runtime.cachedTargetEpoch != visibilityEpoch) {
                runtime.cachedTargetView = PlayerVisibility.viewFrom(currentVisibility);
                runtime.cachedTargetEpoch = visibilityEpoch;
            }
            PlayerVisibility targetView = runtime.cachedTargetView;
            long now = System.nanoTime();
            Iterator<Map.Entry<Long, PendingBase>> iterator = runtime.pendingResends.entrySet().iterator();
            while (iterator.hasNext()) {
                if (resendBudget <= 0 || queuedResends.get() >= MAX_QUEUED_RESENDS) {
                    return;
                }
                Map.Entry<Long, PendingBase> entry = iterator.next();
                long key = entry.getKey();
                int cx = (int) (key >> 32);
                int cz = (int) key;
                // Paper owns the real per-player send radius and chunk shape.
                // A later initial column will already use the latest mask.
                if (!player.isChunkSent(org.bukkit.Chunk.getChunkKey(cx, cz))) {
                    iterator.remove();
                    continue;
                }
                long sentAt = runtime.sentAt(key);
                if (sentAt == Long.MIN_VALUE || now - sentAt < 20_000_000L) {
                    // The initial column has not been written yet (or was
                    // written a moment ago). Wait; otherwise an update could
                    // arrive before the packet it is meant to correct.
                    continue;
                }
                PendingBase base = entry.getValue();
                iterator.remove();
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
                UUID worldId = world.getUID();
                var user = PacketEvents.getAPI().getPlayerManager().getUser(player);
                if (user == null) {
                    continue;
                }
                long generation = runtime.generation;
                resendBudget--;
                queuedResends.incrementAndGet();
                resendWorker.execute(() -> sendIncremental(playerId, generation, worldId, user, cached,
                        base, targetView, cx, cz));
            }
        }
    }

    /** Sends held initial columns as fast as the resend worker drains them, nearest first. */
    private void drainInitial(List<Player> online) {
        int initialBudget = INITIAL_CHUNKS_PER_TICK;
        int playerCount = online.size();
        int playerStart = playerCount == 0 ? 0 : Math.floorMod(initialCursor++, playerCount);
        for (int pi = 0; pi < playerCount; pi++) {
            if (initialBudget <= 0 || queuedResends.get() >= MAX_QUEUED_RESENDS) {
                return;
            }
            Player player = online.get((playerStart + pi) % playerCount);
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
            long now = System.nanoTime();
            while (!runtime.initialQueue.isEmpty() && initialBudget > 0 && queuedResends.get() < MAX_QUEUED_RESENDS) {
                long key = runtime.initialQueue.removeLast();
                int cx = (int) (key >> 32);
                int cz = (int) key;
                // Keep the column captured when the packet was held: a chunk
                // unload before the first send must not drop it from the
                // client permanently (the old code skipped it and never
                // retried, leaving a hole in the loaded terrain).
                WorldCache.CachedColumn held = runtime.initialColumns.remove(key);
                final WorldCache.CachedColumn cached = held != null ? held : worlds.cachedColumn(world, cx, cz);
                if (cached == null) {
                    resendSkippedMissingColumn.increment();
                    continue;
                }
                runtime.sent(key, now);
                initialBudget--;
                queuedResends.incrementAndGet();
                resendWorker.execute(() -> sendInitial(playerId, now, worldId, user, cached, cx, cz));
            }
        }
    }

    private void sendInitial(UUID playerId, long sentAt, UUID worldId,
                             com.github.retrooper.packetevents.protocol.player.User user,
                             WorldCache.CachedColumn cached, int chunkX, int chunkZ) {
        try {
            RuntimeState runtime = runtimes.get(playerId);
            // The column's send timestamp survives a same-world teleport.
            // A reload, unload, new session or replacement packet invalidates it.
            long key = WorldData.chunkKey(chunkX, chunkZ);
            if (runtime == null || runtime.sentAt(key) != sentAt) {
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
            // Normal send path on the channel event loop: other PacketEvents
            // consumers (AntiCheat's world reader) must see the masked column
            // we actually send, otherwise their collision cache keeps the
            // hidden terrain and movement prediction flags the player on the
            // first reveal. The guard is set on the event loop so our own and
            // AntiFreecam's packet listeners skip this synthetic packet.
            sendObserved(user, wrapper);
            initialSendCount.increment();
            resendNanos.add(System.nanoTime() - start);
        } catch (Throwable error) {
            plugin.getLogger().log(Level.WARNING,
                    "Initial chunk send failed for " + playerId + " chunk=" + chunkX + "," + chunkZ, error);
        } finally {
            queuedResends.decrementAndGet();
        }
    }

    /**
     * Sends only the blocks whose masked state changes between the client's
     * base snapshot and the current visibility. MultiBlockChange is tiny
     * compared with ChunkData, keeps the client's chunk mesh intact and is
     * observed by AntiCheat's world reader through the normal send pipeline.
     */
    private void sendIncremental(UUID playerId, long generation, UUID worldId,
                                 com.github.retrooper.packetevents.protocol.player.User user,
                                 WorldCache.CachedColumn cached, PendingBase base, PlayerVisibility target,
                                 int chunkX, int chunkZ) {
        try {
            RuntimeState runtime = runtimes.get(playerId);
            if (runtime == null || runtime.generation != generation) {
                return;
            }
            Player player = Bukkit.getPlayer(playerId);
            if (player == null || !player.isOnline()) {
                return;
            }
            if (!player.getWorld().getUID().equals(worldId)) {
                return;
            }
            if (base.masks().isEmpty()) {
                return;
            }
            PlayerVisibility oldView = PlayerVisibility.view(playerId, base.masks(),
                    base.eyeX(), base.eyeY(), base.eyeZ());
            Column oldColumn = layers.apply(player, cached.data(), cached.column(),
                    cached.light(), oldView).column();
            Column newColumn = layers.apply(player, cached.data(), cached.column(),
                    cached.light(), target).column();
            BaseChunk[] oldSections = oldColumn.getChunks();
            BaseChunk[] newSections = newColumn.getChunks();
            long start = System.nanoTime();
            int sectionsChanged = 0;
            int blocksChanged = 0;
            for (Long sectionKey : base.masks().keySet()) {
                int sx = decodeSectionX(sectionKey);
                int sz = decodeSectionZ(sectionKey);
                if (sx != chunkX || sz != chunkZ) {
                    continue;
                }
                int sectionY = decodeSectionY(sectionKey);
                int index = sectionY - cached.data().minSectionY();
                if (index < 0 || index >= cached.data().sectionCount()) {
                    continue;
                }
                BaseChunk oldChunk = index < oldSections.length ? oldSections[index] : null;
                BaseChunk newChunk = index < newSections.length ? newSections[index] : null;
                if (oldChunk == newChunk) {
                    continue;
                }
                List<WrapperPlayServerMultiBlockChange.EncodedBlock> changes = new ArrayList<>();
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            int oldId = oldChunk == null ? 0 : oldChunk.getBlockId(x, y, z);
                            int newId = newChunk == null ? 0 : newChunk.getBlockId(x, y, z);
                            if (oldId != newId) {
                                changes.add(new WrapperPlayServerMultiBlockChange.EncodedBlock(newId, x, y, z));
                            }
                        }
                    }
                }
                if (changes.isEmpty()) {
                    continue;
                }
                sectionsChanged++;
                blocksChanged += changes.size();
                Vector3i sectionPosition = new Vector3i(chunkX, sectionY, chunkZ);
                final int batchSize = 1024;
                for (int offset = 0; offset < changes.size(); offset += batchSize) {
                    int end = Math.min(changes.size(), offset + batchSize);
                    WrapperPlayServerMultiBlockChange.EncodedBlock[] batch =
                            changes.subList(offset, end).toArray(new WrapperPlayServerMultiBlockChange.EncodedBlock[0]);
                    WrapperPlayServerMultiBlockChange wrapper = new WrapperPlayServerMultiBlockChange(
                            sectionPosition, Boolean.TRUE, batch);
                    sendObserved(user, wrapper);
                }
            }
            if (blocksChanged > 0) {
                if (plugin.debug()) {
                    plugin.getLogger().info("RESEND-INCR player=" + player.getName()
                            + " chunk=" + chunkX + "," + chunkZ
                            + " sections=" + sectionsChanged + " blocks=" + blocksChanged);
                }
                resendCount.increment();
                resendNanos.add(System.nanoTime() - start);
            }
        } catch (Throwable error) {
            plugin.getLogger().log(Level.WARNING,
                    "Incremental resend failed for " + playerId + " chunk=" + chunkX + "," + chunkZ, error);
        } finally {
            queuedResends.decrementAndGet();
        }
    }

    /**
     * Sends a synthetic masked packet through the normal encoder (so every
     * other PacketEvents listener observes what the client receives) while the
     * AntiCore guard is pinned on the channel event loop thread. Doing this
     * from the resend thread would run the encoder asynchronously on Netty
     * with the ThreadLocal guard cleared.
     */
    private static void sendObserved(com.github.retrooper.packetevents.protocol.player.User user,
                                     PacketWrapper<?> wrapper) {
        ChannelHelper.runInEventLoop(user.getChannel(), () -> {
            boolean previous = PacketGuard.SELF_SEND.get();
            PacketGuard.SELF_SEND.set(true);
            try {
                user.sendPacket(wrapper);
            } finally {
                PacketGuard.SELF_SEND.set(previous);
            }
        });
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
                + " blockCalls=" + blockChangeCalls.sum() + " scheduled=" + scheduledChunks.sum()
                + " earlyEdits=" + earlyEdits.sum();
    }

    public String lookAheadStats() {
        long runs = lookAheadRuns.sum();
        double avg = runs == 0 ? 0.0 : lookAheadNanos.sum() / 1_000_000.0 / runs;
        return "runs=" + runs + " merges=" + lookAheadMerges.sum() + " skipped=" + lookAheadSkipped.sum()
                + " avg=" + String.format("%.3f", avg) + "ms";
    }

    public int workerThreads() {
        return config.workerThreads();
    }

    public int sharedCachedStateSaves() {
        int saved = 0;
        for (RuntimeState runtime : runtimes.values()) {
            if (runtime.space == null && !runtime.previous.isEmpty()) {
                saved++;
            }
        }
        return saved;
    }

    public SharedVisibilityCache.Stats sharedCacheStats() {
        return sharedCache.stats();
    }

    private static double clamp(double value, double min, double max) {
        return value < min ? min : Math.min(value, max);
    }

    private static long chunkKeyOfSection(long sectionKey) {
        int cx = decodeSectionX(sectionKey);
        int cz = decodeSectionZ(sectionKey);
        return ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
    }

    private static int decodeSectionX(long sectionKey) {
        int cx = (int) (sectionKey >> 38);
        if ((cx & 0x2000000) != 0) {
            cx |= ~0x3FFFFFF;
        }
        return cx;
    }

    private static int decodeSectionZ(long sectionKey) {
        int cz = (int) ((sectionKey << 26) >> 38);
        if ((cz & 0x2000000) != 0) {
            cz |= ~0x3FFFFFF;
        }
        return cz;
    }

    private static int decodeSectionY(long sectionKey) {
        return (int) (sectionKey & 0xFFF) - 2048;
    }

    private static int distanceSq(long chunkKey, int cx, int cz) {
        int x = (int) (chunkKey >> 32);
        int z = (int) chunkKey;
        int dx = x - cx;
        int dz = z - cz;
        return dx * dx + dz * dz;
    }
}