package dev.serverdev.vision.core.visibility;

import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.ray.RayDirections;
import dev.serverdev.vision.core.ray.VoxelRaycaster;
import dev.serverdev.vision.core.world.ChunkData;
import dev.serverdev.vision.core.world.SectionData;
import dev.serverdev.vision.core.world.WorldData;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Computes which blocks below the protected surface layer are legitimately
 * visible from a player's eye.
 *
 * <p>Two mechanisms cooperate:</p>
 * <ol>
 *   <li>a small flood fill through non-occluding blocks around the eye, which
 *       guarantees that the player's own tunnel / mine is always real and
 *       walkable;</li>
 *   <li>a spherical ray fan up to {@code revealRadius}, which marks every
 *       surface hit by a line of sight (cave walls, tunnel openings, ...).</li>
 * </ol>
 */
public final class VisibilityEngine {
    private final VisibilitySettings settings;
    private final double[] directions;
    private volatile String lastTiming = "";

    public VisibilityEngine(VisibilitySettings settings) {
        this.settings = settings;
        this.directions = RayDirections.fibonacci(settings.rayCount());
    }

    public VisibilitySettings settings() {
        return settings;
    }

    /** Timing of the most recent compute, for diagnostics. */
    public String lastTiming() {
        return lastTiming;
    }

    public Map<Long, long[]> compute(WorldData world, double eyeX, double eyeY, double eyeZ, long deadlineNanos) {
        long t0 = System.nanoTime();
        Map<Long, long[]> masks = new HashMap<>(64);
        int eyeVx = (int) Math.floor(eyeX);
        int eyeVy = (int) Math.floor(eyeY);
        int eyeVz = (int) Math.floor(eyeZ);

        int eyeFlags = world.flags(eyeVx, eyeVy, eyeVz);
        mark(masks, eyeVx, eyeVy, eyeVz);
        if ((eyeFlags & BlockFlags.OCCLUDING) == 0) {
            nearFlood(world, masks, eyeX, eyeY, eyeZ, eyeVx, eyeVy, eyeVz);
        }
        long t1 = System.nanoTime();

        double[] dirs = directions;
        double radius = settings.revealRadius();
        int count = settings.rayCount();
        int backfillDepth = settings.backfillDepth();
        // Backfill voxels are collected separately and merged after dilation so that the
        // 1-voxel widening pass cannot grow the "3 blocks behind the wall" buffer further.
        Map<Long, long[]> backfill = backfillDepth > 0 ? new HashMap<>(32) : null;
        for (int i = 0; i < count; i++) {
            if ((i & 63) == 0 && deadlineNanos != 0L && System.nanoTime() > deadlineNanos) {
                break;
            }
            double dx = dirs[i * 3];
            double dy = dirs[i * 3 + 1];
            double dz = dirs[i * 3 + 2];
            if (backfill == null) {
                VoxelRaycaster.trace(world, eyeX, eyeY, eyeZ, dx, dy, dz, radius, (x, y, z, flags) -> {
                    // Every voxel the ray passes through is part of the visible
                    // volume: air/media must stay real, otherwise a tunnel would
                    // end in a wall a few blocks away from the player.
                    mark(masks, x, y, z);
                    return true;
                });
            } else {
                boolean[] hit = new boolean[1];
                int[] remaining = {backfillDepth};
                VoxelRaycaster.traceVoxels(world, eyeX, eyeY, eyeZ, dx, dy, dz, radius, (x, y, z, flags) -> {
                    if (!hit[0]) {
                        mark(masks, x, y, z);
                        if ((flags & BlockFlags.OCCLUDING) != 0) {
                            hit[0] = true;
                            if (remaining[0] <= 0) {
                                return false;
                            }
                        }
                        return true;
                    }
                    // Mining safety buffer: keep the next `backfillDepth` voxels along
                    // this ray real so digging into a visible wall reveals real terrain
                    // instead of the replacer material.
                    mark(backfill, x, y, z);
                    return --remaining[0] > 0;
                });
            }
        }
        long t2 = System.nanoTime();
        dilateVisibleVolume(world, masks, eyeX, eyeY, eyeZ, radius, deadlineNanos);
        if (backfill != null) {
            for (Map.Entry<Long, long[]> entry : backfill.entrySet()) {
                long[] extra = entry.getValue();
                long[] existing = masks.get(entry.getKey());
                if (existing == null) {
                    masks.put(entry.getKey(), extra);
                } else {
                    for (int w = 0; w < 64; w++) {
                        existing[w] |= extra[w];
                    }
                }
            }
        }
        long t3 = System.nanoTime();
        lastTiming = String.format("near=%.2fms rays=%.2fms dilate=%.2fms sections=%d",
                (t1 - t0) / 1e6, (t2 - t1) / 1e6, (t3 - t2) / 1e6, masks.size());
        return masks;
    }

    /**
     * Rays are infinitely thin while the player sees a volume. One dilation
     * pass turns the sampled air paths into the full tunnel/cave cross-section
     * and exposes the adjacent wall faces, without revealing anything behind
     * those faces.
     */
    private void dilateVisibleVolume(WorldData world, Map<Long, long[]> masks,
                                     double eyeX, double eyeY, double eyeZ, double radius,
                                     long deadlineNanos) {
        double dilateRadius = Math.min(radius, settings.dilationRadius());
        double limit = (dilateRadius + 1.5) * (dilateRadius + 1.5);
        Map<Long, long[]> snapshot = new HashMap<>(masks);
        int checked = 0;
        for (Map.Entry<Long, long[]> entry : snapshot.entrySet()) {
            if ((checked & 15) == 0 && deadlineNanos != 0L && System.nanoTime() > deadlineNanos) {
                return;
            }
            checked++;
            long key = entry.getKey();
            int cx = (int) (key >> 38);
            int cz = (int) ((key << 26) >> 38);
            int sy = (int) (key & 0xFFF) - 2048;
            long[] mask = entry.getValue();
            ChunkData chunk = world.chunk(cx, cz);
            if (chunk == null) {
                continue;
            }
            SectionData section = chunk.sectionForY(sy << 4);
            if (section == null) {
                continue;
            }
            for (int word = 0; word < 64; word++) {
                long bits = mask[word];
                while (bits != 0) {
                    int bit = Long.numberOfTrailingZeros(bits);
                    bits &= bits - 1;
                    int i = (word << 6) | bit;
                    if (section.isOccludingIndex(i)) {
                        continue;
                    }
                    int x = (cx << 4) | (i & 15);
                    int y = (sy << 4) | ((i >> 8) & 15);
                    int z = (cz << 4) | ((i >> 4) & 15);
                    double dx = x + 0.5 - eyeX;
                    double dy = y + 0.5 - eyeY;
                    double dz = z + 0.5 - eyeZ;
                    if (dx * dx + dy * dy + dz * dz > limit) {
                        continue;
                    }
                    mark(masks, x + 1, y, z);
                    mark(masks, x - 1, y, z);
                    mark(masks, x, y + 1, z);
                    mark(masks, x, y - 1, z);
                    mark(masks, x, y, z + 1);
                    mark(masks, x, y, z - 1);
                }
            }
        }
    }

    private void nearFlood(WorldData world, Map<Long, long[]> masks, double eyeX, double eyeY, double eyeZ,
                           int startX, int startY, int startZ) {
        double radius = settings.nearRadius();
        double radiusSq = (radius + 0.5) * (radius + 0.5);
        ArrayDeque<Long> queue = new ArrayDeque<>();
        Set<Long> visited = new HashSet<>();
        long startKey = voxelKey(startX, startY, startZ);
        visited.add(startKey);
        queue.add(startKey);
        int minY = world.minHeight();
        int maxY = world.maxHeight();
        while (!queue.isEmpty()) {
            long key = queue.poll();
            int x = (int) (key >> 38);
            int y = (int) (key & 0xFFF) - 2048;
            int z = (int) ((key << 26) >> 38);
            for (int face = 0; face < 6; face++) {
                int nx = x + (face == 0 ? 1 : face == 1 ? -1 : 0);
                int ny = y + (face == 2 ? 1 : face == 3 ? -1 : 0);
                int nz = z + (face == 4 ? 1 : face == 5 ? -1 : 0);
                if (ny < minY || ny >= maxY) {
                    continue;
                }
                double dx = nx + 0.5 - eyeX;
                double dy = ny + 0.5 - eyeY;
                double dz = nz + 0.5 - eyeZ;
                if (dx * dx + dy * dy + dz * dz > radiusSq) {
                    continue;
                }
                long nkey = voxelKey(nx, ny, nz);
                if (!visited.add(nkey)) {
                    continue;
                }
                int flags = world.flags(nx, ny, nz);
                if ((flags & BlockFlags.OCCLUDING) != 0) {
                    mark(masks, nx, ny, nz);
                } else {
                    mark(masks, nx, ny, nz);
                    queue.add(nkey);
                }
            }
        }
    }

    private static long voxelKey(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | ((y + 2048) & 0xFFF);
    }

    public static void mark(Map<Long, long[]> masks, int x, int y, int z) {
        long key = PlayerVisibility.sectionKey(x >> 4, z >> 4, y >> 4);
        long[] mask = masks.get(key);
        if (mask == null) {
            mask = new long[64];
            masks.put(key, mask);
        }
        int i = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        mask[i >>> 6] |= 1L << (i & 63);
    }

    /**
     * True when nothing occluding lies between the two points.
     */
    public boolean hasLineOfSight(WorldData world, double sx, double sy, double sz,
                                  double tx, double ty, double tz) {
        double dx = tx - sx;
        double dy = ty - sy;
        double dz = tz - sz;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (dist < 0.001) {
            return true;
        }
        int targetX = (int) Math.floor(tx);
        int targetY = (int) Math.floor(ty);
        int targetZ = (int) Math.floor(tz);
        boolean[] blocked = {false};
        VoxelRaycaster.trace(world, sx, sy, sz, dx, dy, dz, dist, (x, y, z, flags) -> {
            if (x == targetX && y == targetY && z == targetZ) {
                return false;
            }
            if ((flags & BlockFlags.OCCLUDING) != 0) {
                blocked[0] = true;
                return false;
            }
            return true;
        });
        return !blocked[0];
    }
}

