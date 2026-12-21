package dev.serverdev.vision.core.occlusion;

/**
 * Zero-allocation 3D voxel DDA ray caster (Amanatides &amp; Woo) with exact ray/box intersection
 * for every visited block cell. Only cells that contain an occluder are tested against their real shape.
 *
 * <p>Semantics:
 * <ul>
 *   <li>The ray is the segment {@code p0 -> p1}; the returned parameter t is in [0, 1].</li>
 *   <li>The start cell is tested with its real shape: a camera or eye that shares a block cell with a
 *       partial occluder (third-person camera clipped in front of a wall post, a stair step, ...) is
 *       blocked by that occluder, and an eye inside a solid shape cannot see out.</li>
 *   <li>Every cell the segment passes through is tested, including the end cell: a partial block in the
 *       target's own cell can still lie between the eye and the target sample. Hits at the exact end
 *       point (t = 1) are ignored so a target standing flush against a wall is not hidden by that wall.</li>
 *   <li>At corner/edge crossings all touched cells are visited by the DDA (ties step one axis at a
 *       time), and each cell is tested with an exact slab test, so grazing a block corner counts as
 *       blocked (conservative).</li>
 * </ul>
 */
public final class RayCaster {
    private static final int MAX_STEPS = 4096;

    private RayCaster() {
    }

    /**
     * Traces the segment and returns the parameter t of the first occluder hit, or -1 if clear.
     */
    public static double trace(OcclusionSource source, double x0, double y0, double z0,
                               double x1, double y1, double z1) {
        return trace(source, x0, y0, z0, x1, y1, z1, true);
    }

    /**
     * Traces the segment with explicit end-cell handling. {@code includeEndCell = false} restores the
     * legacy behaviour (the target's own block cell is never tested); strict mode tests it and ignores
     * only hits at the exact endpoint.
     */
    public static double trace(OcclusionSource source, double x0, double y0, double z0,
                               double x1, double y1, double z1, boolean includeEndCell) {
        double dx = x1 - x0;
        double dy = y1 - y0;
        double dz = z1 - z0;

        int cx = fastFloor(x0);
        int cy = fastFloor(y0);
        int cz = fastFloor(z0);
        int ex = fastFloor(x1);
        int ey = fastFloor(y1);
        int ez = fastFloor(z1);

        if (!includeEndCell && cx == ex && cy == ey && cz == ez) {
            return -1.0;
        }

        int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);

        double tDeltaX, tMaxX;
        if (stepX > 0) {
            tDeltaX = 1.0 / dx;
            tMaxX = (cx + 1.0 - x0) * tDeltaX;
        } else if (stepX < 0) {
            tDeltaX = -1.0 / dx;
            tMaxX = (x0 - cx) * tDeltaX;
        } else {
            tDeltaX = Double.POSITIVE_INFINITY;
            tMaxX = Double.POSITIVE_INFINITY;
        }

        double tDeltaY, tMaxY;
        if (stepY > 0) {
            tDeltaY = 1.0 / dy;
            tMaxY = (cy + 1.0 - y0) * tDeltaY;
        } else if (stepY < 0) {
            tDeltaY = -1.0 / dy;
            tMaxY = (y0 - cy) * tDeltaY;
        } else {
            tDeltaY = Double.POSITIVE_INFINITY;
            tMaxY = Double.POSITIVE_INFINITY;
        }

        double tDeltaZ, tMaxZ;
        if (stepZ > 0) {
            tDeltaZ = 1.0 / dz;
            tMaxZ = (cz + 1.0 - z0) * tDeltaZ;
        } else if (stepZ < 0) {
            tDeltaZ = -1.0 / dz;
            tMaxZ = (z0 - cz) * tDeltaZ;
        } else {
            tDeltaZ = Double.POSITIVE_INFINITY;
            tMaxZ = Double.POSITIVE_INFINITY;
        }

        int sx = cx >> 4, sy = cy >> 4, sz = cz >> 4;
        SectionMask section = source.section(sx, sy, sz);
        // The start cell is tested too: an eye/camera can share a block cell with a partial occluder
        // (e.g. a third-person camera clipped in front of a wall post or stair inside the same cell)
        // and a camera inside a solid shape genuinely cannot see through it.
        if (!section.isEmpty()) {
            int idx = ((cy & 15) << 8) | ((cz & 15) << 4) | (cx & 15);
            if (section.isFull(idx)) {
                double t = VoxelBox.FULL.clip(cx, cy, cz, x0, y0, z0, x1, y1, z1, 1.0);
                if (isHit(t)) return t;
            } else {
                VoxelBox[] boxes = section.partial(idx);
                if (boxes != null) {
                    double best = -1.0;
                    for (int i = 0; i < boxes.length; i++) {
                        double t = boxes[i].clip(cx, cy, cz, x0, y0, z0, x1, y1, z1, 1.0);
                        if (isHit(t) && (best < 0.0 || t < best)) best = t;
                    }
                    if (best >= 0.0) return best;
                }
            }
        }
        // Advance at least once before testing the next cells.
        for (int step = 0; step < MAX_STEPS; step++) {
            // Advance to the next cell along the smallest tMax. tEnter is the parameter at which the
            // segment enters the new cell; if it is beyond the segment end, no further cell is touched.
            double tEnter;
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                tEnter = tMaxX;
                cx += stepX;
                tMaxX += tDeltaX;
            } else if (tMaxY <= tMaxZ) {
                tEnter = tMaxY;
                cy += stepY;
                tMaxY += tDeltaY;
            } else {
                tEnter = tMaxZ;
                cz += stepZ;
                tMaxZ += tDeltaZ;
            }
            if (tEnter > 1.0 + 1e-9) {
                return -1.0;
            }
            if (!includeEndCell && cx == ex && cy == ey && cz == ez) {
                return -1.0;
            }

            int nsx = cx >> 4, nsy = cy >> 4, nsz = cz >> 4;
            if (nsx != sx || nsy != sy || nsz != sz) {
                sx = nsx;
                sy = nsy;
                sz = nsz;
                section = source.section(sx, sy, sz);
            }
            if (section.isEmpty()) {
                continue;
            }

            int idx = ((cy & 15) << 8) | ((cz & 15) << 4) | (cx & 15);
            if (section.isFull(idx)) {
                double t = VoxelBox.FULL.clip(cx, cy, cz, x0, y0, z0, x1, y1, z1, 1.0);
                if (isHit(t)) {
                    return t;
                }
            } else {
                VoxelBox[] boxes = section.partial(idx);
                if (boxes != null) {
                    double best = -1.0;
                    for (int i = 0; i < boxes.length; i++) {
                        double t = boxes[i].clip(cx, cy, cz, x0, y0, z0, x1, y1, z1, 1.0);
                        if (isHit(t) && (best < 0.0 || t < best)) {
                            best = t;
                        }
                    }
                    if (best >= 0.0) {
                        return best;
                    }
                }
            }
        }
        return -1.0;
    }

    /** A hit strictly before the segment end; the exact endpoint is the target sample itself. */
    private static boolean isHit(double t) {
        return t >= 0.0 && t < 1.0 - 1e-9;
    }

    public static boolean isClear(OcclusionSource source, double x0, double y0, double z0,
                                  double x1, double y1, double z1) {
        return trace(source, x0, y0, z0, x1, y1, z1, true) < 0.0;
    }

    public static boolean isClear(OcclusionSource source, double x0, double y0, double z0,
                                  double x1, double y1, double z1, boolean includeEndCell) {
        return trace(source, x0, y0, z0, x1, y1, z1, includeEndCell) < 0.0;
    }

    public static int fastFloor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }
}

