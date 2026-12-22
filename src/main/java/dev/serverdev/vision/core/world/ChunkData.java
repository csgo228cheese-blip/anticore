package dev.serverdev.vision.core.world;

import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import dev.serverdev.vision.core.block.BlockClassifier;
import dev.serverdev.vision.core.block.BlockFlags;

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
    /** Position-aware transparency rule for this chunk (player builds); NONE fast path. */
    private volatile BlockTransparency placed;

    private final AtomicReferenceArray<SectionData> sectionData;
    private final java.util.concurrent.locks.ReentrantReadWriteLock sectionLock =
            new java.util.concurrent.locks.ReentrantReadWriteLock();
    private volatile int[] surfaceY;
    /**
     * Highest grass block per column within a near-surface depth below the
     * highest landscape block, or {@code minY - 1} when the column has none.
     * A secondary ground-surface anchor; {@link #surfaceY} remains the primary
     * landscape surface.
     */
    private volatile int[] grassSurfaceY = new int[256];
    private static final int GRASS_SURFACE_SCAN_DEPTH = 64;
    /**
     * Open exterior gaps under elevated landscape masses, stored as up to
     * {@link #MAX_OPEN_GAPS} (bottom, top) exclusive y-intervals per column.
     * A cell is preserved when bottom < y < top.
     */
    private volatile int[] openGapBottom = new int[256 * MAX_OPEN_GAPS];
    private volatile int[] openGapTop = new int[256 * MAX_OPEN_GAPS];
    private volatile byte[] openGapCount = new byte[256];
    private volatile boolean hasFloatingIslands;
    /** 1x1 landscape support columns touching an open gap (removed from the client view). */
    private volatile long[] floatingPillarBits;
    private volatile boolean hasFloatingPillars;
    private static final int MAX_OPEN_GAPS = 4;
    /** Minimum solid thickness above a gap for the mass to count as terrain, not a thin platform. */
    private static final int MIN_FLOATING_DEPTH = 3;
    private static final int MIN_GAP_HEIGHT = 6;
    private static final int MAX_GAP_RAY = 80;
    /** World that owns this column; attached by WorldData.putChunk before masking. */
    private volatile WorldData worldData;
    private volatile boolean hasFloatingCandidates;
    /** A block edit invalidated the open-gap classification. */
    private volatile boolean localFloatingDirty;
    private volatile boolean[] openWater = new boolean[256];
    private volatile boolean hasOpenWater;
    private volatile int maxSurfaceY;
    private volatile int minSurfaceY;
    private volatile long version;

    public ChunkData(int chunkX, int chunkZ, int minSectionY, int sectionCount, BaseChunk[] sections,
                     BlockClassifier classifier, int defaultFillStateId) {
        this(chunkX, chunkZ, minSectionY, sectionCount, sections, classifier, defaultFillStateId,
                BlockTransparency.NONE);
    }

    public ChunkData(int chunkX, int chunkZ, int minSectionY, int sectionCount, BaseChunk[] sections,
                     BlockClassifier classifier, int defaultFillStateId, BlockTransparency placed) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.minSectionY = minSectionY;
        this.sectionCount = sectionCount;
        this.sections = sections;
        this.classifier = classifier;
        this.defaultFillStateId = defaultFillStateId;
        this.placed = placed == null ? BlockTransparency.NONE : placed;
        this.sectionData = new AtomicReferenceArray<>(sectionCount);
        int[] grass = new int[256];
        this.surfaceY = computeSurface(sections, minSectionY, classifier, openWater, grass,
                this.placed, chunkX, chunkZ);
        this.grassSurfaceY = grass;
        this.hasFloatingCandidates = hasFloatingCandidate();
        this.hasOpenWater = anyOpenWater(openWater);
        recomputeSurfaceBounds();
        this.version = 1;
    }

    /**
     * Flags of one cell with the position-aware transparency rule applied.
     * A player-built (or otherwise position-transparent) block behaves like
     * water for rays and never defines the landscape surface.
     */
    private int flagsAt(int lx, int worldY, int lz, int stateId) {
        return flagsAt(classifier, placed, chunkX << 4, chunkZ << 4, lx, worldY, lz, stateId);
    }

    private static int flagsAt(BlockClassifier classifier, BlockTransparency placed,
                               int originX, int originZ, int lx, int worldY, int lz, int stateId) {
        int flags = classifier.flags(stateId);
        if (placed != BlockTransparency.NONE && (flags & BlockFlags.AIR) == 0
                && placed.isTransparent(originX + lx, worldY, originZ + lz)) {
            return BlockClassifier.transparentFlags(flags);
        }
        return flags;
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
        return isPreservableFlags(classifier.flags(stateId));
    }

    /** Position-aware variant: player-built transparent blocks are never preserved. */
    public boolean isPreservableState(int lx, int worldY, int lz, int stateId) {
        return isPreservableFlags(flagsAt(lx, worldY, lz, stateId));
    }

    private static boolean isPreservableFlags(int flags) {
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

    /** Highest grass-block anchor in the column near the surface, or minY - 1. */
    public int grassSurfaceY(int localX, int localZ) {
        return grassSurfaceY[(localZ & 15) << 4 | (localX & 15)];
    }

    public boolean hasGrassSurface(int localX, int localZ) {
        return grassSurfaceY[((localZ & 15) << 4) | (localX & 15)] >= minSectionY * 16;
    }

    private static boolean isGrassProtected(int surface, int grass, int minY, int worldY, int layers) {
        if (grass < minY) {
            return false;
        }
        return worldY > grass - layers && worldY <= grass + 1;
    }

    /** True for the grass block itself and the near-surface band around it. */
    public boolean isGrassProtected(int localX, int worldY, int localZ, int layers) {
        int col = ((localZ & 15) << 4) | (localX & 15);
        return isGrassProtected(surfaceY[col], grassSurfaceY[col], minSectionY * 16, worldY, layers);
    }

    /** True when the section [baseY, baseY+15] contains a grass-protected cell. */
    public boolean sectionTouchesGrassBand(int baseY, int layers) {
        int minY = minSectionY * 16;
        int low = baseY;
        int high = baseY + 15;
        for (int col = 0; col < 256; col++) {
            int grass = grassSurfaceY[col];
            if (grass >= minY && grass + 1 >= low && grass - layers + 1 <= high) {
                return true;
            }
        }
        return false;
    }

    public int maxSurfaceY() {
        return maxSurfaceY;
    }

    public int minSurfaceY() {
        return minSurfaceY;
    }

    public boolean isProtected(int localX, int worldY, int localZ, int surfaceLayers) {
        int col = ((localZ & 15) << 4) | (localX & 15);
        int minY = minSectionY * 16;
        int surface = surfaceY[col];
        return worldY > surface - surfaceLayers
                || isGrassProtected(surface, grassSurfaceY[col], minY, worldY, surfaceLayers);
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
        int col = ((localZ & 15) << 4) | (localX & 15);
        int count = openGapCount[col] & 0xFF;
        if (count == 0) {
            return false;
        }
        int[] bottoms = openGapBottom;
        int[] tops = openGapTop;
        int base = col * MAX_OPEN_GAPS;
        for (int i = 0; i < count && i < MAX_OPEN_GAPS; i++) {
            if (worldY > bottoms[base + i] && worldY < tops[base + i]) {
                return true;
            }
        }
        return false;
    }

    /** True for a 1x1 landscape pillar exposed inside an open floating gap. */
    public boolean isFloatingPillar(int localX, int worldY, int localZ) {
        long[] bits = floatingPillarBits;
        if (!hasFloatingPillars || bits == null) {
            return false;
        }
        int si = (worldY >> 4) - minSectionY;
        if (si < 0 || si >= sectionCount) {
            return false;
        }
        int idx = (((localZ & 15) << 4) | (localX & 15)) | ((worldY & 15) << 8);
        int word = si * 64 + (idx >>> 6);
        return word < bits.length && (bits[word] & (1L << (idx & 63))) != 0L;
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
                data = SectionData.buildFromBaseChunk(index, sections[index], classifier, defaultFillStateId,
                        placed, chunkX << 4, (minSectionY + index) << 4, chunkZ << 4);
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
            int col = (lz << 4) | lx;
            int old = surfaceY[col];
            // A placement event may have added the first transparency rule for
            // this chunk before its block-change packet arrives.
            BlockTransparency currentPlaced = worldData == null ? placed
                    : worldData.transparencyForChunk(chunkX, chunkZ);
            boolean transparencyChanged = currentPlaced != placed;
            if (transparencyChanged) {
                placed = currentPlaced;
                for (int i = 0; i < sectionCount; i++) {
                    sectionData.set(i, null);
                }
            } else {
                sectionData.set(idx, null);
            }
            int oldRawFlags = classifier.flags(oldState);
            int newFlags = flagsAt(lx, worldY, lz, stateId);
            if (BlockFlags.isLandscape(oldRawFlags) != BlockFlags.isLandscape(newFlags)) {
                localFloatingDirty = true;
            }
            if (transparencyChanged || placed != BlockTransparency.NONE) {
                recomputeColumn(lx, lz);
                recomputeSurfaceBounds();
                version++;
                return new BlockUpdate(oldState, stateId, old, surfaceY[col]);
            }
            int oldFlags = oldRawFlags;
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
            int oldGrass = grassSurfaceY[col];
            int updatedGrass = oldGrass;
            int minScanY = Math.max(minSectionY * 16, updated - GRASS_SURFACE_SCAN_DEPTH);
            if ((newFlags & BlockFlags.GRASS) != 0) {
                if (worldY > updatedGrass && worldY >= minScanY) {
                    updatedGrass = worldY;
                }
            } else if ((oldFlags & BlockFlags.GRASS) != 0 && worldY == oldGrass) {
                updatedGrass = scanDownForGrass(idx, lx, lz, oldGrass - 1,
                        Math.max(minSectionY * 16, updated - GRASS_SURFACE_SCAN_DEPTH));
            }
            if (updatedGrass != oldGrass) {
                int[] copy = grassSurfaceY.clone();
                copy[col] = updatedGrass;
                grassSurfaceY = copy;
            }
            version++;
            return new BlockUpdate(oldState, stateId, old, updated);
        } finally {
            sectionLock.writeLock().unlock();
        }
    }

    /** Recomputes surface, grass anchor and open-water policy of one column. */
    private void recomputeColumn(int lx, int lz) {
        int col = (lz << 4) | lx;
        int[] nextSurface = surfaceY.clone();
        int[] nextGrass = grassSurfaceY.clone();
        boolean[] nextWater = openWater.clone();
        scanColumn(sections, minSectionY, classifier, placed, chunkX, chunkZ, lx, lz,
                nextSurface, nextGrass, nextWater, col);
        surfaceY = nextSurface;
        grassSurfaceY = nextGrass;
        openWater = nextWater;
        hasOpenWater = anyOpenWater(nextWater);
    }

    private int scanDownForGrass(int fromSection, int lx, int lz, int startY, int minScanY) {
        int idx = fromSection;
        int y = Math.min(startY, maxSurfaceY);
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
            if (section != null && !section.isEmpty()) {
                while (y >= base && y >= minScanY) {
                    if ((flagsAt(lx, y, lz, section.getBlockId(lx, y & 15, lz)) & BlockFlags.GRASS) != 0) {
                        return y;
                    }
                    y--;
                }
            } else {
                y = base - 1;
            }
            if (y < minScanY) {
                break;
            }
            idx--;
            if (idx >= 0) {
                y = (minSectionY + idx) * 16 + 15;
            }
        }
        return minSectionY * 16 - 1;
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
                int flags = flagsAt(lx, y, lz, section.getBlockId(lx, y & 15, lz));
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
            boolean[] next = openWater.clone();
            next[col] = open;
            openWater = next;
            hasOpenWater = anyOpenWater(next);
        }
    }

    private void recomputeOpenWater(int lx, int lz, int surface) {
        int col = (lz << 4) | lx;
        boolean[] next = openWater.clone();
        next[col] = scanOpenWater(lx, lz, surface, sections, minSectionY);
        openWater = next;
        hasOpenWater = anyOpenWater(next);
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
                int flags = flagsAt(lx, y, lz, section.getBlockId(lx, y & 15, lz));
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
     * <p>Open gaps below elevated landscape masses are classified separately
     * by {@link #recomputeFloatingLayers(WorldData)}; this pass only finds the
     * highest landscape block of every column.</p>
     */
    private static int[] computeSurface(BaseChunk[] sections, int minSectionY, BlockClassifier classifier,
                                        boolean[] openWater, int[] grassSurface,
                                        BlockTransparency placed, int chunkX, int chunkZ) {
        int[] surface = new int[256];
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                scanColumn(sections, minSectionY, classifier, placed, chunkX, chunkZ, x, z,
                        surface, grassSurface, openWater, (z << 4) | x);
            }
        }
        return surface;
    }

    /** Scans one column from the top for landscape surface, grass anchor and open water. */
    private static void scanColumn(BaseChunk[] sections, int minSectionY, BlockClassifier classifier,
                                   BlockTransparency placed, int chunkX, int chunkZ, int lx, int lz,
                                   int[] surface, int[] grassSurface, boolean[] openWater, int col) {
        int minY = minSectionY * 16;
        int found = minY - 1;
        int grassFound = minY - 1;
        boolean water = false;
        outer:
        for (int idx = sections.length - 1; idx >= 0; idx--) {
            BaseChunk section = sections[idx];
            if (section == null || section.isEmpty()) {
                continue;
            }
            int base = (minSectionY + idx) * 16;
            for (int y = 15; y >= 0; y--) {
                int worldY = base + y;
                int flags = flagsAt(classifier, placed, chunkX << 4, chunkZ << 4,
                        lx, worldY, lz, section.getBlockId(lx, y, lz));
                if ((flags & BlockFlags.TREE) != 0) {
                    continue;
                }
                if (found == minY - 1) {
                    if ((flags & BlockFlags.LANDSCAPE) != 0) {
                        found = worldY;
                    } else if ((flags & BlockFlags.WATER) != 0) {
                        water = true;
                    }
                }
                if (grassFound == minY - 1 && (flags & BlockFlags.GRASS) != 0) {
                    grassFound = worldY;
                }
                if (found != minY - 1) {
                    if (grassFound != minY - 1
                            || worldY <= found - GRASS_SURFACE_SCAN_DEPTH) {
                        break outer;
                    }
                }
            }
        }
        surface[col] = found;
        grassSurface[col] = grassFound;
        openWater[col] = water;
    }

    /**
     * Cheap pre-check: a column whose landscape has an air/water gap under a
     * raised run might contain a floating island, overhang or cave. The full
     * scan then decides which gaps are open to the exterior.
     */
    private boolean hasFloatingCandidate() {
        final int scanDepth = 128;
        final int gapProbe = 8;
        int minY = minSectionY * 16;
        BlockTransparency currentPlaced = placed;
        for (int col = 0; col < 256; col++) {
            int x = col & 15;
            int z = col >>> 4;
            int top = surfaceY[col];
            if (top < minY) {
                continue;
            }
            int airRun = 0;
            for (int y = top, depth = 0; y >= minY && depth < scanDepth; y--, depth++) {
                if (isLandscapeAt(x, y, z, currentPlaced)) {
                    airRun = 0;
                } else if (++airRun >= gapProbe) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isLandscapeAt(int lx, int worldY, int lz, BlockTransparency currentPlaced) {
        int idx = (worldY >> 4) - minSectionY;
        if (idx < 0 || idx >= sectionCount) {
            return false;
        }
        BaseChunk section = sections[idx];
        if (section == null || section.isEmpty()) {
            return false;
        }
        int flags = flagsAt(classifier, currentPlaced, chunkX << 4, chunkZ << 4,
                lx, worldY, lz, section.getBlockId(lx & 15, worldY & 15, lz & 15));
        return (flags & BlockFlags.LANDSCAPE) != 0;
    }

    /**
     * Recomputes open exterior gaps beneath elevated landscape masses.
     *
     * <p>Each column is scanned from its highest landscape block downward.
     * Every non-landscape run below a landscape run at least
     * {@link #MIN_FLOATING_DEPTH} blocks thick is tested horizontally at the
     * top of the gap: if at least two cardinal rays pass through non-landscape
     * cells to a column whose terrain surface is below the ray, the gap is
     * open to the exterior (a floating island / overhang over normal ground or
     * water) and stays real. Cave gaps are enclosed by solid terrain, internal
     * island cavities are enclosed by the island, and thin plank/slab
     * platforms are rejected by the thickness check, so all of those remain
     * hidden. This no longer depends on whether the mass happens to touch
     * terrain in a neighbouring chunk.</p>
     *
     * @return true when the preserved gap intervals changed
     */
    public synchronized boolean recomputeFloatingLayers(WorldData world) {
        this.worldData = world;
        boolean dirty = localFloatingDirty;
        localFloatingDirty = false;
        if (!dirty && !hasFloatingCandidates) {
            return false;
        }
        int minY = minSectionY * 16;
        sectionLock.readLock().lock();
        try {
            boolean candidate = hasFloatingCandidate();
            hasFloatingCandidates = candidate;
            if (!candidate || world == null) {
                boolean changed = hasFloatingIslands || hasFloatingPillars;
                if (changed) {
                    openGapBottom = new int[256 * MAX_OPEN_GAPS];
                    openGapTop = new int[256 * MAX_OPEN_GAPS];
                    openGapCount = new byte[256];
                    floatingPillarBits = null;
                    hasFloatingIslands = false;
                    hasFloatingPillars = false;
                    version++;
                }
                return changed;
            }
            int[] bottoms = new int[256 * MAX_OPEN_GAPS];
            int[] tops = new int[256 * MAX_OPEN_GAPS];
            byte[] counts = new byte[256];
            boolean[] topToFloor = new boolean[256];
            for (int col = 0; col < 256; col++) {
                int x = col & 15;
                int z = col >>> 4;
                int y = surfaceY[col];
                if (y < minY) {
                    continue;
                }
                int found = 0;
                boolean firstRun = true;
                while (y >= minY) {
                    while (y >= minY && !isLandscapeRaw(x, y, z)) {
                        y--;
                    }
                    if (y < minY) {
                        break;
                    }
                    int runTop = y;
                    while (y >= minY && isLandscapeRaw(x, y, z)) {
                        y--;
                    }
                    int runBottom = y + 1;
                    int thickness = runTop - runBottom + 1;
                    if (firstRun) {
                        topToFloor[col] = y < minY;
                        firstRun = false;
                    }
                    if (y < minY) {
                        break;
                    }
                    int gapHigh = y;
                    while (y >= minY && !isLandscapeRaw(x, y, z)) {
                        y--;
                    }
                    int gapFloor = y;
                    int gapHeight = gapHigh - gapFloor;
                    if (gapHeight >= MIN_GAP_HEIGHT && thickness >= MIN_FLOATING_DEPTH
                            && found < MAX_OPEN_GAPS && isOpenGap(world, x, z, gapFloor, gapHigh)) {
                        int slot = col * MAX_OPEN_GAPS + found;
                        bottoms[slot] = gapFloor;
                        tops[slot] = runBottom;
                        found++;
                    }
                }
                counts[col] = (byte) found;
            }
            boolean newHas = false;
            for (int col = 0; col < 256; col++) {
                if (counts[col] != 0) {
                    newHas = true;
                    break;
                }
            }
            // Find 1x1 landscape pillars that rise from the floor through an
            // otherwise open gap (a thin support left under a generated
            // floating island). Only columns whose top run reaches the floor
            // are considered, so hanging island tips are untouched.
            long[] pillarBits = null;
            boolean newHasPillars = false;
            if (newHas) {
                int words = sectionCount * 64;
                for (int col = 0; col < 256; col++) {
                    if (!topToFloor[col]) {
                        continue;
                    }
                    int x = col & 15;
                    int z = col >>> 4;
                    if (x == 0 || x == 15 || z == 0 || z == 15) {
                        continue;
                    }
                    int top = surfaceY[col];
                    for (int y = top; y >= minY; y--) {
                        if (!isLandscapeRaw(x, y, z)) {
                            continue;
                        }
                        if (isLandscapeRaw(x - 1, y, z) || isLandscapeRaw(x + 1, y, z)
                                || isLandscapeRaw(x, y, z - 1) || isLandscapeRaw(x, y, z + 1)) {
                            continue;
                        }
                        int gapNeighbours = 0;
                        if (hasOpenGap(counts, bottoms, tops, col - 1, y)) {
                            gapNeighbours++;
                        }
                        if (hasOpenGap(counts, bottoms, tops, col + 1, y)) {
                            gapNeighbours++;
                        }
                        if (hasOpenGap(counts, bottoms, tops, col - 16, y)) {
                            gapNeighbours++;
                        }
                        if (hasOpenGap(counts, bottoms, tops, col + 16, y)) {
                            gapNeighbours++;
                        }
                        if (gapNeighbours < 2) {
                            continue;
                        }
                        if (pillarBits == null) {
                            pillarBits = new long[words];
                        }
                        int si = (y >> 4) - minSectionY;
                        int idx = (((z & 15) << 4) | x) | ((y & 15) << 8);
                        pillarBits[(si << 6) + (idx >>> 6)] |= 1L << (idx & 63);
                        newHasPillars = true;
                    }
                }
            }
            boolean changed = newHas != hasFloatingIslands || newHasPillars != hasFloatingPillars;
            if (!changed) {
                int[] oldBottoms = openGapBottom;
                int[] oldTops = openGapTop;
                byte[] oldCounts = openGapCount;
                for (int i = 0; i < oldBottoms.length; i++) {
                    if (oldBottoms[i] != bottoms[i] || oldTops[i] != tops[i]) {
                        changed = true;
                        break;
                    }
                }
                if (!changed) {
                    for (int i = 0; i < oldCounts.length; i++) {
                        if (oldCounts[i] != counts[i]) {
                            changed = true;
                            break;
                        }
                    }
                }
                if (!changed) {
                    long[] oldPillars = floatingPillarBits;
                    if (newHasPillars) {
                        changed = oldPillars == null || !java.util.Arrays.equals(oldPillars, pillarBits);
                    } else {
                        changed = oldPillars != null;
                    }
                }
            }
            if (changed) {
                openGapBottom = bottoms;
                openGapTop = tops;
                openGapCount = counts;
                floatingPillarBits = pillarBits;
                hasFloatingIslands = newHas;
                hasFloatingPillars = newHasPillars;
                version++;
            }
            return changed;
        } finally {
            sectionLock.readLock().unlock();
        }
    }

    private static boolean hasOpenGap(byte[] counts, int[] bottoms, int[] tops, int col, int y) {
        int count = counts[col] & 0xFF;
        int base = col * MAX_OPEN_GAPS;
        for (int i = 0; i < count && i < MAX_OPEN_GAPS; i++) {
            if (y > bottoms[base + i] && y < tops[base + i]) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when the gap is open to the exterior at some height inside it.
     * Testing only the topmost gap cell missed natural arches/overhangs whose
     * roof curves down to solid rock at the edge; the middle/lower part of the
     * opening is still open to the sky. Enclosed cave gaps fail at every
     * sampled height.
     */
    private boolean isOpenGap(WorldData world, int localX, int localZ, int gapFloor, int gapHigh) {
        int low = gapFloor + 1;
        if (low > gapHigh) {
            return false;
        }
        int mid = low + ((gapHigh - low) >> 1);
        if (isOpenAt(world, localX, localZ, gapHigh)) {
            return true;
        }
        if (mid != gapHigh && isOpenAt(world, localX, localZ, mid)) {
            return true;
        }
        return low != mid && low != gapHigh && isOpenAt(world, localX, localZ, low);
    }

    private boolean isOpenAt(WorldData world, int localX, int localZ, int gapY) {
        int open = 0;
        int startX = (chunkX << 4) + localX;
        int startZ = (chunkZ << 4) + localZ;
        if (rayReachesExterior(world, startX, startZ, gapY, 1, 0)) {
            open++;
        }
        if (open < 2 && rayReachesExterior(world, startX, startZ, gapY, -1, 0)) {
            open++;
        }
        if (open < 2 && rayReachesExterior(world, startX, startZ, gapY, 0, 1)) {
            open++;
        }
        if (open < 2 && rayReachesExterior(world, startX, startZ, gapY, 0, -1)) {
            open++;
        }
        return open >= 2;
    }

    private boolean rayReachesExterior(WorldData world, int startX, int startZ, int y, int dx, int dz) {
        int wx = startX;
        int wz = startZ;
        for (int step = 0; step < MAX_GAP_RAY; step++) {
            wx += dx;
            wz += dz;
            int cx = wx >> 4;
            int cz = wz >> 4;
            ChunkData chunk = (cx == chunkX && cz == chunkZ) ? this : world.chunk(cx, cz);
            if (chunk == null) {
                // Unloaded chunks at the view edge are skipped, not treated as
                // walls: an island there must not be filled just because the
                // loaded view ends a few blocks away.
                continue;
            }
            int lx = wx & 15;
            int lz = wz & 15;
            if (chunk.surfaceY(lx, lz) < y) {
                return true;
            }
            if (chunk == this ? isLandscapeRaw(lx, y, lz) : chunk.isLocalLandscapeCell(lx, y, lz)) {
                return false;
            }
            // Grass is a strong ground anchor: a column with grass below the
            // ray is outside terrain even when a higher roof/overhang/structure
            // raised surfaceY. This keeps natural arches and overhangs above
            // ordinary grass ground open without replacing surfaceY.
            int grass = chunk.grassSurfaceY(lx, lz);
            if (grass >= chunk.minSectionY() * 16 && grass < y) {
                return true;
            }
        }
        return false;
    }

    private boolean isLocalLandscapeCell(int lx, int worldY, int lz) {
        sectionLock.readLock().lock();
        try {
            return isLandscapeRaw(lx, worldY, lz);
        } finally {
            sectionLock.readLock().unlock();
        }
    }

    private boolean isLandscapeRaw(int lx, int worldY, int lz) {
        int si = (worldY >> 4) - minSectionY;
        if (si < 0 || si >= sectionCount) {
            return false;
        }
        BaseChunk section = sections[si];
        if (section == null || section.isEmpty()) {
            return false;
        }
        return (flagsAt(lx & 15, worldY, lz & 15, section.getBlockId(lx & 15, worldY & 15, lz & 15))
                & BlockFlags.LANDSCAPE) != 0;
    }
}
