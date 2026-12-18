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
        this.surfaceY = computeSurface(sections, minSectionY, classifier);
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

    /**
     * Applies a protocol block change to the cached original section and
     * invalidates every mask that depends on it.
     */
    public void applyBlockChange(int worldX, int worldY, int worldZ, int stateId) {
        int idx = sectionIndexForY(worldY);
        if (idx < 0 || idx >= sectionCount) {
            return;
        }
        sectionLock.writeLock().lock();
        try {
            BaseChunk section = sections[idx];
            if (section == null) {
                return;
            }
            int lx = worldX & 15;
            int ly = worldY & 15;
            int lz = worldZ & 15;
            section.set(lx, ly, lz, stateId);
            sectionData.set(idx, null);
            int col = (lz << 4) | lx;
            int old = surfaceY[col];
            int flags = classifier.flags(stateId);
            if (worldY > old) {
                if ((flags & BlockFlags.AIR) == 0) {
                    int[] copy = surfaceY.clone();
                    copy[col] = worldY;
                    surfaceY = copy;
                    if (worldY > maxSurfaceY) {
                        maxSurfaceY = worldY;
                    }
                }
            } else if (worldY == old && (flags & BlockFlags.AIR) != 0) {
                int[] copy = surfaceY.clone();
                copy[col] = scanDown(idx, lx, lz, old - 1);
                surfaceY = copy;
                recomputeSurfaceBounds();
            } else if ((flags & BlockFlags.AIR) == 0 && old < 0) {
                int[] copy = surfaceY.clone();
                copy[col] = worldY;
                surfaceY = copy;
                recomputeSurfaceBounds();
            }
            version++;
        } finally {
            sectionLock.writeLock().unlock();
        }
    }

    private int scanDown(int fromSection, int lx, int lz, int startY) {
        int y = startY;
        int idx = fromSection;
        while (idx >= 0 && y >= (minSectionY + idx) * 16) {
            BaseChunk section = sections[idx];
            if (section == null || section.isEmpty()) {
                idx--;
                y = (minSectionY + idx + 1) * 16 - 1;
                continue;
            }
            while (y >= (minSectionY + idx) * 16) {
                int flags = classifier.flags(section.getBlockId(lx, y & 15, lz));
                if ((flags & BlockFlags.AIR) == 0) {
                    return y;
                }
                y--;
            }
            idx--;
        }
        return minSectionY * 16 - 1;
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

    private static int[] computeSurface(BaseChunk[] sections, int minSectionY, BlockClassifier classifier) {
        int[] surface = new int[256];
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int col = (z << 4) | x;
                int found = minSectionY * 16 - 1;
                outer:
                for (int idx = sections.length - 1; idx >= 0; idx--) {
                    BaseChunk section = sections[idx];
                    if (section == null || section.isEmpty()) {
                        continue;
                    }
                    for (int y = 15; y >= 0; y--) {
                        int flags = classifier.flags(section.getBlockId(x, y, z));
                        if ((flags & BlockFlags.AIR) == 0) {
                            found = (minSectionY + idx) * 16 + y;
                            break outer;
                        }
                    }
                }
                surface[col] = found;
            }
        }
        return surface;
    }
}