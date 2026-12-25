package dev.serverdev.vision.core.prediction;

import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.world.VoxelWorld;

/**
 * Extrapolates the eye along the player's sampled velocity for a look-ahead
 * visibility pass.
 *
 * <p>Velocity is expressed in blocks per server tick. The displacement is
 * capped at {@code maxBlocks}; if the extrapolated eye would end up inside an
 * occluding or unloaded cell, the prediction backs off toward the current eye
 * until it finds open space. The result is a bounded position where the player
 * is about to be, so a second line-of-sight pass can reveal what will become
 * visible before the player actually arrives there.</p>
 */
public final class MovementLookAhead {
    private static final double MIN_DISTANCE = 0.25;

    /** Extrapolated eye position and the distance from the real eye. */
    public record Eye(double x, double y, double z, double distance) {
        public boolean sameCell(Eye other) {
            return Math.floor(x) == Math.floor(other.x) && Math.floor(y) == Math.floor(other.y)
                    && Math.floor(z) == Math.floor(other.z);
        }
    }

    private MovementLookAhead() {
    }

    /**
     * Returns the farthest open extrapolated eye, or {@code null} when the
     * player is stationary or every candidate is blocked/unloaded.
     */
    public static Eye predict(VoxelWorld world, double eyeX, double eyeY, double eyeZ,
                              double velX, double velY, double velZ, int ticks, double maxBlocks) {
        if (world == null || ticks <= 0 || !(maxBlocks >= MIN_DISTANCE)) {
            return null;
        }
        double dx = velX * ticks;
        double dy = velY * ticks;
        double dz = velZ * ticks;
        double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (!Double.isFinite(length) || length < MIN_DISTANCE) {
            return null;
        }
        double distance = Math.min(maxBlocks, length);
        double scale = distance / length;
        double tx = eyeX + dx * scale, ty = eyeY + dy * scale, tz = eyeZ + dz * scale;
        if (!Double.isFinite(tx) || !Double.isFinite(ty) || !Double.isFinite(tz)) {
            return null;
        }
        double barrier = firstBarrier(world, eyeX, eyeY, eyeZ, tx, ty, tz);
        if (barrier > 1.0) {
            return new Eye(tx, ty, tz, distance);
        }
        // Keep the old minimum useful fraction, but use the actual free
        // distance before a bend. Leave half a block of clearance where
        // possible, retaining the last safe quarter-step for short paths.
        if (barrier <= 0.25) return null;
        double quarter = barrier > 0.75 ? 0.75 : barrier > 0.5 ? 0.5 : 0.25;
        double free = Math.max(quarter * distance, barrier * distance - 0.5);
        if (free < MIN_DISTANCE) return null;
        double factor = free / length;
        return new Eye(eyeX + dx * factor, eyeY + dy * factor, eyeZ + dz * factor, free);
    }

    /** One voxel traversal. Returns entry fraction, or infinity for an open path. */
    private static double firstBarrier(VoxelWorld world, double ox, double oy, double oz,
                                       double tx, double ty, double tz) {
        double dx = tx - ox;
        double dy = ty - oy;
        double dz = tz - oz;
        int x = (int) Math.floor(ox);
        int y = (int) Math.floor(oy);
        int z = (int) Math.floor(oz);
        int targetX = (int) Math.floor(tx);
        int targetY = (int) Math.floor(ty);
        int targetZ = (int) Math.floor(tz);
        int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);
        double tDeltaX = stepX == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dx);
        double tDeltaY = stepY == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dy);
        double tDeltaZ = stepZ == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dz);
        double tMaxX = stepX > 0 ? (x + 1 - ox) / dx
                : (stepX < 0 ? (x - ox) / dx : Double.POSITIVE_INFINITY);
        double tMaxY = stepY > 0 ? (y + 1 - oy) / dy
                : (stepY < 0 ? (y - oy) / dy : Double.POSITIVE_INFINITY);
        double tMaxZ = stepZ > 0 ? (z + 1 - oz) / dz
                : (stepZ < 0 ? (z - oz) / dz : Double.POSITIVE_INFINITY);
        if (blocked(world, x, y, z)) return 0.0;
        int steps = 0;
        while (x != targetX || y != targetY || z != targetZ) {
            if (++steps > 4096) return 0.0;
            // Do not step past a negative-direction endpoint on a voxel edge.
            double next = Math.min(x == targetX ? Double.POSITIVE_INFINITY : tMaxX,
                    Math.min(y == targetY ? Double.POSITIVE_INFINITY : tMaxY,
                            z == targetZ ? Double.POSITIVE_INFINITY : tMaxZ));
            if (x != targetX && next == tMaxX) {
                x += stepX;
                tMaxX += tDeltaX;
            } else if (y != targetY && next == tMaxY) {
                y += stepY;
                tMaxY += tDeltaY;
            } else {
                z += stepZ;
                tMaxZ += tDeltaZ;
            }
            if (blocked(world, x, y, z)) return Math.min(1.0, next);
        }
        return Double.POSITIVE_INFINITY;
    }

    private static boolean blocked(VoxelWorld world, int x, int y, int z) {
        return y < world.minHeight() || y >= world.maxHeight() || !world.isChunkLoaded(x, z)
                || (world.flags(x, y, z) & BlockFlags.OCCLUDING) != 0;
    }
}
