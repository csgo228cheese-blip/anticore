package dev.serverdev.vision.core.visibility;

/**
 * Tuning knobs for the visibility computation.
 *
 * @param revealRadius   maximum distance (blocks) a ray may reveal
 * @param nearRadius     radius of the flood-fill that guarantees the player's
 *                       own tunnel / immediate surroundings are walkable
 * @param dilationRadius radius around the eye where sampled air is expanded by
 *                       one voxel, widening thin ray paths to the tunnel
 *                       cross-section
 * @param rayCount       number of spherical directions sampled per update
 * @param backfillDepth  number of voxels behind the first occluding block along
 *                       each ray that are also kept real (0 disables the backfill).
 *                       This is the mining safety buffer: the block a player is
 *                       about to dig into is already real terrain instead of the
 *                       replacer material.
 */
public record VisibilitySettings(double revealRadius, double nearRadius, double dilationRadius,
                                 int rayCount, int backfillDepth) {
    public VisibilitySettings {
        if (revealRadius < 8.0) {
            revealRadius = 8.0;
        }
        if (nearRadius < 1.0) {
            nearRadius = 1.0;
        }
        if (dilationRadius < 1.0) {
            dilationRadius = 1.0;
        }
        if (dilationRadius > revealRadius) {
            dilationRadius = revealRadius;
        }
        if (rayCount < 16) {
            rayCount = 16;
        }
        if (backfillDepth < 0) {
            backfillDepth = 0;
        }
        if (backfillDepth > 8) {
            backfillDepth = 8;
        }
    }
}