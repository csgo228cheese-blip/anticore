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
    private static final double[] FRACTIONS = {1.0, 0.75, 0.5, 0.25};

    /** Extrapolated eye position and the distance from the real eye. */
    public record Eye(double x, double y, double z, double distance) {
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
        double scale = Math.min(1.0, maxBlocks / length);
        for (double fraction : FRACTIONS) {
            double factor = scale * fraction;
            double fx = eyeX + dx * factor;
            double fy = eyeY + dy * factor;
            double fz = eyeZ + dz * factor;
            if (!Double.isFinite(fx) || !Double.isFinite(fy) || !Double.isFinite(fz)) {
                continue;
            }
            int bx = (int) Math.floor(fx);
            int by = (int) Math.floor(fy);
            int bz = (int) Math.floor(fz);
            if (by < world.minHeight() || by >= world.maxHeight()) {
                continue;
            }
            if (!world.isChunkLoaded(bx, bz)) {
                continue;
            }
            if ((world.flags(bx, by, bz) & BlockFlags.OCCLUDING) != 0) {
                continue;
            }
            if (!pathClear(world, eyeX, eyeY, eyeZ, fx, fy, fz)) {
                continue;
            }
            return new Eye(fx, fy, fz, length * factor);
        }
        return null;
    }

    /**
     * Walks the straight segment from the real eye to the candidate and
     * rejects it when any traversed cell is occluding or unloaded. Without
     * this check, running toward a wall would extrapolate through the wall
     * into an open room the player can never reach at that velocity.
     */
    private static boolean pathClear(VoxelWorld world, double ox, double oy, double oz,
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
        int steps = 0;
        while (x != targetX || y != targetY || z != targetZ) {
            if (++steps > 4096) {
                return false;
            }
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                x += stepX;
                tMaxX += tDeltaX;
            } else if (tMaxY <= tMaxZ) {
                y += stepY;
                tMaxY += tDeltaY;
            } else {
                z += stepZ;
                tMaxZ += tDeltaZ;
            }
            if (y < world.minHeight() || y >= world.maxHeight()) {
                return false;
            }
            if (!world.isChunkLoaded(x, z)) {
                return false;
            }
            if ((world.flags(x, y, z) & BlockFlags.OCCLUDING) != 0) {
                return false;
            }
        }
        return true;
    }
}
