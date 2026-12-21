package dev.serverdev.vision.core.visibility;

import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.prediction.Prediction;
import dev.serverdev.vision.core.prediction.PredictionSettings;
import dev.serverdev.vision.core.ray.VoxelRaycaster;
import dev.serverdev.vision.core.util.Long2ObjectMap;
import dev.serverdev.vision.core.util.LongArrayDeque;
import dev.serverdev.vision.core.util.LongHashSet;
import dev.serverdev.vision.core.world.VoxelWorld;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Asynchronous, persistent line-of-sight visibility.
 *
 * <p>The revealed volume is the set of cells that have a clear straight line to
 * the pass eye: a breadth-first expansion walks the air next to already visible
 * cells and tests every neighbour with a voxel DDA, so the space between
 * sampling rays is computed instead of sampled. All liquids are see-through
 * media (a lava lake is filled with lava below its shortened surface blocks;
 * treating lava as an occluder cut visible lakes into stone bands). The eye
 * cell is seeded directly, so the block at the player's feet is never fill.</p>
 *
 * <p>A ray fan is cast only when the eye cannot start the expansion itself
 * (above the landscape surface or inside a liquid). Its hits seed the
 * breadth-first pass.</p>
 *
 * <p>Thin columns/walls: a solid run of at most {@value #PENETRATION_DEPTH}
 * blocks whose horizontal cross-section spans at most {@value #COLUMN_MAX_SPAN}
 * blocks is treated as a mineshaft support/column. Both the penetration seed
 * and the line-of-sight test pass through it, so the space behind the column is
 * revealed as if the column were not there; full walls, floors, ceilings and
 * sealed rooms still block sight. Traversed column blocks stay visible as their
 * real material instead of turning into fill.</p>
 *
 * <p>Prediction: a bounded non-core shell from {@link Prediction} (configured
 * through {@link PredictionSettings}) is revealed around visible air. It hides
 * the one-pass latency when turning corners without expanding or cascading on
 * later passes.</p>
 *
 * <p>Work is time/visit budgeted and resumed on the next visibility tick. A
 * pass freezes its eye; small moves do not restart an unfinished pass, only a
 * finished pass whose eye is stale (or a large jump). The accumulated masks
 * are kept for the session.</p>
 */
public final class SpaceVisibility {
    private SpaceVisibility() {
    }

    /** Maximum solid blocks a probe may cross to reach an air cell behind a column. */
    public static final int PENETRATION_DEPTH = 7;
    /** A column's horizontal cross-section may span at most this many blocks. */
    private static final int COLUMN_MAX_SPAN = 3;
    /**
     * Penetration is for thin columns within a visible column's range. A probe
     * through a real wall far away was a large source of over-reveal.
     */
    private static final double PENETRATION_MAX_DISTANCE = 96.0;
    /** Upward rays only need to reach a nearby hill entrance. */
    private static final double UPWARD_RAY_DISTANCE = 64.0;
    /**
     * Already visible cells farther than this from the pass eye are kept on
     * the client but no longer re-walked by later passes. Without the cap a
     * long session accumulates thousands of sections and every pass pays for
     * the whole explored volume.
     */
    private static final double CORE_REWALK_RADIUS = 64.0;

    /** Persistent per-player visibility state. Owned by one worker at a time. */
    public static final class State {
        /** Final revealed bits: core (line-of-sight) cells plus their one-cell skirt and wall faces. */
        final Long2ObjectMap<long[]> masks = new Long2ObjectMap<>(256);
        /**
         * Cells with a verified clear line to the eye (or a direct ray/peek hit).
         * Only these seed a later pass after the eye moves, so the one-cell
         * skirt around corners can never creep deeper over many small moves.
         */
        final Long2ObjectMap<long[]> core = new Long2ObjectMap<>(256);
        final ConcurrentLinkedQueue<Long> changedBlocks = new ConcurrentLinkedQueue<>();
        final LongHashSet visited = new LongHashSet(1 << 14);
        final LongArrayDeque queue = new LongArrayDeque(1 << 14);
        /** Connected liquid body flood seeded from visible liquid cells. */
        final LongHashSet liquidVisited = new LongHashSet(1 << 10);
        final LongArrayDeque liquidQueue = new LongArrayDeque(1 << 10);
        /** Solid cells whose penetration probe already ran in this pass. */
        final LongHashSet penetrated = new LongHashSet(1 << 10);
        /** Bounded corner-prediction shell for this pass. */
        final Prediction.Shell prediction = new Prediction.Shell();
        final PredictionTarget predictionTarget = new PredictionTarget();
        /**
         * Section masks handed to a published snapshot. They are mutated only
         * after a copy-on-write clone, so packet threads always read a stable
         * array without cloning the whole explored volume on every pass.
         */
        final LongHashSet shared = new LongHashSet(1 << 12);
        /** Masks sections changed since the last snapshot (for cheap main-thread diffs). */
        final LongHashSet dirtySections = new LongHashSet(1 << 10);
        final LongArrayDeque dirtyList = new LongArrayDeque(1 << 10);
        /** Sections in creation order, used to evict the oldest ones above the cache cap. */
        final LongArrayDeque sectionOrder = new LongArrayDeque(1 << 10);
        double eyeX = Double.NaN;
        double eyeY;
        double eyeZ;
        int rayIndex;
        boolean rayComplete = true;
        /** True when the eye is outside the hideable volume and rays must seed it. */
        boolean raySeedOutside;
        boolean complete;
        /** A block edit arrived while a pass was mid-flight; rerun once it finishes. */
        boolean pendingTerrainRestart;
        /**
         * True while every pass in this state has used the same eye. Only such
         * a state can produce a history-free snapshot for the shared cache.
         */
        boolean cacheable = true;
        volatile long chunkGeneration;
        long castGeneration;

        public void blockChanged(int x, int y, int z) {
            changedBlocks.add(key(x, y, z));
        }

        /** Called when a real chunk column arrives; rays stopped at the missing chunk must run again. */
        public void chunkLoaded() {
            chunkGeneration++;
        }

        public int exploredSections() {
            return masks.size();
        }

        public double passEyeX() {
            return eyeX;
        }

        public double passEyeY() {
            return eyeY;
        }

        public double passEyeZ() {
            return eyeZ;
        }

        public boolean cacheable() {
            return cacheable;
        }

        public void clear() {
            masks.clear();
            core.clear();
            changedBlocks.clear();
            visited.clear();
            queue.clear();
            liquidVisited.clear();
            liquidQueue.clear();
            penetrated.clear();
            prediction.clear();
            shared.clear();
            dirtySections.clear();
            dirtyList.clear();
            sectionOrder.clear();
            eyeX = Double.NaN;
            rayIndex = 0;
            rayComplete = true;
            complete = false;
            pendingTerrainRestart = false;
            cacheable = true;
            castGeneration = -1;
        }
    }

    public record Result(Map<Long, long[]> masks, long[] changedSections,
                         boolean passComplete, boolean incomplete, long visits, boolean cacheable) {
        /** Legacy five-field constructor for callers compiled against older versions. */
        public Result(Map<Long, long[]> masks, long[] changedSections,
                      boolean passComplete, boolean incomplete, long visits) {
            this(masks, changedSections, passComplete, incomplete, visits, true);
        }
    }

    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};

    /**
     * Default per-player explored-section cap. A 16-chunk view has 1089 chunk
     * columns; several visible sections per column can exceed the old 2048 cap
     * long before the view edge, which masked far ores and caves back to stone.
     */
    public static final int DEFAULT_MAX_SECTIONS = 8192;

    public static Result expand(VoxelWorld world, State state, double eyeX, double eyeY, double eyeZ,
                                long deadlineNanos, int maxVisits, double[] rayDirections, int rayCount,
                                double rayDistance, double restartDistance) {
        return expand(world, state, eyeX, eyeY, eyeZ, deadlineNanos, maxVisits, rayDirections, rayCount,
                rayDistance, restartDistance, DEFAULT_MAX_SECTIONS);
    }

    public static Result expand(VoxelWorld world, State state, double eyeX, double eyeY, double eyeZ,
                                long deadlineNanos, int maxVisits, double[] rayDirections, int rayCount,
                                double rayDistance, double restartDistance, int maxSections) {
        return expand(world, state, eyeX, eyeY, eyeZ, deadlineNanos, maxVisits, rayDirections, rayCount,
                rayDistance, restartDistance, maxSections, PredictionSettings.DEFAULT);
    }

    public static Result expand(VoxelWorld world, State state, double eyeX, double eyeY, double eyeZ,
                                long deadlineNanos, int maxVisits, double[] rayDirections, int rayCount,
                                double rayDistance, double restartDistance, int maxSections,
                                PredictionSettings predictionSettings) {
        synchronized (state) {
            return expandLocked(world, state, eyeX, eyeY, eyeZ, deadlineNanos, maxVisits,
                    rayDirections, rayCount, rayDistance, restartDistance, Math.max(1, maxSections),
                    predictionSettings == null ? PredictionSettings.DEFAULT : predictionSettings);
        }
    }

    /**
     * Merges look-ahead media into a completed state snapshot.
     *
     * <p>Look-ahead cells are revealed as media only: they must never enter the
     * core expansion set, otherwise a future-eye prediction could seed the
     * player's next normal pass and leak terrain behind real walls. Sections
     * changed by the merge are returned in {@link Result#changedSections()} and
     * the resulting snapshot is marked non-cacheable because it depends on the
     * player's current velocity.</p>
     *
     * @param state player state whose masks receive the media
     * @param base  completed result produced by the normal pass
     * @param extra masks produced by the look-ahead pass
     * @return a fresh snapshot including both, or {@code base} when nothing changed
     */
    public static Result mergeMedia(State state, Result base, Map<Long, long[]> extra) {
        if (state == null || base == null || !base.passComplete() || base.incomplete()
                || extra == null || extra.isEmpty()) {
            return base;
        }
        synchronized (state) {
            Set<Long> changed = new LinkedHashSet<>();
            for (long key : base.changedSections()) {
                changed.add(key);
            }
            boolean revealed = false;
            for (Map.Entry<Long, long[]> entry : extra.entrySet()) {
                long key = entry.getKey();
                long[] source = entry.getValue();
                if (source == null) {
                    continue;
                }
                long[] mask = state.masks.get(key);
                boolean adds = false;
                if (mask == null) {
                    for (long word : source) {
                        if (word != 0L) {
                            adds = true;
                            break;
                        }
                    }
                } else {
                    int words = Math.min(mask.length, source.length);
                    for (int i = 0; i < words; i++) {
                        if ((source[i] & ~mask[i]) != 0L) {
                            adds = true;
                            break;
                        }
                    }
                }
                if (!adds) {
                    continue;
                }
                if (mask == null) {
                    mask = new long[64];
                    state.masks.put(key, mask);
                    state.sectionOrder.addLast(key);
                } else if (state.shared.contains(key)) {
                    // The published base snapshot still references this array.
                    mask = mask.clone();
                    state.masks.put(key, mask);
                    state.shared.remove(key);
                }
                boolean modified = false;
                int words = Math.min(mask.length, source.length);
                for (int i = 0; i < words; i++) {
                    long merged = mask[i] | source[i];
                    if (merged != mask[i]) {
                        mask[i] = merged;
                        modified = true;
                    }
                }
                if (modified) {
                    revealed = true;
                    changed.add(key);
                    if (state.dirtySections.add(key)) {
                        state.dirtyList.addLast(key);
                    }
                }
            }
            if (!revealed) {
                return base;
            }
            // expandLocked drained the dirty queue before returning base; the
            // only entries here are merge additions. Drain them so the next
            // normal pass does not report the same sections again.
            while (!state.dirtyList.isEmpty()) {
                changed.add(state.dirtyList.pollFirst());
            }
            state.dirtySections.clear();
            state.cacheable = false;

            Map<Long, long[]> snapshot = new HashMap<>(state.masks.size() * 2);
            state.masks.forEach((key, mask) -> {
                snapshot.put(key, mask);
                state.shared.add(key);
            });
            long[] changedSections = new long[changed.size()];
            int index = 0;
            for (Long key : changed) {
                changedSections[index++] = key;
            }
            return new Result(snapshot, changedSections, true, false, base.visits(), false);
        }
    }

    private static Result expandLocked(VoxelWorld world, State state, double eyeX, double eyeY, double eyeZ,
                                       long deadlineNanos, int maxVisits, double[] rayDirections, int rayCount,
                                       double rayDistance, double restartDistance, int maxSections,
                                       PredictionSettings predictionSettings) {
        VoxelWorld.Probe probe = world.probe();
        int minY = world.minHeight();
        int maxY = world.maxHeight();
        state.predictionTarget.bind(state, probe, minY, maxY);
        int visits = 0;
        boolean terrainChanged = false;
        Long changed;
        while ((changed = state.changedBlocks.poll()) != null) {
            long k = changed;
            int x = unpackX(k);
            int y = unpackY(k);
            int z = unpackZ(k);
            if (y < minY || y >= maxY || !world.isChunkLoaded(x, z)) {
                continue;
            }
            if ((probe.flags(x, y, z) & BlockFlags.OCCLUDING) != 0) {
                // A block placed into visible air is itself still visible at the
                // same cell; keep its mask bit so the block update reaches other
                // players instead of being filtered as hidden. It no longer
                // seeds expansion, and the pass must re-run so occlusion behind
                // the new block is refreshed.
                clearBit(state, state.core, x, y, z);
                terrainChanged = true;
            } else {
                // Newly opened air can reveal a new tunnel; the line-of-sight
                // pass must run again from the current eye.
                terrainChanged = true;
            }
        }

        if (terrainChanged && !state.complete) {
            // Rapid digging/placing must not discard an unfinished pass every
            // tick; otherwise visibility never catches up while running and
            // building. Queue one restart for the moment this pass completes.
            state.pendingTerrainRestart = true;
        }
        double moved = Double.isNaN(state.eyeX) ? Double.MAX_VALUE
                : Math.sqrt(sq(eyeX - state.eyeX) + sq(eyeY - state.eyeY) + sq(eyeZ - state.eyeZ));
        boolean bigMove = moved >= Math.max(16.0, restartDistance * 8.0);
        boolean chunkArrived = state.complete && state.castGeneration != state.chunkGeneration;
        boolean terrainRestart = (terrainChanged || state.pendingTerrainRestart) && state.complete;
        // Never discard an unfinished pass for a small move: while flying the
        // old code restarted every couple of blocks and never finished, which
        // is why the reveal only caught up while standing still. A finished
        // pass restarts at the current eye; a big jump restarts immediately.
        if (terrainRestart || chunkArrived || (moved >= restartDistance && (state.complete || bigMove))) {
            state.pendingTerrainRestart = false;
            restart(world, state, eyeX, eyeY, eyeZ, rayDirections, rayCount, rayDistance, predictionSettings);
        }

        // The pass keeps the eye it started with; every cell in one pass is
        // tested from the same point.
        double ex = state.eyeX;
        double ey = state.eyeY;
        double ez = state.eyeZ;

        boolean incomplete = false;
        while (true) {
            if ((visits & 31) == 0
                    && (visits >= maxVisits || (deadlineNanos != 0L && System.nanoTime() >= deadlineNanos))) {
                incomplete = !state.rayComplete || !state.queue.isEmpty() || !state.liquidQueue.isEmpty();
                break;
            }
            if (!state.rayComplete) {
                int i = state.rayIndex++;
                double rdx = rayDirections[i * 3];
                double rdy = rayDirections[i * 3 + 1];
                double rdz = rayDirections[i * 3 + 2];
                // Rays are only a seed for hidden underground space when the
                // eye is outside the hideable volume. Upward rays must still
                // run: a tunnel mouth in a hill above the player is a valid
                // entrance, and skipping upward directions made it render as
                // a wall until the player climbed to it. They are capped at a
                // short range so open sky does not burn the pass budget.
                double castDistance = rdy > 0.15
                        ? Math.min(rayDistance, UPWARD_RAY_DISTANCE) : rayDistance;
                castRay(probe, state, ex, ey, ez, minY, maxY, rdx, rdy, rdz, castDistance);
                if (state.rayIndex >= rayCount) {
                    state.rayComplete = true;
                }
                visits++;
                continue;
            }
            if (!state.liquidQueue.isEmpty()) {
                // Reveal a whole connected liquid body once any part of it is
                // visible. Hidden lakes never seed this flood, so they stay
                // hidden with fill.
                long liquidCell = state.liquidQueue.pollFirst();
                int lx = unpackX(liquidCell);
                int ly = unpackY(liquidCell);
                int lz = unpackZ(liquidCell);
                if ((probe.flags(lx, ly, lz) & BlockFlags.LIQUID) != 0) {
                    for (int face = 0; face < 6; face++) {
                        int nx = lx + DX[face];
                        int ny = ly + DY[face];
                        int nz = lz + DZ[face];
                        if (ny < minY || ny >= maxY) {
                            continue;
                        }
                        if ((probe.flags(nx, ny, nz) & BlockFlags.LIQUID) == 0) {
                            continue;
                        }
                        if (!isHideable(probe, nx, ny, nz)) {
                            continue;
                        }
                        long nk = key(nx, ny, nz);
                        if (state.liquidVisited.add(nk)) {
                            markVisible(probe, state, state.masks, nx, ny, nz, minY, maxY);
                            state.liquidQueue.addLast(nk);
                        }
                    }
                }
                visits++;
                continue;
            }
            if (state.queue.isEmpty()) {
                state.complete = true;
                break;
            }
            long cell = state.queue.pollFirst();
            int x = unpackX(cell);
            int y = unpackY(cell);
            int z = unpackZ(cell);
            if ((probe.flags(x, y, z) & BlockFlags.OCCLUDING) != 0) {
                // A block was placed while this cell waited in the queue.
                continue;
            }
            double maxDistSq = rayDistance * rayDistance;
            for (int face = 0; face < 6; face++) {
                int nx = x + DX[face];
                int ny = y + DY[face];
                int nz = z + DZ[face];
                if (ny < minY || ny >= maxY) {
                    continue;
                }
                int flags = probe.flags(nx, ny, nz);
                if ((flags & BlockFlags.OCCLUDING) != 0) {
                    // Exposed wall face (including ores): visible, but never
                    // expanded through. Probes for thin mineshaft columns may
                    // reveal a same-mine air pocket behind this block.
                    markVisible(probe, state, state.masks, nx, ny, nz, minY, maxY);
                    if ((flags & BlockFlags.LIQUID) != 0) {
                        enqueueLiquid(probe, state, nx, ny, nz, minY, maxY);
                    } else {
                        tryPenetrate(probe, state, ex, ey, ez, nx, ny, nz, rayDistance, minY, maxY);
                    }
                    continue;
                }
                if (!isHideable(probe, nx, ny, nz)) {
                    // Air above the landscape surface is kept by the protected
                    // surface band and does not enter the visibility masks, but
                    // its hideable wall faces are still visible from the eye.
                    markAdjacentFaces(probe, state, nx, ny, nz, minY, maxY);
                    continue;
                }
                double ddx = nx + 0.5 - ex;
                double ddy = ny + 0.5 - ey;
                double ddz = nz + 0.5 - ez;
                if (ddx * ddx + ddy * ddy + ddz * ddz > maxDistSq) {
                    continue;
                }
                long neighbour = key(nx, ny, nz);
                if (!state.visited.add(neighbour)) {
                    continue;
                }
                if (isMarked(state.core, nx, ny, nz)) {
                    // Already explored. Re-walking the whole accumulated
                    // volume every pass made movement progressively slower, so
                    // far-away old core cells stay visible but do not expand.
                    if (ddx * ddx + ddy * ddy + ddz * ddz <= CORE_REWALK_RADIUS * CORE_REWALK_RADIUS) {
                        state.queue.addLast(neighbour);
                    }
                    continue;
                }
                if (lineClear(probe, ex, ey, ez, nx + 0.5, ny + 0.5, nz + 0.5)) {
                    markCore(probe, state, nx, ny, nz, minY, maxY);
                    state.queue.addLast(neighbour);
                    if ((flags & BlockFlags.LIQUID) != 0) {
                        enqueueLiquid(probe, state, nx, ny, nz, minY, maxY);
                    }
                } else {
                    // The shared face is open, so the player sees at least the
                    // first slice of this cell even though its centre is around
                    // a corner. Mark the single-cell skirt and use it as a
                    // prediction seed; predicted cells are visible media only,
                    // never core, so they cannot cascade on later passes.
                    markVisible(probe, state, state.masks, nx, ny, nz, minY, maxY);
                    state.prediction.track(nx, ny, nz);
                }
            }
            state.prediction.seed(state.predictionTarget, x, y, z);
            visits++;
        }

        if (state.complete && !incomplete) {
            state.prediction.expand(state.predictionTarget);
        }

        if (!incomplete && state.complete) {
            double currentMoved = Math.sqrt(sq(eyeX - state.eyeX) + sq(eyeY - state.eyeY) + sq(eyeZ - state.eyeZ));
            if (currentMoved >= restartDistance || state.castGeneration != state.chunkGeneration
                    || state.pendingTerrainRestart) {
                // A newer pass for the current eye or recent block edits is pending.
                incomplete = true;
            }
        }

        // Bound the per-session explored cache: evict the oldest sections when
        // the cap is exceeded. Evicted sections are reported as changed so the
        // client gets them masked back to hidden instead of keeping stale bits.
        evictOldSections(state, maxSections);

        // Copy-on-write snapshot: hand the current mask arrays to the publisher
        // and mark their sections shared. Any later mutation clones the array
        // first, so readers never observe a half-updated mask and publishing
        // no longer clones the whole explored volume every pass.
        Map<Long, long[]> snapshot = new HashMap<>(state.masks.size() * 2);
        state.masks.forEach((sectionKey, mask) -> {
            snapshot.put(sectionKey, mask);
            state.shared.add(sectionKey);
        });
        long[] changedSections = new long[state.dirtyList.size()];
        int changedCount = 0;
        while (!state.dirtyList.isEmpty() && changedCount < changedSections.length) {
            changedSections[changedCount++] = state.dirtyList.pollFirst();
        }
        state.dirtySections.clear();
        if (changedCount != changedSections.length) {
            changedSections = Arrays.copyOf(changedSections, changedCount);
        }
        return new Result(snapshot, changedSections, state.complete, incomplete, visits, state.cacheable);
    }

    /**
     * Starts a new line-of-sight pass from the eye while keeping every mask
     * collected for this player. The eye cell seeds the expansion when the eye
     * is inside the hideable volume; otherwise a ray fan enters tunnels through
     * surface openings and liquids.
     */
    private static void restart(VoxelWorld world, State state, double eyeX, double eyeY, double eyeZ,
                                double[] rayDirections, int rayCount, double rayDistance,
                                PredictionSettings predictionSettings) {
        VoxelWorld.Probe probe = world.probe();
        if (!Double.isNaN(state.eyeX)
                && (state.eyeX != eyeX || state.eyeY != eyeY || state.eyeZ != eyeZ)) {
            // Moving the pass eye mixes cells from different viewpoints into
            // one mask map; that state must not be shared with another player.
            state.cacheable = false;
        }
        state.eyeX = eyeX;
        state.eyeY = eyeY;
        state.eyeZ = eyeZ;
        state.visited.clear();
        state.queue.clear();
        state.liquidVisited.clear();
        state.liquidQueue.clear();
        state.penetrated.clear();
        state.prediction.reset(predictionSettings, world.minHeight(), world.maxHeight(), eyeX, eyeY, eyeZ);
        state.rayIndex = 0;
        state.complete = false;
        state.castGeneration = state.chunkGeneration;

        // Seed the eye cell directly: the player's own cell (and through it the
        // feet cell) must always be visible, and the line-of-sight expansion
        // needs at least one visible cell to start from.
        int ex = (int) Math.floor(eyeX);
        int ey = (int) Math.floor(eyeY);
        int ez = (int) Math.floor(eyeZ);
        int minY = world.minHeight();
        int maxY = world.maxHeight();
        boolean seeded = false;
        if (ey >= minY && ey < maxY
                && isHideable(probe, ex, ey, ez)
                && (probe.flags(ex, ey, ez) & BlockFlags.OCCLUDING) == 0) {
            double ddx = ex + 0.5 - eyeX;
            double ddy = ey + 0.5 - eyeY;
            double ddz = ez + 0.5 - eyeZ;
            if (ddx * ddx + ddy * ddy + ddz * ddz <= rayDistance * rayDistance) {
                enqueueSeed(probe, state, ex, ey, ez, minY, maxY);
                seeded = true;
            }
        }
        // Rays are only a seeding mechanism for eyes outside the hideable
        // volume (surface, liquid): the line-of-sight pass fills the volume.
        state.raySeedOutside = !seeded;
        state.rayComplete = seeded || rayDirections == null || rayCount <= 0;
    }

    private static void castRay(VoxelWorld.Probe probe, State state, double eyeX, double eyeY, double eyeZ,
                                int minY, int maxY, double dx, double dy, double dz, double rayDistance) {
        VoxelRaycaster.traceVoxels(probe, eyeX, eyeY, eyeZ, dx, dy, dz, rayDistance, (x, y, z, flags) -> {
            if ((flags & BlockFlags.OCCLUDING) != 0) {
                markVisible(probe, state, state.masks, x, y, z, minY, maxY);
                if ((flags & BlockFlags.LIQUID) != 0) {
                    enqueueLiquid(probe, state, x, y, z, minY, maxY);
                } else {
                    tryPenetrate(probe, state, eyeX, eyeY, eyeZ, x, y, z, rayDistance, minY, maxY);
                }
                return false;
            }
            if (isHideable(probe, x, y, z)) {
                // The breadth-first pass marks the faces around this cell.
                enqueueSeed(probe, state, x, y, z, minY, maxY);
            } else {
                // Air in the protected surface band never seeds the pass, so
                // its hideable wall faces are marked directly along the ray.
                markAdjacentFaces(probe, state, x, y, z, minY, maxY);
            }
            return true;
        });
    }

    /**
     * Continues from a solid block along the eye-to-block line through at most
     * {@link #PENETRATION_DEPTH} blocks of a thin column/wall. The exit air cell
     * is seeded as a normal line-of-sight cell, and {@link #lineClear} also
     * passes through the same thin structure, so the whole cone behind the
     * column is revealed as if it were transparent. Real walls/floors and
     * sealed rooms fail {@link #isThinColumn} and stay opaque.
     */
    private static void tryPenetrate(VoxelWorld.Probe probe, State state,
                                     double eyeX, double eyeY, double eyeZ,
                                     int sx, int sy, int sz, double rayDistance, int minY, int maxY) {
        long sk = key(sx, sy, sz);
        if (!state.penetrated.add(sk)) {
            return;
        }
        double dx = sx + 0.5 - eyeX;
        double dy = sy + 0.5 - eyeY;
        double dz = sz + 0.5 - eyeZ;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1.0E-6 || len > PENETRATION_MAX_DISTANCE) {
            return;
        }
        if (!isThinColumn(probe, sx, sy, sz)) {
            return;
        }
        dx /= len;
        dy /= len;
        dz /= len;

        int x = sx;
        int y = sy;
        int z = sz;
        int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);
        double tDeltaX = dx == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dx);
        double tDeltaY = dy == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dy);
        double tDeltaZ = dz == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dz);
        double ox = sx + 0.5;
        double oy = sy + 0.5;
        double oz = sz + 0.5;
        double tMaxX = dx > 0 ? (x + 1 - ox) / dx : (dx < 0 ? (x - ox) / dx : Double.POSITIVE_INFINITY);
        double tMaxY = dy > 0 ? (y + 1 - oy) / dy : (dy < 0 ? (y - oy) / dy : Double.POSITIVE_INFINITY);
        double tMaxZ = dz > 0 ? (z + 1 - oz) / dz : (dz < 0 ? (z - oz) / dz : Double.POSITIVE_INFINITY);

        markVisible(probe, state, state.masks, sx, sy, sz, minY, maxY);
        int solid = 1; // the starting block itself
        for (int step = 0; step <= PENETRATION_DEPTH + 1; step++) {
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    x += stepX;
                    tMaxX += tDeltaX;
                } else {
                    z += stepZ;
                    tMaxZ += tDeltaZ;
                }
            } else if (tMaxY < tMaxZ) {
                y += stepY;
                tMaxY += tDeltaY;
            } else {
                z += stepZ;
                tMaxZ += tDeltaZ;
            }
            if (y < minY || y >= maxY) {
                return;
            }
            int flags = probe.flags(x, y, z);
            if ((flags & BlockFlags.OCCLUDING) != 0) {
                solid++;
                if (solid > PENETRATION_DEPTH || !isThinColumn(probe, x, y, z)) {
                    return;
                }
                markVisible(probe, state, state.masks, x, y, z, minY, maxY);
                continue;
            }
            // Exited the thin column into a non-occluding cell. Seed it as a
            // normal core cell; the BFS continues behind the column.
            if (!isHideable(probe, x, y, z)) {
                return;
            }
            double ddx = x + 0.5 - eyeX;
            double ddy = y + 0.5 - eyeY;
            double ddz = z + 0.5 - eyeZ;
            if (ddx * ddx + ddy * ddy + ddz * ddz > rayDistance * rayDistance) {
                return;
            }
            long cell = key(x, y, z);
            if (!isMarked(state.core, x, y, z)) {
                markCore(probe, state, x, y, z, minY, maxY);
                state.visited.add(cell);
                state.queue.addLast(cell);
                if ((flags & BlockFlags.LIQUID) != 0) {
                    enqueueLiquid(probe, state, x, y, z, minY, maxY);
                }
            }
            return;
        }
    }

    /**
     * True when a solid cell belongs to a narrow vertical column/wall: its
     * horizontal solid span in every cardinal direction is at most
     * {@link #COLUMN_MAX_SPAN}. A 1x1 or 2x2 mineshaft support passes; a
     * multi-block wall, floor, ceiling or sealed room does not.
     */
    private static boolean isThinColumn(VoxelWorld.Probe probe, int x, int y, int z) {
        if (!probe.occluding(x, y, z)) {
            return false;
        }
        for (int axis = 0; axis < 2; axis++) {
            for (int sign = -1; sign <= 1; sign += 2) {
                int run = 1;
                for (int offset = 1; offset <= COLUMN_MAX_SPAN; offset++) {
                    int nx = x + (axis == 0 ? sign * offset : 0);
                    int nz = z + (axis == 1 ? sign * offset : 0);
                    if (!probe.occluding(nx, y, nz)) {
                        break;
                    }
                    run++;
                }
                if (run > COLUMN_MAX_SPAN) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Bridges the reusable prediction shell to this pass's probe and masks.
     * Predicted cells are visible media only, never core, so they cannot seed
     * a later pass or cascade through a cave network.
     */
    private static final class PredictionTarget implements Prediction.Target {
        private State state;
        private VoxelWorld.Probe probe;
        private int minY;
        private int maxY;

        void bind(State state, VoxelWorld.Probe probe, int minY, int maxY) {
            this.state = state;
            this.probe = probe;
            this.minY = minY;
            this.maxY = maxY;
        }

        @Override
        public boolean isCandidate(int x, int y, int z) {
            if (y < minY || y >= maxY || !isHideable(probe, x, y, z)) {
                return false;
            }
            if ((probe.flags(x, y, z) & BlockFlags.OCCLUDING) != 0) {
                return false;
            }
            return !isMarked(state.masks, x, y, z);
        }

        @Override
        public void reveal(int x, int y, int z) {
            markVisible(probe, state, state.masks, x, y, z, minY, maxY);
            markAdjacentFaces(probe, state, x, y, z, minY, maxY);
        }
    }

    private static void enqueueLiquid(VoxelWorld.Probe probe, State state, int x, int y, int z,
                                      int minY, int maxY) {
        if (!isHideable(probe, x, y, z)) {
            return;
        }
        long cell = key(x, y, z);
        if (state.liquidVisited.add(cell)) {
            markVisible(probe, state, state.masks, x, y, z, minY, maxY);
            state.liquidQueue.addLast(cell);
        }
    }

    private static void markAdjacentFaces(VoxelWorld.Probe probe, State state,
                                          int x, int y, int z, int minY, int maxY) {
        for (int face = 0; face < 6; face++) {
            int nx = x + DX[face];
            int ny = y + DY[face];
            int nz = z + DZ[face];
            if (ny < minY || ny >= maxY) {
                continue;
            }
            if ((probe.flags(nx, ny, nz) & BlockFlags.OCCLUDING) != 0) {
                markVisible(probe, state, state.masks, nx, ny, nz, minY, maxY);
            }
        }
    }

    private static void enqueueSeed(VoxelWorld.Probe probe, State state, int x, int y, int z,
                                    int minY, int maxY) {
        long cell = key(x, y, z);
        if (!state.visited.add(cell)) {
            return;
        }
        markCore(probe, state, x, y, z, minY, maxY);
        state.queue.addLast(cell);
    }

    /**
     * True when the cell is part of the volume the masker may replace: at or
     * below the column's landscape surface and inside a cached chunk.
     */
    private static boolean isHideable(VoxelWorld.Probe probe, int x, int y, int z) {
        return probe.loaded(x, z) && y <= probe.surfaceY(x, z);
    }

    private static boolean lineClear(VoxelWorld.Probe probe, double ox, double oy, double oz,
                                     double tx, double ty, double tz) {
        double dx = tx - ox;
        double dy = ty - oy;
        double dz = tz - oz;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1.0E-6) {
            return true;
        }
        dx /= len;
        dy /= len;
        dz /= len;

        int x = (int) Math.floor(ox);
        int y = (int) Math.floor(oy);
        int z = (int) Math.floor(oz);
        int targetX = (int) Math.floor(tx);
        int targetY = (int) Math.floor(ty);
        int targetZ = (int) Math.floor(tz);

        int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);
        double tDeltaX = dx == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dx);
        double tDeltaY = dy == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dy);
        double tDeltaZ = dz == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dz);
        double tMaxX = dx > 0 ? (x + 1 - ox) / dx : (dx < 0 ? (x - ox) / dx : Double.POSITIVE_INFINITY);
        double tMaxY = dy > 0 ? (y + 1 - oy) / dy : (dy < 0 ? (y - oy) / dy : Double.POSITIVE_INFINITY);
        double tMaxZ = dz > 0 ? (z + 1 - oz) / dz : (dz < 0 ? (z - oz) / dz : Double.POSITIVE_INFINITY);

        int maxSteps = (int) (len * 3.0) + 64;
        int steps = 0;
        while (steps < maxSteps) {
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    x += stepX;
                    tMaxX += tDeltaX;
                } else {
                    z += stepZ;
                    tMaxZ += tDeltaZ;
                }
            } else if (tMaxY < tMaxZ) {
                y += stepY;
                tMaxY += tDeltaY;
            } else {
                z += stepZ;
                tMaxZ += tDeltaZ;
            }
            steps++;
            if (x == targetX && y == targetY && z == targetZ) {
                return true;
            }
            if (!probe.occluding(x, y, z)) {
                continue;
            }
            // Pass through a thin column/wall of at most PENETRATION_DEPTH
            // solid blocks. A real wall, floor, ceiling or sealed room fails
            // isThinColumn and blocks sight.
            int solids = 0;
            while (probe.occluding(x, y, z)) {
                solids++;
                if (solids > PENETRATION_DEPTH || !isThinColumn(probe, x, y, z)) {
                    return false;
                }
                if (steps++ >= maxSteps) {
                    return false;
                }
                if (tMaxX < tMaxY) {
                    if (tMaxX < tMaxZ) {
                        x += stepX;
                        tMaxX += tDeltaX;
                    } else {
                        z += stepZ;
                        tMaxZ += tDeltaZ;
                    }
                } else if (tMaxY < tMaxZ) {
                    y += stepY;
                    tMaxY += tDeltaY;
                } else {
                    z += stepZ;
                    tMaxZ += tDeltaZ;
                }
                if (x == targetX && y == targetY && z == targetZ) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Marks a line-of-sight cell as both revealed and expansion-capable. */
    private static void markCore(VoxelWorld.Probe probe, State state, int x, int y, int z,
                                 int minY, int maxY) {
        if (markVisible(probe, state, state.masks, x, y, z, minY, maxY)) {
            markVisible(probe, state, state.core, x, y, z, minY, maxY);
        }
    }

    /** Marks an exposed wall/media face or a visible air cell. */
    private static boolean markVisible(VoxelWorld.Probe probe, State state, Long2ObjectMap<long[]> masks,
                                       int x, int y, int z, int minY, int maxY) {
        if (y < minY || y >= maxY) {
            return false;
        }
        if (!isHideable(probe, x, y, z)) {
            return false;
        }
        int localX = x & 15;
        int localZ = z & 15;
        long key = PlayerVisibility.sectionKey(x >> 4, z >> 4, y >> 4);
        long[] mask = masks.get(key);
        if (mask == null) {
            mask = new long[64];
            masks.put(key, mask);
            if (masks == state.masks) {
                state.sectionOrder.addLast(key);
            }
        } else if (masks == state.masks && state.shared.contains(key)) {
            // Copy-on-write: the published snapshot still references the old array.
            mask = mask.clone();
            masks.put(key, mask);
            state.shared.remove(key);
        }
        int i = ((y & 15) << 8) | ((z & 15) << 4) | localX;
        int word = i >>> 6;
        long bit = 1L << (i & 63);
        if ((mask[word] & bit) == 0) {
            mask[word] |= bit;
            if (masks == state.masks && state.dirtySections.add(key)) {
                state.dirtyList.addLast(key);
            }
        }
        return true;
    }

    private static boolean isMarked(Long2ObjectMap<long[]> masks, int x, int y, int z) {
        long key = PlayerVisibility.sectionKey(x >> 4, z >> 4, y >> 4);
        long[] mask = masks.get(key);
        if (mask == null) {
            return false;
        }
        int i = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        return (mask[i >>> 6] & (1L << (i & 63))) != 0;
    }

    private static void clearBit(State state, Long2ObjectMap<long[]> masks, int x, int y, int z) {
        long key = PlayerVisibility.sectionKey(x >> 4, z >> 4, y >> 4);
        long[] mask = masks.get(key);
        if (mask == null) {
            return;
        }
        if (masks == state.masks && state.shared.contains(key)) {
            mask = mask.clone();
            masks.put(key, mask);
            state.shared.remove(key);
        }
        int i = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        int word = i >>> 6;
        long bit = 1L << (i & 63);
        if ((mask[word] & bit) != 0) {
            mask[word] &= ~bit;
            if (masks == state.masks && state.dirtySections.add(key)) {
                state.dirtyList.addLast(key);
            }
        }
    }

    private static void evictOldSections(State state, int maxSections) {
        while (state.masks.size() > maxSections && !state.sectionOrder.isEmpty()) {
            long key = state.sectionOrder.pollFirst();
            if (state.masks.remove(key) == null) {
                continue;
            }
            state.core.remove(key);
            state.shared.remove(key);
            if (state.dirtySections.add(key)) {
                state.dirtyList.addLast(key);
            }
        }
    }

    private static double sq(double value) {
        return value * value;
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | ((y + 2048) & 0xFFF);
    }

    private static int unpackX(long key) {
        return (int) (key >> 38);
    }

    private static int unpackY(long key) {
        return (int) (key & 0xFFF) - 2048;
    }

    private static int unpackZ(long key) {
        return (int) ((key << 26) >> 38);
    }
}
