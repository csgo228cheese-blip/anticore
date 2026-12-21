package dev.serverdev.vision.core.world;

import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import dev.serverdev.vision.core.block.BlockClassifier;
import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.util.LongArrayDeque;
import dev.serverdev.vision.core.util.LongHashSet;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Cached, per-column terrain metadata of one chunk.
 *
 * <p>The original packet sections are kept untouched; masking always operates
 * on copies. Section masks are built lazily because only sections near a player
 * are ever needed for raycasting.</p>
 */
public final class ChunkData {
    private final int chunkX;
    private final int chunkZ;
    private final int minSectionY;
    private final int sectionCount;
    private final BaseChunk[] sections;
    private final BlockClassifier classifier;
    private final int defaultFillStateId;

    private final AtomicReferenceArray<SectionData> sectionData;
    private final java.util.concurrent.locks.ReentrantReadWriteLock sectionLock =
            new java.util.concurrent.locks.ReentrantReadWriteLock();
    private volatile int[] surfaceY;
    /** Highest landscape block connected to the world floor (floating islands excluded). */
    private volatile int[] groundSurfaceY = new int[256];
    /** Lowest landscape block of a detached top mass, or {@link #NO_FLOATING}. */
    private volatile int[] islandBottomY = new int[256];
    private volatile boolean hasFloatingIslands;
    private static final int NO_FLOATING = Integer.MIN_VALUE;
    /** Minimum solid thickness for a detached mass to count as island terrain. */
    private static final int MIN_FLOATING_DEPTH = 2;
    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};
    /** World that owns this column; attached by WorldData.putChunk before masking. */
    private volatile WorldData worldData;
    /** Local landscape bitset, retained only for chunks with unvisited top masses. */
    private long[] localLandscapeBits;
    /** Local landscape bitset cells reached from the world floor inside this chunk. */
    private long[] localGroundedBits;
    private volatile boolean hasFloatingCandidates;
    /** A landscape block changed and the local floating bitsets need a rebuild. */
    private volatile boolean localFloatingDirty;
    private final boolean[] openWater = new boolean[256];
    private volatile boolean hasOpenWater;
    private volatile int maxSurfaceY;
    private volatile int minSurfaceY;
    private volatile long version;

    public ChunkData(int chunkX, int chunkZ, int minSectionY, int sectionCount, BaseChunk[] sections,
                     BlockClassifier classifier, int defaultFillStateId) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.minSectionY = minSectionY;
        this.sectionCount = sectionCount;
        this.sections = sections;
        this.classifier = classifier;
        this.defaultFillStateId = defaultFillStateId;
        this.sectionData = new AtomicReferenceArray<>(sectionCount);
        this.surfaceY = computeSurface(sections, minSectionY, classifier, openWater);
        computeLocalFloatingLayers(sections, minSectionY, classifier, this.surfaceY);
        this.hasOpenWater = anyOpenWater(openWater);
        recomputeSurfaceBounds();
        this.version = 1;
    }

    public int chunkX() {
        return chunkX;
    }

    public int chunkZ() {
        return chunkZ;
    }

    public int minSectionY() {
        return minSectionY;
    }

    public int sectionCount() {
        return sectionCount;
    }

    public BaseChunk[] sections() {
        return sections;
    }

    public int defaultFillStateId() {
        return defaultFillStateId;
    }

    public boolean isTerrainState(int stateId) {
        return BlockFlags.isTerrain(classifier.flags(stateId));
    }

    /**
     * Hidden blocks that keep their real state to preserve rock/soil variety:
     * full solid natural cubes only. Liquids, pointed dripstone, plants, tree
     * parts and other non-full blocks are hidden with fill instead, otherwise
     * a hidden lake or dripstone cave stays visible through the replenished
     * terrain.
     */
    public boolean isPreservableState(int stateId) {
        int flags = classifier.flags(stateId);
        return BlockFlags.isNatural(flags)
                && (flags & BlockFlags.OCCLUDING) != 0
                && (flags & BlockFlags.LIQUID) == 0
                && (flags & BlockFlags.VISIBLE_MEDIA) == 0
                && (flags & BlockFlags.TREE) == 0;
    }

    public boolean isLiquidState(int stateId) {
        return BlockFlags.isLiquid(classifier.flags(stateId));
    }

    public boolean isLiquidAt(int worldX, int worldY, int worldZ) {
        int idx = sectionIndexForY(worldY);
        if (idx < 0 || idx >= sectionCount) {
            return false;
        }
        sectionLock.readLock().lock();
        try {
            BaseChunk section = sections[idx];
            if (section == null) {
                return false;
            }
            return isLiquidState(section.getBlockId(worldX & 15, worldY & 15, worldZ & 15));
        } finally {
            sectionLock.readLock().unlock();
        }
    }

    public long version() {
        return version;
    }

    public int surfaceY(int localX, int localZ) {
        return surfaceY[(localZ & 15) << 4 | (localX & 15)];
    }

    public int maxSurfaceY() {
        return maxSurfaceY;
    }

    public int minSurfaceY() {
        return minSurfaceY;
    }

    public boolean isProtected(int localX, int worldY, int localZ, int surfaceLayers) {
        return worldY > surfaceY(localX, localZ) - surfaceLayers;
    }

    public boolean hasFloatingIslands() {
        return hasFloatingIslands;
    }

    /** True when this chunk retains local unvisited landscape masses to classify. */
    public boolean hasFloatingCandidates() {
        return hasFloatingCandidates;
    }

    /** True when a landscape block edit invalidated the local floating bitsets. */
    public boolean needsFloatingRebuild() {
        return localFloatingDirty;
    }

    /** Attaches the owning world; called before the chunk is used for masking. */
    public void attachWorld(WorldData world) {
        this.worldData = world;
    }

    /**
     * True for open air/water between the ground and the underside of a
     * detached top mass (a natural floating island). Those cells must stay
     * real instead of being filled like an enclosed cave.
     */
    public boolean isFloatingGap(int localX, int worldY, int localZ) {
        if (!hasFloatingIslands) {
            return false;
        }
        int col = (localZ & 15) << 4 | (localX & 15);
        int bottom = islandBottomY[col];
        return bottom != NO_FLOATING && worldY > groundSurfaceY[col] && worldY < bottom;
    }

    public int sectionIndexForY(int worldY) {
        return (worldY >> 4) - minSectionY;
    }

    /**
     * Takes the read side of the section lock. Callers that read raw
     * {@link BaseChunk} data (maskers, ore rewriting) must hold it so a
     * concurrent block update cannot resize a palette under them. The
     * visibility engine reads immutable {@link SectionData} snapshots and does
     * not need this lock.
     */
    public void lockSections() {
        sectionLock.readLock().lock();
    }

    public void unlockSections() {
        sectionLock.readLock().unlock();
    }

    public SectionData section(int index) {
        if (index < 0 || index >= sectionCount) {
            return null;
        }
        SectionData data = sectionData.get(index);
        if (data != null) {
            return data;
        }
        sectionLock.readLock().lock();
        try {
            data = sectionData.get(index);
            if (data == null) {
                data = SectionData.buildFromBaseChunk(index, sections[index], classifier, defaultFillStateId);
                sectionData.set(index, data);
            }
            return data;
        } finally {
            sectionLock.readLock().unlock();
        }
    }

    public SectionData sectionForY(int worldY) {
        return section(sectionIndexForY(worldY));
    }

    /** What a single protocol block change did to the cached column. */
    public record BlockUpdate(int oldStateId, int newStateId, int oldSurfaceY, int newSurfaceY) {
    }

    public boolean hasOpenWater() {
        return hasOpenWater;
    }

    /** True when this column has sky-exposed water above its landscape surface. */
    public boolean openWater(int localX, int localZ) {
        return openWater[((localZ & 15) << 4) | (localX & 15)];
    }

    /**
     * Applies a protocol block change to the cached original section and
     * invalidates every mask that depends on it.
     */
    public BlockUpdate applyBlockChange(int worldX, int worldY, int worldZ, int stateId) {
        int idx = sectionIndexForY(worldY);
        if (idx < 0 || idx >= sectionCount) {
            return null;
        }
        sectionLock.writeLock().lock();
        try {
            BaseChunk section = sections[idx];
            if (section == null) {
                // A null section is an empty protocol section. Materialise it so
                // the change is visible to the shared original Column as well.
                section = BaseChunk.create();
                sections[idx] = section;
            }
            int lx = worldX & 15;
            int ly = worldY & 15;
            int lz = worldZ & 15;
            int oldState = section.getBlockId(lx, ly, lz);
            section.set(lx, ly, lz, stateId);
            sectionData.set(idx, null);
            int col = (lz << 4) | lx;
            int old = surfaceY[col];
            int oldFlags = classifier.flags(oldState);
            int newFlags = classifier.flags(stateId);
            if (BlockFlags.isLandscape(oldFlags) != BlockFlags.isLandscape(newFlags)) {
                localFloatingDirty = true;
            }
            if (oldFlags == newFlags && oldState == stateId) {
                version++;
                return new BlockUpdate(oldState, stateId, old, old);
            }
            int updated = old;
            if (BlockFlags.isLandscape(newFlags)) {
                if (worldY >= old) {
                    updated = worldY;
                }
            } else if (BlockFlags.isLandscape(oldFlags) && worldY == old) {
                updated = scanDown(idx, lx, lz, old - 1);
            } else if (BlockFlags.isWater(newFlags) || BlockFlags.isTree(newFlags)
                    || BlockFlags.isWater(oldFlags) || BlockFlags.isTree(oldFlags)) {
                // Water/tree presence affects the open-water column policy even
                // when the landscape surface itself did not move.
                recomputeOpenWaterColumn(lx, lz);
            }
            if (updated != old) {
                int[] copy = surfaceY.clone();
                copy[col] = updated;
                surfaceY = copy;
                recomputeOpenWater(lx, lz, updated);
                recomputeSurfaceBounds();
            }
            version++;
            return new BlockUpdate(oldState, stateId, old, updated);
        } finally {
            sectionLock.writeLock().unlock();
        }
    }

    private int scanDown(int fromSection, int lx, int lz, int startY) {
        int y = startY;
        int idx = fromSection;
        while (idx >= 0) {
            int base = (minSectionY + idx) * 16;
            if (y < base) {
                idx--;
                if (idx < 0) {
                    break;
                }
                y = (minSectionY + idx) * 16 + 15;
                continue;
            }
            if (y > base + 15) {
                y = base + 15;
            }
            BaseChunk section = sections[idx];
            if (section == null || section.isEmpty()) {
                idx--;
                if (idx < 0) {
                    break;
                }
                y = (minSectionY + idx) * 16 + 15;
                continue;
            }
            while (y >= base) {
                int flags = classifier.flags(section.getBlockId(lx, y & 15, lz));
                if ((flags & BlockFlags.LANDSCAPE) != 0) {
                    return y;
                }
                y--;
            }
            idx--;
            if (idx >= 0) {
                y = (minSectionY + idx) * 16 + 15;
            }
        }
        return minSectionY * 16 - 1;
    }

    private void recomputeOpenWaterColumn(int lx, int lz) {
        int col = (lz << 4) | lx;
        boolean open = scanOpenWater(lx, lz, surfaceY[col], sections, minSectionY);
        if (openWater[col] != open) {
            openWater[col] = open;
            hasOpenWater = anyOpenWater(openWater);
        }
    }

    private void recomputeOpenWater(int lx, int lz, int surface) {
        int col = (lz << 4) | lx;
        openWater[col] = scanOpenWater(lx, lz, surface, sections, minSectionY);
        hasOpenWater = anyOpenWater(openWater);
    }

    private static boolean anyOpenWater(boolean[] columns) {
        for (boolean open : columns) {
            if (open) {
                return true;
            }
        }
        return false;
    }

    private boolean scanOpenWater(int lx, int lz, int surface, BaseChunk[] sections, int minSectionY) {
        if (surface < (minSectionY << 4)) {
            return false;
        }
        // Water above the landscape surface is sky-exposed. Walk the few blocks
        // between the top of the column and the landscape surface.
        for (int idx = sections.length - 1; idx >= 0; idx--) {
            int base = (minSectionY + idx) * 16;
            if (base + 15 <= surface) {
                break;
            }
            BaseChunk section = sections[idx];
            if (section == null || section.isEmpty()) {
                continue;
            }
            int from = Math.min(base + 15, Math.max(base, surface + 1));
            if (from < base) {
                continue;
            }
            for (int y = from; y >= base && y > surface; y--) {
                int flags = classifier.flags(section.getBlockId(lx, y & 15, lz));
                if ((flags & BlockFlags.WATER) != 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private void recomputeSurfaceBounds() {
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int y : surfaceY) {
            if (y < min) {
                min = y;
            }
            if (y > max) {
                max = y;
            }
        }
        minSurfaceY = min;
        maxSurfaceY = max;
    }

    /**
     * Finds the highest landscape block of every column. Water, leaves, logs
     * and other tree parts are skipped so an ocean or a tree canopy does not
     * become the terrain surface and hide the ground below it.
     *
     * <p>Naturally generated floating islands are detached from the ground
     * mass. If the top landscape run has an air gap underneath, the chunk is
     * checked with a 3D flood fill from the world floor: only terrain connected
     * to the bottom counts as the hiding surface, so the open air below a
     * floating island is never filled with stone. Chunks without such a
     * candidate keep the cheap top-down scan.</p>
     */
    private static int[] computeSurface(BaseChunk[] sections, int minSectionY, BlockClassifier classifier,
                                        boolean[] openWater) {
        int[] surface = new int[256];
        int minY = minSectionY * 16;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int col = (z << 4) | x;
                int found = minY - 1;
                boolean water = false;
                outer:
                for (int idx = sections.length - 1; idx >= 0; idx--) {
                    BaseChunk section = sections[idx];
                    if (section == null || section.isEmpty()) {
                        continue;
                    }
                    for (int y = 15; y >= 0; y--) {
                        int flags = classifier.flags(section.getBlockId(x, y, z));
                        if ((flags & BlockFlags.TREE) != 0) {
                            continue;
                        }
                        if ((flags & BlockFlags.LANDSCAPE) != 0) {
                            found = (minSectionY + idx) * 16 + y;
                            break outer;
                        }
                        if ((flags & BlockFlags.WATER) != 0) {
                            water = true;
                        }
                    }
                }
                surface[col] = found;
                openWater[col] = water;
            }
        }
        return surface;
    }

    /**
     * Cheap pre-check: a column whose top landscape run ends above an air gap
     * of at least twelve blocks might be a floating island. Caves trigger the
     * flood fill too, which then correctly keeps the cave roof because it is
     * laterally connected to the ground mass.
     */
    private static boolean hasFloatingCandidate(BaseChunk[] sections, int minSectionY,
                                                BlockClassifier classifier, int[] surface, int minY) {
        final int scanDepth = 64;
        final int gapProbe = 16;
        for (int col = 0; col < 256; col++) {
            int x = col & 15;
            int z = col >>> 4;
            int top = surface[col];
            if (top < minY) {
                continue;
            }
            int airRun = 0;
            for (int y = top, depth = 0; y >= minY && depth < scanDepth; y--, depth++) {
                if (isLandscape(sections, minSectionY, classifier, x, y, z)) {
                    airRun = 0;
                } else if (++airRun >= gapProbe) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isLandscape(BaseChunk[] sections, int minSectionY, BlockClassifier classifier,
                                       int x, int y, int z) {
        int idx = (y >> 4) - minSectionY;
        if (idx < 0 || idx >= sections.length) {
            return false;
        }
        BaseChunk section = sections[idx];
        if (section == null || section.isEmpty()) {
            return false;
        }
        return (classifier.flags(section.getBlockId(x, y & 15, z)) & BlockFlags.LANDSCAPE) != 0;
    }

    /**
     * Local pass: flood landscape blocks connected to the world floor inside
     * this chunk. Only chunks with an unvisited landscape mass keep the
     * landscape/grounded bitsets for the cross-chunk classification.
     */
    private void computeLocalFloatingLayers(BaseChunk[] sections, int minSectionY,
                                            BlockClassifier classifier, int[] surface) {
        int minY = minSectionY * 16;
        int[] ground = new int[256];
        Arrays.fill(ground, minY - 1);
        Arrays.fill(islandBottomY, NO_FLOATING);
        hasFloatingIslands = false;
        hasFloatingCandidates = false;
        localLandscapeBits = null;
        localGroundedBits = null;
        if (sections.length == 0 || !hasFloatingCandidate(sections, minSectionY, classifier, surface, minY)) {
            groundSurfaceY = ground;
            return;
        }
        int sectionCount = sections.length;
        int words = sectionCount * 64;
        GroundScratch scratch = GROUND_SCRATCH.get();
        long[] land = scratch.landscape(words);
        long[] visited = scratch.visited(words);
        int[] queue = scratch.queue(sectionCount * 4096);
        for (int si = 0; si < sectionCount; si++) {
            BaseChunk section = sections[si];
            if (section == null || section.isEmpty()) {
                continue;
            }
            int baseWord = si << 6;
            for (int idx = 0; idx < 4096; idx++) {
                int x = idx & 15;
                int z = (idx >>> 4) & 15;
                int y = (idx >>> 8) & 15;
                if ((classifier.flags(section.getBlockId(x, y, z)) & BlockFlags.LANDSCAPE) != 0) {
                    land[baseWord + (idx >>> 6)] |= 1L << (idx & 63);
                }
            }
        }
        int tail = 0;
        for (int idx = 0; idx < 4096; idx++) {
            tail = enqueueGroundCell(0, idx, land, visited, queue, tail);
        }
        int head = 0;
        while (head < tail) {
            int cell = queue[head++];
            int si = cell >>> 12;
            int idx = cell & 4095;
            int lx = idx & 15;
            int lz = (idx >>> 4) & 15;
            int ly = (idx >>> 8) & 15;
            int y = (minSectionY + si) * 16 + ly;
            int col = (lz << 4) | lx;
            if (y > ground[col]) {
                ground[col] = y;
            }
            if (lx > 0) {
                tail = enqueueGroundCell(si, idx - 1, land, visited, queue, tail);
            }
            if (lx < 15) {
                tail = enqueueGroundCell(si, idx + 1, land, visited, queue, tail);
            }
            if (lz > 0) {
                tail = enqueueGroundCell(si, idx - 16, land, visited, queue, tail);
            }
            if (lz < 15) {
                tail = enqueueGroundCell(si, idx + 16, land, visited, queue, tail);
            }
            if (ly > 0) {
                tail = enqueueGroundCell(si, idx - 256, land, visited, queue, tail);
            } else if (si > 0) {
                tail = enqueueGroundCell(si - 1, idx + 3840, land, visited, queue, tail);
            }
            if (ly < 15) {
                tail = enqueueGroundCell(si, idx + 256, land, visited, queue, tail);
            } else if (si + 1 < sectionCount) {
                tail = enqueueGroundCell(si + 1, idx - 3840, land, visited, queue, tail);
            }
        }
        groundSurfaceY = ground;
        boolean unvisited = false;
        for (int i = 0; i < words; i++) {
            if ((land[i] & ~visited[i]) != 0L) {
                unvisited = true;
                break;
            }
        }
        if (unvisited) {
            localLandscapeBits = Arrays.copyOf(land, words);
            localGroundedBits = Arrays.copyOf(visited, words);
            hasFloatingCandidates = true;
        }
    }

    /** Rebuilds the local landscape/grounded bitsets after block edits. */
    public synchronized void rebuildLocalFloatingLayers() {
        if (!localFloatingDirty) {
            return;
        }
        sectionLock.readLock().lock();
        try {
            computeLocalFloatingLayers(sections, minSectionY, classifier, surfaceY);
        } finally {
            sectionLock.readLock().unlock();
        }
        localFloatingDirty = false;
        version++;
    }

    /**
     * Cross-chunk classification of detached landscape masses.
     *
     * <p>A mass is a floating island only when its 6-connected component of
     * landscape blocks cannot reach any floor-grounded landscape cell in any
     * cached neighbour chunk. A cave roof whose link to the ground lies across
     * a chunk border is connected to grounded cells there and is not an
     * island. A frontier reaching an unloaded neighbour chunk is treated as
     * detached so islands at the loaded edge keep their gap; when that chunk
     * arrives and grounds the mass, the column is reclassified and refreshed.</p>
     *
     * @return true when the visible floating-gap arrays changed
     */
    public synchronized boolean recomputeFloatingLayers(WorldData world) {
        this.worldData = world;
        if (localFloatingDirty) {
            rebuildLocalFloatingLayers();
        }
        if (!hasFloatingCandidates || localLandscapeBits == null || localGroundedBits == null) {
            boolean changed = hasFloatingIslands;
            if (changed) {
                islandBottomY = new int[256];
                Arrays.fill(islandBottomY, NO_FLOATING);
                hasFloatingIslands = false;
                version++;
            }
            return changed;
        }
        if (world == null) {
            return false;
        }
        int[] nextBottom = new int[256];
        Arrays.fill(nextBottom, NO_FLOATING);
        int[] localDepth = new int[256];
        int[] localBottom = new int[256];
        LongHashSet processedLocal = new LongHashSet(256);
        LongHashSet visited = new LongHashSet(4096);
        LongArrayDeque queue = new LongArrayDeque(4096);
        LongArrayDeque localCells = new LongArrayDeque(512);
        int minHeight = world.minHeight();
        int maxHeight = world.maxHeight();
        long[] land = localLandscapeBits;
        long[] grounded = localGroundedBits;
        int sectionCount = this.sectionCount;
        for (int si = 0; si < sectionCount; si++) {
            int baseWord = si << 6;
            for (int wi = 0; wi < 64; wi++) {
                long bits = land[baseWord + wi] & ~grounded[baseWord + wi];
                while (bits != 0L) {
                    int bit = Long.numberOfTrailingZeros(bits);
                    bits &= bits - 1;
                    int idx = (wi << 6) | bit;
                    int lx = idx & 15;
                    int lz = (idx >>> 4) & 15;
                    int ly = (idx >>> 8) & 15;
                    int wy = (minSectionY + si) * 16 + ly;
                    int wx = (chunkX << 4) + lx;
                    int wz = (chunkZ << 4) + lz;
                    long startKey = worldKey(wx, wy, wz);
                    if (processedLocal.contains(startKey)) {
                        continue;
                    }
                    visited.clear();
                    queue.clear();
                    localCells.clear();
                    visited.add(startKey);
                    queue.addLast(startKey);
                    localCells.addLast(startKey);
                    boolean isGrounded = false;
                    int limit = 262_144;
                    while (!queue.isEmpty() && !isGrounded) {
                        long cell = queue.pollFirst();
                        int cx = unpackX(cell);
                        int cy = unpackY(cell);
                        int cz = unpackZ(cell);
                        for (int dir = 0; dir < 6 && !isGrounded; dir++) {
                            int nx = cx + DX[dir];
                            int ny = cy + DY[dir];
                            int nz = cz + DZ[dir];
                            if (ny < minHeight || ny >= maxHeight) {
                                continue;
                            }
                            int ncx = nx >> 4;
                            int ncz = nz >> 4;
                            if (ncx == chunkX && ncz == chunkZ) {
                                int nsi = (ny >> 4) - minSectionY;
                                if (nsi < 0 || nsi >= sectionCount) {
                                    continue;
                                }
                                int nidx = ((ny & 15) << 8) | ((nz & 15) << 4) | (nx & 15);
                                int word = (nsi << 6) + (nidx >>> 6);
                                long cellBit = 1L << (nidx & 63);
                                if ((land[word] & cellBit) == 0L) {
                                    continue;
                                }
                                if ((grounded[word] & cellBit) != 0L) {
                                    isGrounded = true;
                                    break;
                                }
                                long nk = worldKey(nx, ny, nz);
                                if (visited.add(nk)) {
                                    queue.addLast(nk);
                                    localCells.addLast(nk);
                                    if (visited.size() > limit) {
                                        queue.clear();
                                        break;
                                    }
                                }
                            } else {
                                ChunkData neighbour = world.chunk(ncx, ncz);
                                if (neighbour == null) {
                                    continue;
                                }
                                if (!neighbour.isLocalLandscapeCell(nx & 15, ny, nz & 15)) {
                                    continue;
                                }
                                if (neighbour.isLocallyGroundedCell(nx & 15, ny, nz & 15)) {
                                    isGrounded = true;
                                    break;
                                }
                                long nk = worldKey(nx, ny, nz);
                                if (visited.add(nk)) {
                                    queue.addLast(nk);
                                    if (visited.size() > limit) {
                                        queue.clear();
                                        break;
                                    }
                                }
                            }
                        }
                    }
                    if (isGrounded) {
                        while (!localCells.isEmpty()) {
                            processedLocal.add(localCells.pollFirst());
                        }
                        continue;
                    }
                    // A frontier that reaches an unloaded chunk is treated as
                    // detached (keep the island gap) instead of filling an
                    // island that sits at the loaded edge. If that neighbour
                    // later arrives and grounds the mass, reclassifyFloatingAround
                    // changes the result and refreshes the column.
                    int[] depth = localDepth;
                    int[] bottom = localBottom;
                    Arrays.fill(depth, 0);
                    Arrays.fill(bottom, Integer.MAX_VALUE);
                    while (!localCells.isEmpty()) {
                        long cell = localCells.pollFirst();
                        processedLocal.add(cell);
                        int cy = unpackY(cell);
                        int cx = unpackX(cell);
                        int cz = unpackZ(cell);
                        int col = ((cz & 15) << 4) | (cx & 15);
                        depth[col]++;
                        if (cy < bottom[col]) {
                            bottom[col] = cy;
                        }
                    }
                    for (int col = 0; col < 256; col++) {
                        // A one/two-block-thick plank or slab platform inside a
                        // flooded mineshaft is a structure, not a floating
                        // island. Preserving the water gap below it exposed the
                        // hidden water mine; natural islands are thick masses.
                        if (depth[col] >= MIN_FLOATING_DEPTH
                                && (nextBottom[col] == NO_FLOATING || bottom[col] < nextBottom[col])) {
                            nextBottom[col] = bottom[col];
                        }
                    }
                }
            }
        }
        boolean newHas = false;
        for (int col = 0; col < 256; col++) {
            if (nextBottom[col] != NO_FLOATING) {
                newHas = true;
                break;
            }
        }
        boolean changed = newHas != hasFloatingIslands;
        if (!changed && newHas) {
            int[] old = islandBottomY;
            for (int col = 0; col < 256; col++) {
                if (old[col] != nextBottom[col]) {
                    changed = true;
                    break;
                }
            }
        }
        if (changed) {
            islandBottomY = nextBottom;
            hasFloatingIslands = newHas;
            version++;
        }
        return changed;
    }

    private boolean isLocalLandscapeCell(int lx, int worldY, int lz) {
        if (localLandscapeBits != null && localGroundedBits != null) {
            int si = (worldY >> 4) - minSectionY;
            if (si < 0 || si >= sectionCount) {
                return false;
            }
            int idx = ((worldY & 15) << 8) | ((lz & 15) << 4) | (lx & 15);
            int word = (si << 6) + (idx >>> 6);
            return (localLandscapeBits[word] & (1L << (idx & 63))) != 0L;
        }
        int si = (worldY >> 4) - minSectionY;
        if (si < 0 || si >= sectionCount) {
            return false;
        }
        sectionLock.readLock().lock();
        try {
            BaseChunk section = sections[si];
            if (section == null || section.isEmpty()) {
                return false;
            }
            return (classifier.flags(section.getBlockId(lx & 15, worldY & 15, lz & 15))
                    & BlockFlags.LANDSCAPE) != 0;
        } finally {
            sectionLock.readLock().unlock();
        }
    }

    private boolean isLocallyGroundedCell(int lx, int worldY, int lz) {
        if (localGroundedBits == null) {
            return true;
        }
        int si = (worldY >> 4) - minSectionY;
        if (si < 0 || si >= sectionCount) {
            return false;
        }
        int idx = ((worldY & 15) << 8) | ((lz & 15) << 4) | (lx & 15);
        int word = (si << 6) + (idx >>> 6);
        return (localGroundedBits[word] & (1L << (idx & 63))) != 0L;
    }

    private static long worldKey(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | ((y + 2048) & 0xFFF);
    }

    private static int unpackX(long key) {
        int x = (int) (key >> 38);
        if ((x & 0x2000000) != 0) {
            x |= ~0x3FFFFFF;
        }
        return x;
    }

    private static int unpackY(long key) {
        return (int) (key & 0xFFF) - 2048;
    }

    private static int unpackZ(long key) {
        int z = (int) ((key << 26) >> 38);
        if ((z & 0x2000000) != 0) {
            z |= ~0x3FFFFFF;
        }
        return z;
    }

    private static int enqueueGroundCell(int si, int idx, long[] land, long[] visited, int[] queue, int tail) {
        int word = (si << 6) + (idx >>> 6);
        long bit = 1L << (idx & 63);
        if ((land[word] & bit) == 0 || (visited[word] & bit) != 0) {
            return tail;
        }
        visited[word] |= bit;
        queue[tail] = (si << 12) | idx;
        return tail + 1;
    }

    private static final ThreadLocal<GroundScratch> GROUND_SCRATCH = ThreadLocal.withInitial(GroundScratch::new);

    private static final class GroundScratch {
        private long[] landscape = new long[0];
        private long[] visited = new long[0];
        private int[] queue = new int[0];

        long[] landscape(int words) {
            if (landscape.length < words) {
                landscape = new long[words];
            } else {
                Arrays.fill(landscape, 0, words, 0L);
            }
            return landscape;
        }

        long[] visited(int words) {
            if (visited.length < words) {
                visited = new long[words];
            } else {
                Arrays.fill(visited, 0, words, 0L);
            }
            return visited;
        }

        int[] queue(int capacity) {
            if (queue.length < capacity) {
                queue = new int[capacity];
            }
            return queue;
        }
    }
}