package dev.serverdev.vision.core.world;

import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import dev.serverdev.vision.core.block.BlockClassifier;
import dev.serverdev.vision.core.block.BlockFlags;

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
    private final int[] groundSurfaceY = new int[256];
    /** Lowest landscape block of a detached top mass, or {@link #NO_FLOATING}. */
    private final int[] islandBottomY = new int[256];
    private volatile boolean hasFloatingIslands;
    private static final int NO_FLOATING = Integer.MIN_VALUE;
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
        computeFloatingLayers(sections, minSectionY, classifier, this.surfaceY);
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
     * Finds detached top masses (floating islands / End-style terrain) with a
     * flood fill from the world floor. Ground-connected terrain is recorded
     * per column; any landscape left above it belongs to a floating island and
     * its lowest block becomes the island bottom. The open gap between the
     * ground and that bottom stays real in the masker.
     */
    private void computeFloatingLayers(BaseChunk[] sections, int minSectionY,
                                       BlockClassifier classifier, int[] surface) {
        int minY = minSectionY * 16;
        Arrays.fill(groundSurfaceY, minY - 1);
        Arrays.fill(islandBottomY, NO_FLOATING);
        hasFloatingIslands = false;
        if (sections.length == 0 || !hasFloatingCandidate(sections, minSectionY, classifier, surface, minY)) {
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
            if (y > groundSurfaceY[col]) {
                groundSurfaceY[col] = y;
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
        for (int col = 0; col < 256; col++) {
            int top = surface[col];
            if (top < minY) {
                continue;
            }
            int ground = groundSurfaceY[col];
            // A floating island floats over void, not over a cave floor. A
            // cave roof can be disconnected from the floor *inside this one
            // chunk* while being laterally connected to grounded terrain in a
            // neighbouring chunk; treating it as an island left the whole cave
            // open in the hidden terrain (large client-side holes). Only
            // preserve a gap when this column has no floor-connected landscape
            // at all, which is the actual floating-island case.
            if (ground != minY - 1) {
                continue;
            }
            int bottom = NO_FLOATING;
            for (int y = top; y > ground; y--) {
                int si = (y >> 4) - minSectionY;
                if (si < 0 || si >= sectionCount) {
                    break;
                }
                int idx = ((y & 15) << 8) | col;
                int word = (si << 6) + (idx >>> 6);
                long bit = 1L << (idx & 63);
                if ((land[word] & bit) != 0 && (visited[word] & bit) == 0) {
                    bottom = y;
                }
            }
            if (bottom != NO_FLOATING) {
                islandBottomY[col] = bottom;
                hasFloatingIslands = true;
            }
        }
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