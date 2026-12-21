package dev.serverdev.vision.core.prediction;

/**
 * Tuning knobs for the {@link Prediction} shell.
 *
 * @param enabled   whether prediction runs at all
 * @param depth     maximum graph distance through open cells from a visible seed
 * @param eyeRadius maximum distance (blocks) of a predicted cell from the eye
 * @param maxCells  hard cap on cells revealed by one prediction shell
 */
public record PredictionSettings(boolean enabled, int depth, double eyeRadius, int maxCells) {
    /**
     * Defaults used by the visibility stack: a deeper shell that covers a full
     * mine corner and corridor turn without pushing the reveal far across the
     * loaded view distance.
     */
    public static final PredictionSettings DEFAULT = new PredictionSettings(true, 20, 64.0, 24576);

    public PredictionSettings {
        if (depth < 1) {
            depth = 1;
        }
        if (depth > 32) {
            depth = 32;
        }
        if (Double.isNaN(eyeRadius) || eyeRadius < 8.0) {
            eyeRadius = 8.0;
        }
        if (eyeRadius > 128.0) {
            eyeRadius = 128.0;
        }
        if (maxCells < 64) {
            maxCells = 64;
        }
        if (maxCells > 65536) {
            maxCells = 65536;
        }
    }
}
