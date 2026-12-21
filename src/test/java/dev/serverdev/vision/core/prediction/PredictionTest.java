package dev.serverdev.vision.core.prediction;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PredictionTest {
    private static final class OpenTarget implements Prediction.Target {
        private final Set<Long> revealed = new HashSet<>();

        @Override
        public boolean isCandidate(int x, int y, int z) {
            return y >= 0 && y < 17 && !revealed.contains(key(x, y, z));
        }

        @Override
        public void reveal(int x, int y, int z) {
            revealed.add(key(x, y, z));
        }

        boolean visible(int x, int y, int z) {
            return revealed.contains(key(x, y, z));
        }
    }

    private static long key(int x, int y, int z) {
        return ((long) x << 40) ^ ((long) z << 20) ^ y;
    }

    @Test
    void expandsThroughOpenCellsUpToTheConfiguredDepth() {
        OpenTarget target = new OpenTarget();
        Prediction.Shell shell = new Prediction.Shell();
        shell.reset(new PredictionSettings(true, 4, 64.0, 10_000), 0, 17, 0.5, 8.5, 0.5);
        shell.track(0, 8, 0);

        shell.expand(target);

        assertTrue(target.visible(3, 8, 0), "depth 4 reaches three padded layers from a tracked cell");
        assertFalse(target.visible(4, 8, 0), "the shell must stop at the configured depth");
    }

    @Test
    void seedAddsHiddenNeighboursAndExpandsFromThem() {
        OpenTarget target = new OpenTarget();
        Prediction.Shell shell = new Prediction.Shell();
        shell.reset(new PredictionSettings(true, 3, 16.0, 10_000), 0, 17, 0.5, 8.5, 0.5);

        assertTrue(shell.seed(target, 0, 8, 0));
        assertTrue(target.visible(1, 8, 0), "a hidden neighbour is revealed immediately");
        assertEquals(6, shell.predicted(), "all six open neighbours are seeded");

        shell.expand(target);

        assertTrue(target.visible(3, 8, 0), "the shell continues from a seeded cell");
        assertFalse(target.visible(4, 8, 0), "the shell still obeys its depth");
    }

    @Test
    void respectsTheEyeRadiusAndCellBudget() {
        OpenTarget radiusTarget = new OpenTarget();
        Prediction.Shell radiusShell = new Prediction.Shell();
        radiusShell.reset(new PredictionSettings(true, 32, 8.0, 10_000), 0, 17, 0.5, 8.5, 0.5);
        radiusShell.track(0, 8, 0);
        radiusShell.expand(radiusTarget);
        assertTrue(radiusTarget.visible(8, 8, 0), "a cell at the eye radius is predicted");
        assertFalse(radiusTarget.visible(9, 8, 0), "a cell beyond the eye radius is not predicted");

        OpenTarget budgetTarget = new OpenTarget();
        Prediction.Shell budgetShell = new Prediction.Shell();
        budgetShell.reset(new PredictionSettings(true, 32, 64.0, 64), 0, 17, 0.5, 8.5, 0.5);
        budgetShell.track(0, 8, 0);
        budgetShell.expand(budgetTarget);
        assertEquals(64, budgetShell.predicted(), "the cell budget caps the shell");
    }

    @Test
    void disabledShellDoesNothing() {
        OpenTarget target = new OpenTarget();
        Prediction.Shell shell = new Prediction.Shell();
        shell.reset(new PredictionSettings(false, 10, 48.0, 1024), 0, 17, 0.5, 8.5, 0.5);

        assertFalse(shell.seed(target, 0, 8, 0));
        shell.track(0, 8, 0);
        assertEquals(0, shell.expand(target));
        assertFalse(target.visible(1, 8, 0));
    }

    @Test
    void supportsNegativeCoordinates() {
        OpenTarget target = new OpenTarget();
        Prediction.Shell shell = new Prediction.Shell();
        shell.reset(new PredictionSettings(true, 3, 64.0, 10_000), 0, 17, -4.5, 8.5, -2.5);
        shell.track(-5, 8, -3);

        shell.expand(target);

        assertTrue(target.visible(-4, 8, -3));
        assertTrue(target.visible(-3, 8, -3));
        assertFalse(target.visible(-2, 8, -3));
    }

    @Test
    void settingsClampUnsafeValues() {
        PredictionSettings low = new PredictionSettings(true, 0, 1.0, 1);
        assertEquals(1, low.depth());
        assertEquals(8.0, low.eyeRadius());
        assertEquals(64, low.maxCells());

        PredictionSettings high = new PredictionSettings(true, 99, 999.0, 999_999);
        assertEquals(32, high.depth());
        assertEquals(128.0, high.eyeRadius());
        assertEquals(65_536, high.maxCells());
    }
}