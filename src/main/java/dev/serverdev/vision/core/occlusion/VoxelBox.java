package dev.serverdev.vision.core.occlusion;

/**
 * Axis-aligned box in block-local coordinates (0..1 on each axis), used as an occlusion shape.
 * Immutable and allocation-free to test.
 */
public final class VoxelBox {
    public static final VoxelBox FULL = new VoxelBox(0, 0, 0, 1, 1, 1);

    public final double minX, minY, minZ;
    public final double maxX, maxY, maxZ;

    public VoxelBox(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        this.minX = minX;
        this.minY = minY;
        this.minZ = minZ;
        this.maxX = maxX;
        this.maxY = maxY;
        this.maxZ = maxZ;
    }

    public boolean isFullCube() {
        return minX <= 0.0 && minY <= 0.0 && minZ <= 0.0 && maxX >= 1.0 && maxY >= 1.0 && maxZ >= 1.0;
    }

    public double volume() {
        return (maxX - minX) * (maxY - minY) * (maxZ - minZ);
    }

    /**
     * Segment / box intersection (slab method). The segment is p0 + t * (p1 - p0), t in [0, maxT].
     * Returns the entry parameter t (>= 0) if the segment intersects the box placed at the given block
     * coordinates, otherwise -1. A segment starting inside the box returns 0.
     */
    public double clip(double bx, double by, double bz,
                       double x0, double y0, double z0,
                       double x1, double y1, double z1,
                       double maxT) {
        double dx = x1 - x0;
        double dy = y1 - y0;
        double dz = z1 - z0;

        double tMin = 0.0;
        double tMax = maxT;

        // X axis
        if (dx > -1e-12 && dx < 1e-12) {
            if (x0 < bx + minX || x0 > bx + maxX) {
                return -1.0;
            }
        } else {
            double inv = 1.0 / dx;
            double t1 = (bx + minX - x0) * inv;
            double t2 = (bx + maxX - x0) * inv;
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return -1.0;
        }
        // Y axis
        if (dy > -1e-12 && dy < 1e-12) {
            if (y0 < by + minY || y0 > by + maxY) {
                return -1.0;
            }
        } else {
            double inv = 1.0 / dy;
            double t1 = (by + minY - y0) * inv;
            double t2 = (by + maxY - y0) * inv;
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return -1.0;
        }
        // Z axis
        if (dz > -1e-12 && dz < 1e-12) {
            if (z0 < bz + minZ || z0 > bz + maxZ) {
                return -1.0;
            }
        } else {
            double inv = 1.0 / dz;
            double t1 = (bz + minZ - z0) * inv;
            double t2 = (bz + maxZ - z0) * inv;
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return -1.0;
        }
        return tMin;
    }

    @Override
    public String toString() {
        return "VoxelBox[" + minX + "," + minY + "," + minZ + " -> " + maxX + "," + maxY + "," + maxZ + "]";
    }
}

