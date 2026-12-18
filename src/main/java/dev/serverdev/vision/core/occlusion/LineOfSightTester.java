package dev.serverdev.vision.core.occlusion;

/**
 * Multi-sample line-of-sight test against an entity bounding box, plus camera clipping helpers.
 * Pure geometry, no Bukkit dependency, allocation-free.
 */
public final class LineOfSightTester {
    private LineOfSightTester() {
    }

    /**
     * Tests sample points of the target bounding box from the eye.
     *
     * <p>Sample order is chosen so that a fully visible target costs a single ray: centre at mid height,
     * then centre at head and feet, then tangent offsets (left/right silhouette of the hitbox as seen
     * from the eye) at mid, head and feet. Tall boxes (height &gt; 3) get two extra centre levels and
     * tangent points so that a partly visible giant entity is revealed.
     *
     * @return the ray count needed to find the first clear sample (positive, 1..18), or minus the number
     *         of rays tested when every sample is occluded (negative). The magnitude lets the engine
     *         enforce its per-tick ray budget without allocating a counter object.
     */
    public static int anySampleClear(OcclusionSource source,
                                     double ex, double ey, double ez,
                                     double minX, double minY, double minZ,
                                     double maxX, double maxY, double maxZ) {
        double h = maxY - minY;
        double w = maxX - minX;
        double cx = (minX + maxX) * 0.5;
        double cz = (minZ + maxZ) * 0.5;
        if (h < 0.0) h = 0.0;

        int rays = 0;
        double midY = minY + h * 0.5;
        // Primary ray: mid height, centre.
        rays++;
        if (RayCaster.isClear(source, ex, ey, ez, cx, midY, cz)) {
            return rays;
        }

        double topY = maxY - Math.min(0.15, h * 0.12);
        double lowY = minY + Math.min(0.15, h * 0.12);

        rays++;
        if (RayCaster.isClear(source, ex, ey, ez, cx, topY, cz)) {
            return rays;
        }
        if (h > 0.3) {
            rays++;
            if (RayCaster.isClear(source, ex, ey, ez, cx, lowY, cz)) {
                return rays;
            }
        }

        // Tangent (silhouette) offsets perpendicular to the horizontal view direction.
        double dirX = cx - ex;
        double dirZ = cz - ez;
        double horizSq = dirX * dirX + dirZ * dirZ;
        if (horizSq > 1e-6 && w > 0.05) {
            double inv = 1.0 / Math.sqrt(horizSq);
            double ux = dirX * inv;
            double uz = dirZ * inv;
            double px = -uz;
            double pz = ux;
            double r = w * 0.35;
            double ox = px * r;
            double oz = pz * r;

            rays++;
            if (RayCaster.isClear(source, ex, ey, ez, cx + ox, midY, cz + oz)) return rays;
            rays++;
            if (RayCaster.isClear(source, ex, ey, ez, cx - ox, midY, cz - oz)) return rays;
            rays++;
            if (RayCaster.isClear(source, ex, ey, ez, cx + ox, topY, cz + oz)) return rays;
            rays++;
            if (RayCaster.isClear(source, ex, ey, ez, cx - ox, topY, cz - oz)) return rays;
            if (h > 0.3) {
                rays++;
                if (RayCaster.isClear(source, ex, ey, ez, cx + ox, lowY, cz + oz)) return rays;
                rays++;
                if (RayCaster.isClear(source, ex, ey, ez, cx - ox, lowY, cz - oz)) return rays;
            }
            if (h > 3.0) {
                double q1 = minY + h * 0.25;
                double q3 = minY + h * 0.75;
                rays++;
                if (RayCaster.isClear(source, ex, ey, ez, cx, q1, cz)) return rays;
                rays++;
                if (RayCaster.isClear(source, ex, ey, ez, cx, q3, cz)) return rays;
                rays++;
                if (RayCaster.isClear(source, ex, ey, ez, cx + ox, q1, cz + oz)) return rays;
                rays++;
                if (RayCaster.isClear(source, ex, ey, ez, cx - ox, q1, cz - oz)) return rays;
                rays++;
                if (RayCaster.isClear(source, ex, ey, ez, cx + ox, q3, cz + oz)) return rays;
                rays++;
                if (RayCaster.isClear(source, ex, ey, ez, cx - ox, q3, cz - oz)) return rays;
            }
        }
        return -rays;
    }

    /**
     * Clips a third-person camera along {@code dir} from the eye. Writes the camera position into
     * {@code out} (length >= 3) and returns true if a valid camera position exists, false if the
     * camera would be inside a block.
     */
    public static boolean clipCamera(OcclusionSource source,
                                     double eyeX, double eyeY, double eyeZ,
                                     double dirX, double dirY, double dirZ,
                                     double distance, double collisionOffset,
                                     double[] out) {
        double len = Math.sqrt(dirX * dirX + dirY * dirY + dirZ * dirZ);
        if (len < 1e-9 || distance <= 0.0) {
            return false;
        }
        double dx = dirX / len;
        double dy = dirY / len;
        double dz = dirZ / len;

        double targetX = eyeX + dx * distance;
        double targetY = eyeY + dy * distance;
        double targetZ = eyeZ + dz * distance;

        double hitT = RayCaster.trace(source, eyeX, eyeY, eyeZ, targetX, targetY, targetZ);
        double camDist;
        if (hitT < 0.0) {
            camDist = distance;
        } else {
            double hitDist = hitT * distance;
            if (hitDist <= collisionOffset) {
                return false;
            }
            camDist = hitDist - collisionOffset;
        }
        double camX = eyeX + dx * camDist;
        double camY = eyeY + dy * camDist;
        double camZ = eyeZ + dz * camDist;
        if (isPointOccluded(source, camX, camY, camZ)) {
            return false;
        }
        out[0] = camX;
        out[1] = camY;
        out[2] = camZ;
        return true;
    }

    /** True if the point lies inside a cached occluder (full cube or partial shape). */
    public static boolean isPointOccluded(OcclusionSource source, double x, double y, double z) {
        int bx = RayCaster.fastFloor(x);
        int by = RayCaster.fastFloor(y);
        int bz = RayCaster.fastFloor(z);
        SectionMask section = source.section(bx >> 4, by >> 4, bz >> 4);
        if (section.isEmpty()) return false;
        int idx = ((by & 15) << 8) | ((bz & 15) << 4) | (bx & 15);
        if (section.isFull(idx)) return true;
        VoxelBox[] boxes = section.partial(idx);
        if (boxes != null) {
            double lx = x - bx, ly = y - by, lz = z - bz;
            for (VoxelBox b : boxes) {
                if (lx >= b.minX && lx <= b.maxX && ly >= b.minY && ly <= b.maxY && lz >= b.minZ && lz <= b.maxZ) {
                    return true;
                }
            }
        }
        return false;
    }
}

