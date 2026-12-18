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
 */
public record VisibilitySettings(double revealRadius, double nearRadius, double dilationRadius,
                                 int rayCount) {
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
    }
}