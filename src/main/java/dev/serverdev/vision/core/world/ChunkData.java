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

    private final AtomicReferenceArray<SectionData> sectionData;
    private final java.util.concurrent.locks.ReentrantReadWriteLock sectionLock =
            new java.util.concurrent.locks.ReentrantReadWriteLock();
    private volatile int[] surfaceY;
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
     */
    private static int[] computeSurface(BaseChunk[] sections, int minSectionY, BlockClassifier classifier,
                                        boolean[] openWater) {
        int[] surface = new int[256];
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int col = (z << 4) | x;
                int found = minSectionY * 16 - 1;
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
}