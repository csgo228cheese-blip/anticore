package dev.serverdev.vision.core.visibility;

import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.ray.RayDirections;
import dev.serverdev.vision.core.ray.VoxelRaycaster;
import dev.serverdev.vision.core.world.VoxelWorld;
import dev.serverdev.vision.core.world.WorldData;

import java.util.Map;

/**
 * Computes which blocks around a player are legitimately visible.
 *
 * <p>The revealed volume is the set of cells with a clear line to the eye; see
 * {@link SpaceVisibility}. Solid rock is never traversed, so caves behind
 * walls stay hidden, and the volume between sampling rays is computed instead
 * of sampled.</p>
 */
public final class VisibilityEngine {
    /**
     * Covers the corners of a 16-chunk view distance (16 * 16 * sqrt(2) is
     * about 362 blocks) and leaves headroom for larger configured views.
     * Chunks that are not loaded still stop the pass at the cached edge.
     */
    public static final double MAX_VISIBLE_DISTANCE = 512.0;

    private final VisibilitySettings settings;
    private final double[] rayDirections;
    private volatile String lastTiming = "";

    public VisibilityEngine(VisibilitySettings settings) {
        this.settings = settings;
        this.rayDirections = RayDirections.fibonacci(settings.rayCount());
    }

    public VisibilitySettings settings() {
        return settings;
    }

    /** Timing of the most recent compute, for diagnostics. */
    public String lastTiming() {
        return lastTiming;
    }

    public SpaceVisibility.State newSpaceState() {
        return new SpaceVisibility.State();
    }

    public SpaceVisibility.Result computeSpace(VoxelWorld world, SpaceVisibility.State state,
                                               double eyeX, double eyeY, double eyeZ,
                                               double restartDistance, long deadlineNanos, int maxSections) {
        long t0 = System.nanoTime();
        SpaceVisibility.Result result = SpaceVisibility.expand(world, state, eyeX, eyeY, eyeZ,
                deadlineNanos, 250_000, rayDirections, settings.rayCount(), MAX_VISIBLE_DISTANCE,
                restartDistance, maxSections, settings.prediction());
        lastTiming = String.format("space=%.2fms sections=%d visits=%d%s",
                (System.nanoTime() - t0) / 1e6, result.masks().size(), result.visits(),
                result.incomplete() ? " (resuming)" : "");
        return result;
    }

    /** Legacy radius-based compute; kept for API/tests, not used by VisibilityService. */
    public Map<Long, long[]> compute(WorldData world, double eyeX, double eyeY, double eyeZ, long deadlineNanos) {
        return FloodVisibility.compute(world, eyeX, eyeY, eyeZ, settings.revealRadius(), deadlineNanos);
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
}
