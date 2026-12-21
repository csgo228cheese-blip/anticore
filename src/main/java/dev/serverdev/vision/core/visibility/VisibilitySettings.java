package dev.serverdev.vision.core.visibility;

import dev.serverdev.vision.core.prediction.PredictionSettings;

/**
 * Tuning knobs for the visibility computation.
 *
 * @param revealRadius   radius (blocks) of the connected-volume sphere
 * @param nearRadius     legacy ray setting, kept for config compatibility
 * @param dilationRadius legacy ray setting, kept for config compatibility
 * @param rayCount       legacy ray setting, kept for config compatibility
 * @param backfillDepth  legacy ray setting, kept for config compatibility
 * @param prediction     bounded corner-prediction shell settings
 */
public record VisibilitySettings(double revealRadius, double nearRadius, double dilationRadius,
                                 int rayCount, int backfillDepth, PredictionSettings prediction) {
    /** Legacy five-field constructor using the default prediction shell. */
    public VisibilitySettings(double revealRadius, double nearRadius, double dilationRadius,
                              int rayCount, int backfillDepth) {
        this(revealRadius, nearRadius, dilationRadius, rayCount, backfillDepth, PredictionSettings.DEFAULT);
    }

    public VisibilitySettings {
        if (prediction == null) {
            prediction = PredictionSettings.DEFAULT;
        }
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