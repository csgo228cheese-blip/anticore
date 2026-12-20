package dev.serverdev.vision.core.visibility;

/**
 * Tuning knobs for the visibility computation.
 *
 * @param revealRadius   radius (blocks) of the connected-volume sphere
 * @param nearRadius     legacy ray setting, kept for config compatibility
 * @param dilationRadius legacy ray setting, kept for config compatibility
 * @param rayCount       legacy ray setting, kept for config compatibility
 * @param backfillDepth  legacy ray setting, kept for config compatibility
 */
public record VisibilitySettings(double revealRadius, double nearRadius, double dilationRadius,
                                 int rayCount, int backfillDepth) {
    public VisibilitySettings {
        if (revealRadius < 8.0) {
            revealRadius = 8.0;
        }
        if (revealRadius > 128.0) {
            revealRadius = 128.0;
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