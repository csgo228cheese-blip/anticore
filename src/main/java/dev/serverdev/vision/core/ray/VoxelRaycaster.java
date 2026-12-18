package dev.serverdev.vision.core.ray;

import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.world.WorldData;

/**
 * Zero-allocation 3D DDA (Amanatides &amp; Woo) ray traversal.
 */
public final class VoxelRaycaster {
    private VoxelRaycaster() {
    }

    public interface Visitor {
        /**
         * @return false to stop the traversal early
         */
        boolean visit(int x, int y, int z, int flags);
    }

    /**
     * Traverses the voxels along a ray. The starting voxel is visited first.
     * The traversal stops at the first occluding block or when {@code maxDist}
     * is exceeded, whichever comes first.
     */
    public static void trace(WorldData world, double ox, double oy, double oz,
                             double dx, double dy, double dz, double maxDist, Visitor visitor) {
        traceVoxels(world, ox, oy, oz, dx, dy, dz, maxDist,
                (x, y, z, flags) -> visitor.visit(x, y, z, flags) && (flags & BlockFlags.OCCLUDING) == 0);
    }

    /**
     * Traverses the voxels along a ray without stopping at occluding blocks.
     * The starting voxel is visited first; the traversal ends when the visitor
     * returns {@code false} or when {@code maxDist} is exceeded.
     *
     * <p>Callers that only need the classic "stop at the first occluder"
     * behaviour must use {@link #trace(WorldData, double, double, double, double,
     * double, double, double, Visitor)}. This method exists for visibility
     * backfill, which needs to walk a few voxels past the first hit.</p>
     */
    public static void traceVoxels(WorldData world, double ox, double oy, double oz,
                                   double dx, double dy, double dz, double maxDist, Visitor visitor) {
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len == 0.0) {
            return;
        }
        dx /= len;
        dy /= len;
        dz /= len;

        int x = (int) Math.floor(ox);
        int y = (int) Math.floor(oy);
        int z = (int) Math.floor(oz);

        int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);

        double tDeltaX = dx == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dx);
        double tDeltaY = dy == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dy);
        double tDeltaZ = dz == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dz);

        double tMaxX = dx > 0 ? (x + 1 - ox) / dx : (dx < 0 ? (x - ox) / dx : Double.POSITIVE_INFINITY);
        double tMaxY = dy > 0 ? (y + 1 - oy) / dy : (dy < 0 ? (y - oy) / dy : Double.POSITIVE_INFINITY);
        double tMaxZ = dz > 0 ? (z + 1 - oz) / dz : (dz < 0 ? (z - oz) / dz : Double.POSITIVE_INFINITY);

        int flags = world.flags(x, y, z);
        if (!visitor.visit(x, y, z, flags)) {
            return;
        }
        double t = 0.0;
        int steps = 0;
        int maxSteps = (int) (maxDist * 3.0) + 64;
        while (steps++ < maxSteps) {
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    t = tMaxX;
                    if (t > maxDist) {
                        return;
                    }
                    x += stepX;
                    tMaxX += tDeltaX;
                } else {
                    t = tMaxZ;
                    if (t > maxDist) {
                        return;
                    }
                    z += stepZ;
                    tMaxZ += tDeltaZ;
                }
            } else if (tMaxY < tMaxZ) {
                t = tMaxY;
                if (t > maxDist) {
                    return;
                }
                y += stepY;
                tMaxY += tDeltaY;
            } else {
                t = tMaxZ;
                if (t > maxDist) {
                    return;
                }
                z += stepZ;
                tMaxZ += tDeltaZ;
            }
            flags = world.flags(x, y, z);
            if (!visitor.visit(x, y, z, flags)) {
                return;
            }
        }
    }
}