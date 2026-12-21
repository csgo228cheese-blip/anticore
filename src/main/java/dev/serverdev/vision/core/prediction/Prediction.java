package dev.serverdev.vision.core.prediction;

import dev.serverdev.vision.core.util.LongArrayDeque;
import dev.serverdev.vision.core.util.LongHashSet;

import java.util.Objects;

/**
 * Reusable bounded shell predictor for visibility media.
 *
 * <p>The predictor walks open cells outward from already visible space and
 * reveals a small non-core shell around corners. It knows nothing about a
 * particular terrain cache or visibility state: callers supply a
 * {@link Target} that decides which cells may be revealed and performs the
 * reveal. The shell never expands through solid blocks and never reveals a
 * cell twice.</p>
 *
 * <p>Typical use per visibility pass:</p>
 * <pre>{@code
 * Prediction.Shell shell = new Prediction.Shell();
 * shell.reset(settings, minY, maxY, eyeX, eyeY, eyeZ);
 * // For every visible cell processed by the pass:
 * shell.seed(target, x, y, z);   // hidden open neighbours of a core cell
 * shell.track(x, y, z);          // an already visible skirt cell
 * // Once the pass completes:
 * shell.expand(target);
 * }</pre>
 *
 * <p>Not thread-safe; a shell is owned by one visibility worker at a time,
 * matching the visibility state it belongs to.</p>
 */
public final class Prediction {
    private Prediction() {
    }

    /**
     * Terrain and reveal callbacks supplied by the caller.
     */
    public interface Target {
        /**
         * True when the cell is open, inside the maskable volume and not
         * already revealed. Occluding blocks, unloaded chunks and protected
         * surface air must return {@code false}.
         */
        boolean isCandidate(int x, int y, int z);

        /** Reveals a candidate cell (and any exposed wall faces). */
        void reveal(int x, int y, int z);
    }

    /**
     * Reusable breadth-first state of one prediction shell.
     */
    public static final class Shell {
        private static final int[] DX = {1, -1, 0, 0, 0, 0};
        private static final int[] DY = {0, 0, 1, -1, 0, 0};
        private static final int[] DZ = {0, 0, 0, 0, 1, -1};

        private final LongHashSet seen = new LongHashSet(1 << 12);
        private final LongArrayDeque queue = new LongArrayDeque(1 << 10);
        private PredictionSettings settings = PredictionSettings.DEFAULT;
        private int minY;
        private int maxY;
        private double eyeX;
        private double eyeY;
        private double eyeZ;
        private double eyeRadiusSq;
        private int predicted;

        /**
         * Starts a new shell for one pass. Clears the previous queue and seen
         * set; the eye and bounds stay fixed until the next reset.
         */
        public void reset(PredictionSettings settings, int minY, int maxY,
                          double eyeX, double eyeY, double eyeZ) {
            this.settings = Objects.requireNonNull(settings, "settings");
            this.minY = minY;
            this.maxY = maxY;
            this.eyeX = eyeX;
            this.eyeY = eyeY;
            this.eyeZ = eyeZ;
            this.eyeRadiusSq = settings.eyeRadius() * settings.eyeRadius();
            this.seen.clear();
            this.queue.clear();
            this.predicted = 0;
        }

        /** Drops all shell cells and counters; the current eye/settings are kept. */
        public void clear() {
            seen.clear();
            queue.clear();
            predicted = 0;
        }

        /**
         * Queues an already visible cell (typically a one-cell skirt around a
         * corner) as a starting point for shell expansion. It is not counted
         * as a predicted cell and is not revealed again.
         */
        public void track(int x, int y, int z) {
            if (!settings.enabled()) {
                return;
            }
            long key = key(x, y, z);
            if (seen.add(key)) {
                queue.addLast(key);
            }
        }

        /**
         * Adds hidden open neighbours of a visible core cell to the shell.
         *
         * @return true when at least one neighbour was added
         */
        public boolean seed(Target target, int x, int y, int z) {
            if (!settings.enabled() || predicted >= settings.maxCells()) {
                return false;
            }
            if (!withinEyeRadius(x, y, z)) {
                return false;
            }
            boolean added = false;
            for (int face = 0; face < 6; face++) {
                int nx = x + DX[face];
                int ny = y + DY[face];
                int nz = z + DZ[face];
                if (ny < minY || ny >= maxY || !withinEyeRadius(nx, ny, nz)) {
                    continue;
                }
                if (!target.isCandidate(nx, ny, nz)) {
                    continue;
                }
                long nk = key(nx, ny, nz);
                if (!seen.add(nk)) {
                    continue;
                }
                target.reveal(nx, ny, nz);
                queue.addLast(nk);
                predicted++;
                added = true;
                if (predicted >= settings.maxCells()) {
                    break;
                }
            }
            return added;
        }

        /**
         * Expands the shell from the cells queued by {@link #seed} and
         * {@link #track}. The queue is consumed and cleared; the seen set is
         * kept so a repeated call in the same pass cannot reveal new cells.
         *
         * @return number of newly predicted cells revealed by this call
         */
        public int expand(Target target) {
            if (!settings.enabled()) {
                queue.clear();
                return 0;
            }
            int before = predicted;
            for (int depth = 1; depth < settings.depth() && !queue.isEmpty()
                    && predicted < settings.maxCells(); depth++) {
                int layer = queue.size();
                for (int i = 0; i < layer && predicted < settings.maxCells(); i++) {
                    long cell = queue.pollFirst();
                    int x = unpackX(cell);
                    int y = unpackY(cell);
                    int z = unpackZ(cell);
                    for (int face = 0; face < 6; face++) {
                        int nx = x + DX[face];
                        int ny = y + DY[face];
                        int nz = z + DZ[face];
                        if (ny < minY || ny >= maxY || !withinEyeRadius(nx, ny, nz)) {
                            continue;
                        }
                        if (!target.isCandidate(nx, ny, nz)) {
                            continue;
                        }
                        long nk = key(nx, ny, nz);
                        if (!seen.add(nk)) {
                            continue;
                        }
                        target.reveal(nx, ny, nz);
                        queue.addLast(nk);
                        predicted++;
                        if (predicted >= settings.maxCells()) {
                            break;
                        }
                    }
                }
            }
            queue.clear();
            return predicted - before;
        }

        /** Number of cells predicted by the current shell. */
        public int predicted() {
            return predicted;
        }

        public PredictionSettings settings() {
            return settings;
        }

        private boolean withinEyeRadius(int x, int y, int z) {
            double dx = x + 0.5 - eyeX;
            double dy = y + 0.5 - eyeY;
            double dz = z + 0.5 - eyeZ;
            return dx * dx + dy * dy + dz * dz <= eyeRadiusSq;
        }
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | ((y + 2048) & 0xFFF);
    }

    private static int unpackX(long key) {
        return (int) (key >> 38);
    }

    private static int unpackY(long key) {
        return (int) (key & 0xFFF) - 2048;
    }

    private static int unpackZ(long key) {
        return (int) ((key << 26) >> 38);
    }
}
