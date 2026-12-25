package dev.serverdev.vision.core.occlusion;

/**
 * Multi-sample line-of-sight test against an entity bounding box, plus camera clipping helpers.
 * Pure geometry, no Bukkit dependency, allocation-free.
 */
public final class LineOfSightTester {
    /** Default number of rays sampled across the target's projected hitbox silhouette. */
    public static final int DEFAULT_SAMPLES = 81;
    private static final int MIN_SAMPLES = 9;
    private static final int MAX_SAMPLES = 1024;

    private LineOfSightTester() {
    }

    /**
     * Tests whether any part of the target box is visible from the eye.
     *
     * <p>The centre ray is always tried first (one ray for a fully visible target). If it is
     * blocked, the target's projected silhouette is sampled with a stratified grid of
     * {@link #DEFAULT_SAMPLES} rays: edge columns/rows first, then inward. This catches targets
     * visible only through a narrow passage, doorway or slit instead of the old fixed 9-point
     * sample set that missed narrow openings. Rays that miss the box are skipped, and rays are
     * cast only to points inside the box on the side facing the eye.</p>
     *
     * @return the ray count needed to find the first clear sample (positive), or minus the number
     *         of rays tested when every sample is occluded (negative)
     */
    public static int anySampleClear(OcclusionSource source,
                                     double ex, double ey, double ez,
                                     double minX, double minY, double minZ,
                                     double maxX, double maxY, double maxZ) {
        return anySampleClear(source, ex, ey, ez, minX, minY, minZ, maxX, maxY, maxZ,
                true, DEFAULT_SAMPLES);
    }

    public static int anySampleClear(OcclusionSource source,
                                     double ex, double ey, double ez,
                                     double minX, double minY, double minZ,
                                     double maxX, double maxY, double maxZ,
                                     boolean includeEndCell) {
        return anySampleClear(source, ex, ey, ez, minX, minY, minZ, maxX, maxY, maxZ,
                includeEndCell, DEFAULT_SAMPLES);
    }

    /**
     * @param samples number of rays to distribute over the projected hitbox silhouette
     *                (clamped to 9..1024); higher values catch narrower visible slivers
     */
    public static int anySampleClear(OcclusionSource source,
                                     double ex, double ey, double ez,
                                     double minX, double minY, double minZ,
                                     double maxX, double maxY, double maxZ,
                                     boolean includeEndCell, int samples) {
        double h = maxY - minY;
        double w = maxX - minX;
        double d = maxZ - minZ;
        if (h < 0.0) h = 0.0;
        if (w < 0.0) w = 0.0;
        if (d < 0.0) d = 0.0;

        double cx = (minX + maxX) * 0.5;
        double cz = (minZ + maxZ) * 0.5;
        double midY = minY + h * 0.5;

        // Fast path: one ray to the hitbox centre. Most visible targets stop here.
        int rays = 1;
        double hit = RayCaster.trace(source, ex, ey, ez, cx, midY, cz, includeEndCell);
        if (hit < 0.0) {
            return rays;
        }
        // The eye shares the target box (point-blank overlap): the target is visible.
        if (ex >= minX && ex <= maxX && ey >= minY && ey <= maxY && ez >= minZ && ez <= maxZ) {
            return rays;
        }

        double vx = cx - ex;
        double vy = midY - ey;
        double vz = cz - ez;
        double vlen = Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (vlen < 1e-9) {
            return rays;
        }
        // At a fixed fraction along every eye-to-box segment, the possible
        // points form a smaller axis-aligned box. If *all* cells touching
        // that box are full cubes, no silhouette sample can be visible.
        // Legacy mode excludes the endpoint cell, so keep its exact sampler.
        // Step along the hit face normal, even for an oblique ray. A
        // partial shape may have no grid-aligned face, in which case the
        // slice is just a hint and still requires the full-cube proof.
        double normal = Math.max(Math.abs(vx), Math.max(Math.abs(vy), Math.abs(vz)));
        if (vx != 0 && onGrid(ex + hit * vx)) normal = Math.abs(vx);
        else if (vz != 0 && onGrid(ez + hit * vz)) normal = Math.abs(vz);
        else if (vy != 0 && onGrid(ey + hit * vy)) normal = Math.abs(vy);
        double slice = hit + 0.4 / normal;
        if (includeEndCell && slice < 0.999 && w <= 3 && h <= 4 && d <= 3
                && solidSlice(source, ex, ey, ez, minX, minY, minZ, maxX, maxY, maxZ, slice)) {
            return -rays;
        }
        double dx = vx / vlen;
        double dy = vy / vlen;
        double dz = vz / vlen;

        // Camera basis: right = normalize(view x up), up2 = right x view.
        double refX = 0.0, refY = 1.0, refZ = 0.0;
        if (Math.abs(dy) > 0.99) {
            refX = 1.0;
            refY = 0.0;
        }
        double rx = dy * refZ - dz * refY;
        double ry = dz * refX - dx * refZ;
        double rz = dx * refY - dy * refX;
        double rlen = Math.sqrt(rx * rx + ry * ry + rz * rz);
        if (rlen < 1e-9) {
            return volumeSamples(source, ex, ey, ez, minX, minY, minZ, maxX, maxY, maxZ,
                    includeEndCell, samples);
        }
        rx /= rlen;
        ry /= rlen;
        rz /= rlen;
        double ux = ry * dz - rz * dy;
        double uy = rz * dx - rx * dz;
        double uz = rx * dy - ry * dx;

        // Project the 8 corners into tangent coordinates at unit depth.
        double minA = Double.POSITIVE_INFINITY, maxA = Double.NEGATIVE_INFINITY;
        double minB = Double.POSITIVE_INFINITY, maxB = Double.NEGATIVE_INFINITY;
        for (int corner = 0; corner < 8; corner++) {
            double px = (corner & 1) == 0 ? minX : maxX;
            double py = (corner & 2) == 0 ? minY : maxY;
            double pz = (corner & 4) == 0 ? minZ : maxZ;
            double ox = px - ex;
            double oy = py - ey;
            double oz = pz - ez;
            double den = ox * dx + oy * dy + oz * dz;
            if (den <= 1e-6) {
                // A corner is behind or on the eye plane (very close target): sample the box volume.
                return volumeSamples(source, ex, ey, ez, minX, minY, minZ, maxX, maxY, maxZ,
                        includeEndCell, samples);
            }
            double a = (ox * rx + oy * ry + oz * rz) / den;
            double b = (ox * ux + oy * uy + oz * uz) / den;
            if (a < minA) minA = a;
            if (a > maxA) maxA = a;
            if (b < minB) minB = b;
            if (b > maxB) maxB = b;
        }
        double widthA = maxA - minA;
        double heightB = maxB - minB;
        if (!(widthA > 1e-9) || !(heightB > 1e-9)) {
            return volumeSamples(source, ex, ey, ez, minX, minY, minZ, maxX, maxY, maxZ,
                    includeEndCell, samples);
        }

        int total = Math.max(MIN_SAMPLES, Math.min(MAX_SAMPLES, samples));
        double aspect = widthA / heightB;
        int cols = (int) Math.round(Math.sqrt(total * aspect));
        int minCols = Math.min(9, Math.max(3, total / 9));
        cols = Math.max(minCols, Math.min(32, cols));
        int rows = Math.max(3, Math.min(64, (int) Math.ceil(total / (double) cols)));

        // Edge-first ordering: narrow passages expose slivers near the hitbox edges, so those
        // samples are tried before the interior. All samples are still tried when fully blocked.
        for (int rowOrder = 0; rowOrder < rows; rowOrder++) {
            int row = edgeFirst(rowOrder, rows);
            double b = gridFraction(row, rows);
            double by = minB + heightB * b;
            for (int colOrder = 0; colOrder < cols; colOrder++) {
                int col = edgeFirst(colOrder, cols);
                double a = gridFraction(col, cols);
                double ax = minA + widthA * a;
                double dirX = dx + rx * ax + ux * by;
                double dirY = dy + ry * ax + uy * by;
                double dirZ = dz + rz * ax + uz * by;

                double tMin = 0.0;
                double tMax = Double.POSITIVE_INFINITY;
                if (Math.abs(dirX) < 1e-12) {
                    if (ex < minX || ex > maxX) continue;
                } else {
                    double inv = 1.0 / dirX;
                    double t1 = (minX - ex) * inv;
                    double t2 = (maxX - ex) * inv;
                    if (t1 > t2) {
                        double swap = t1;
                        t1 = t2;
                        t2 = swap;
                    }
                    if (t1 > tMin) tMin = t1;
                    if (t2 < tMax) tMax = t2;
                    if (tMin > tMax) continue;
                }
                if (Math.abs(dirY) < 1e-12) {
                    if (ey < minY || ey > maxY) continue;
                } else {
                    double inv = 1.0 / dirY;
                    double t1 = (minY - ey) * inv;
                    double t2 = (maxY - ey) * inv;
                    if (t1 > t2) {
                        double swap = t1;
                        t1 = t2;
                        t2 = swap;
                    }
                    if (t1 > tMin) tMin = t1;
                    if (t2 < tMax) tMax = t2;
                    if (tMin > tMax) continue;
                }
                if (Math.abs(dirZ) < 1e-12) {
                    if (ez < minZ || ez > maxZ) continue;
                } else {
                    double inv = 1.0 / dirZ;
                    double t1 = (minZ - ez) * inv;
                    double t2 = (maxZ - ez) * inv;
                    if (t1 > t2) {
                        double swap = t1;
                        t1 = t2;
                        t2 = swap;
                    }
                    if (t1 > tMin) tMin = t1;
                    if (t2 < tMax) tMax = t2;
                    if (tMin > tMax) continue;
                }
                if (tMax <= 0.0) {
                    continue;
                }
                // Land just inside the box so strict end-cell handling sees the target, not
                // a neighbouring wall cell at the entry face.
                double t = tMin + Math.max(1e-5, (tMax - tMin) * 0.02);
                rays++;
                if (clear(source, ex, ey, ez, ex + dirX * t, ey + dirY * t, ez + dirZ * t, includeEndCell)) {
                    return rays;
                }
            }
        }
        return -rays;
    }

    private static boolean onGrid(double coordinate) {
        return Math.abs(coordinate - Math.rint(coordinate)) < 1e-7;
    }

    private static boolean solidSlice(OcclusionSource source, double ex, double ey, double ez,
                                      double minX, double minY, double minZ,
                                      double maxX, double maxY, double maxZ, double t) {
        // Include boundaries and allow for rounding near the world border.
        final double pad = 1e-5;
        int x0 = RayCaster.fastFloor(ex + (minX - ex) * t - pad);
        int y0 = RayCaster.fastFloor(ey + (minY - ey) * t - pad);
        int z0 = RayCaster.fastFloor(ez + (minZ - ez) * t - pad);
        int x1 = RayCaster.fastFloor(ex + (maxX - ex) * t + pad);
        int y1 = RayCaster.fastFloor(ey + (maxY - ey) * t + pad);
        int z1 = RayCaster.fastFloor(ez + (maxZ - ez) * t + pad);
        for (int y = y0; y <= y1; y++) {
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    if (!source.section(x >> 4, y >> 4, z >> 4)
                            .isFull(SectionMask.index(x & 15, y & 15, z & 15))) return false;
                }
            }
        }
        return true;
    }

    private static int edgeFirst(int order, int count) {
        if (count <= 1) {
            return 0;
        }
        if ((order & 1) == 0) {
            return count - 1 - (order >> 1);
        }
        return order >> 1;
    }

    private static double gridFraction(int index, int count) {
        if (count <= 1) {
            return 0.5;
        }
        return 0.01 + 0.98 * index / (count - 1);
    }

    /**
     * Fallback for degenerate projections (eye on the box plane or inside the eye-side slab):
     * a dense grid over the box interior instead of the old sparse 9-point set.
     */
    private static int volumeSamples(OcclusionSource source,
                                     double ex, double ey, double ez,
                                     double minX, double minY, double minZ,
                                     double maxX, double maxY, double maxZ,
                                     boolean includeEndCell, int samples) {
        int n = (int) Math.round(Math.cbrt(Math.max(8, samples)));
        n = Math.max(3, Math.min(10, n));
        int rays = 0;
        for (int ix = 0; ix < n; ix++) {
            double x = minX + (maxX - minX) * (ix + 0.5) / n;
            for (int iy = 0; iy < n; iy++) {
                double y = minY + (maxY - minY) * (iy + 0.5) / n;
                for (int iz = 0; iz < n; iz++) {
                    double z = minZ + (maxZ - minZ) * (iz + 0.5) / n;
                    rays++;
                    if (clear(source, ex, ey, ez, x, y, z, includeEndCell)) {
                        return rays;
                    }
                }
            }
        }
        return -rays;
    }

    private static boolean clear(OcclusionSource source,
                                 double ex, double ey, double ez,
                                 double tx, double ty, double tz,
                                 boolean includeEndCell) {
        return RayCaster.isClear(source, ex, ey, ez, tx, ty, tz, includeEndCell);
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
        return clipCamera(source, eyeX, eyeY, eyeZ, dirX, dirY, dirZ, distance, collisionOffset, true, out);
    }

    public static boolean clipCamera(OcclusionSource source,
                                     double eyeX, double eyeY, double eyeZ,
                                     double dirX, double dirY, double dirZ,
                                     double distance, double collisionOffset,
                                     boolean includeEndCell,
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

        double hitT = RayCaster.trace(source, eyeX, eyeY, eyeZ, targetX, targetY, targetZ, includeEndCell);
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
