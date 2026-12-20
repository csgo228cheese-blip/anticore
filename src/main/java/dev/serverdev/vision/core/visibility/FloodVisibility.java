package dev.serverdev.vision.core.visibility;

import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.util.Long2ObjectMap;
import dev.serverdev.vision.core.util.LongArrayDeque;
import dev.serverdev.vision.core.util.LongHashSet;
import dev.serverdev.vision.core.world.ChunkData;
import dev.serverdev.vision.core.world.SectionData;
import dev.serverdev.vision.core.world.WorldData;

import java.util.HashMap;
import java.util.Map;

/**
 * Computes the volume that is actually connected to the player's eye.
 *
 * <p>A flood fill walks through non-occluding blocks inside a sphere of
 * {@code revealRadius}; every visited voxel and every occluding boundary voxel
 * is marked. This produces a smooth cave/tunnel volume instead of a ray-fan
 * "explosion", and - unlike a solid sphere - it never reveals caves or water
 * that are separated from the player by solid rock.</p>
 *
 * <p>Only blocks at or below the landscape surface are stored in the mask.
 * Everything above the surface is already protected by the surface band (and
 * cannot hide a cave), so storing open sky would only cause pointless chunk
 * resends. Section masks are read through a local chunk/section cache so the
 * flood does not pay the generic world lookup cost per neighbour.</p>
 */
public final class FloodVisibility {
    private static final int MAX_VISITED = 200_000;

    private FloodVisibility() {
    }

    public static Map<Long, long[]> compute(WorldData world, double eyeX, double eyeY, double eyeZ,
                                            double radius, long deadlineNanos) {
        View view = new View(world);
        Long2ObjectMap<long[]> masks = new Long2ObjectMap<>(64);
        double radiusSq = radius * radius;
        int startX = (int) Math.floor(eyeX);
        int startY = (int) Math.floor(eyeY);
        int startZ = (int) Math.floor(eyeZ);
        int minY = world.minHeight();
        int maxY = world.maxHeight() - 1;

        LongArrayDeque queue = new LongArrayDeque(32768);
        LongHashSet visited = new LongHashSet(65536);
        long startKey = key(startX, startY, startZ);
        visited.add(startKey);
        queue.addLast(startKey);
        mark(view, masks, startX, startY, startZ);
        int visitedCount = 0;
        int polled = 0;
        while (!queue.isEmpty()) {
            long packed = queue.pollFirst();
            int x = (int) (packed >> 38);
            int y = (int) (packed & 0xFFF) - 2048;
            int z = (int) ((packed << 26) >> 38);
            if ((++polled & 4095) == 0 && deadlineNanos != 0L && System.nanoTime() > deadlineNanos) {
                break;
            }
            // Six neighbours, inlined for the hot path.
            if (tryNeighbour(view, masks, visited, queue, x + 1, y, z, y, eyeX, eyeY, eyeZ, radiusSq, minY, maxY)) {
                visitedCount++;
            }
            if (tryNeighbour(view, masks, visited, queue, x - 1, y, z, y, eyeX, eyeY, eyeZ, radiusSq, minY, maxY)) {
                visitedCount++;
            }
            if (tryNeighbour(view, masks, visited, queue, x, y + 1, z, y, eyeX, eyeY, eyeZ, radiusSq, minY, maxY)) {
                visitedCount++;
            }
            if (tryNeighbour(view, masks, visited, queue, x, y - 1, z, y, eyeX, eyeY, eyeZ, radiusSq, minY, maxY)) {
                visitedCount++;
            }
            if (tryNeighbour(view, masks, visited, queue, x, y, z + 1, y, eyeX, eyeY, eyeZ, radiusSq, minY, maxY)) {
                visitedCount++;
            }
            if (tryNeighbour(view, masks, visited, queue, x, y, z - 1, y, eyeX, eyeY, eyeZ, radiusSq, minY, maxY)) {
                visitedCount++;
            }
            if (visitedCount >= MAX_VISITED) {
                break;
            }
        }
        Map<Long, long[]> result = new HashMap<>(masks.size());
        masks.forEach((sectionKey, mask) -> result.put(sectionKey, mask));
        return result;
    }

    private static boolean tryNeighbour(View view, Long2ObjectMap<long[]> masks, LongHashSet visited,
                                        LongArrayDeque queue, int x, int y, int z, int fromY,
                                        double eyeX, double eyeY, double eyeZ, double radiusSq,
                                        int minY, int maxY) {
        if (y < minY || y > maxY) {
            return false;
        }
        double dx = x + 0.5 - eyeX;
        double dy = y + 0.5 - eyeY;
        double dz = z + 0.5 - eyeZ;
        if (dx * dx + dy * dy + dz * dz > radiusSq) {
            return false;
        }
        long packed = key(x, y, z);
        if (!visited.add(packed)) {
            return false;
        }
        ChunkData chunk = view.chunk(x >> 4, z >> 4);
        if (chunk == null) {
            return false;
        }
        // Open sky above the chunk's highest landscape block contains nothing
        // to reveal. Allow descending from a high eye, but once inside the
        // terrain-height band do not climb back into open sky. Open shafts and
        // ravines still flood up to the local terrain top, revealing their walls.
        int top = chunk.maxSurfaceY() + 1;
        if (y > top && y >= fromY) {
            return false;
        }
        mark(view, chunk, masks, x, y, z);
        SectionData section = view.section(chunk, y >> 4);
        if (section == null) {
            queue.addLast(packed);
            return true;
        }
        int idx = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        if (!section.isOccludingIndex(idx)) {
            queue.addLast(packed);
            return true;
        }
        return false;
    }

    private static void mark(View view, Long2ObjectMap<long[]> masks, int x, int y, int z) {
        ChunkData chunk = view.chunk(x >> 4, z >> 4);
        if (chunk != null) {
            mark(view, chunk, masks, x, y, z);
        }
    }

    private static void mark(View view, ChunkData chunk, Long2ObjectMap<long[]> masks, int x, int y, int z) {
        if (y > chunk.maxSurfaceY()) {
            return;
        }
        if (y > chunk.minSurfaceY() && y > chunk.surfaceY(x & 15, z & 15)) {
            return;
        }
        long sectionKey = PlayerVisibility.sectionKey(x >> 4, z >> 4, y >> 4);
        long[] mask = masks.get(sectionKey);
        if (mask == null) {
            mask = new long[64];
            masks.put(sectionKey, mask);
        }
        int i = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        mask[i >>> 6] |= 1L << (i & 63);
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | ((y + 2048) & 0xFFF);
    }

    /** Per-compute cache of the handful of chunks/sections touched by a 24-block flood. */
    private static final class View {
        private final WorldData world;
        private final Long2ObjectMap<ChunkData> chunks = new Long2ObjectMap<>(32);
        private final Long2ObjectMap<SectionData> sections = new Long2ObjectMap<>(128);
        private final LongHashSet knownChunks = new LongHashSet(32);
        private final LongHashSet knownSections = new LongHashSet(128);

        View(WorldData world) {
            this.world = world;
        }

        ChunkData chunk(int cx, int cz) {
            long key = WorldData.chunkKey(cx, cz);
            if (knownChunks.add(key)) {
                ChunkData chunk = world.chunk(cx, cz);
                if (chunk != null) {
                    chunks.put(key, chunk);
                }
                return chunk;
            }
            return chunks.get(key);
        }

        SectionData section(ChunkData chunk, int sectionY) {
            long key = PlayerVisibility.sectionKey(chunk.chunkX(), chunk.chunkZ(), sectionY);
            if (knownSections.add(key)) {
                SectionData section = chunk.sectionForY(sectionY << 4);
                if (section != null) {
                    sections.put(key, section);
                }
                return section;
            }
            return sections.get(key);
        }
    }
}
