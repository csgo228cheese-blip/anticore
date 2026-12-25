package dev.serverdev.vision.core.prediction;

import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.world.VoxelWorld;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MovementLookAheadTest {
    @Test
    void samePredictionCellUsesFloorAcrossZero() {
        var eye = new MovementLookAhead.Eye(-0.2, 1.2, -2.0, 3.0);
        assertEquals(true, eye.sameCell(new MovementLookAhead.Eye(-0.9, 1.8, -1.5, 2.0)));
        assertEquals(false, eye.sameCell(new MovementLookAhead.Eye(0.1, 1.2, -2.0, 3.0)));
    }

    private static final class LookWorld implements VoxelWorld {
        private final Set<Long> solid = new HashSet<>();
        private final Set<Long> unloaded = new HashSet<>();

        void solid(int x, int y, int z) {
            solid.add(key(x, y, z));
        }

        void unload(int blockX, int blockZ) {
            unloaded.add(key(blockX & ~15, 0, blockZ & ~15));
        }

        @Override
        public int minHeight() {
            return 0;
        }

        @Override
        public int maxHeight() {
            return 64;
        }

        @Override
        public int flags(int x, int y, int z) {
            if (!isChunkLoaded(x, z)) {
                return BlockFlags.OCCLUDING;
            }
            return solid.contains(key(x, y, z)) ? BlockFlags.OCCLUDING : BlockFlags.AIR;
        }

        @Override
        public int surfaceY(int x, int z) {
            return 32;
        }

        @Override
        public boolean isChunkLoaded(int x, int z) {
            return !unloaded.contains(key(x & ~15, 0, z & ~15));
        }

        private static long key(int x, int y, int z) {
            return ((long) x << 40) ^ ((long) z << 20) ^ y;
        }
    }

    @Test
    void capsExtrapolationAtMaxBlocks() {
        LookWorld world = new LookWorld();
        MovementLookAhead.Eye eye = MovementLookAhead.predict(world, 0.5, 10.0, 0.5,
                1.0, 0.0, 0.0, 20, 5.0);
        assertEquals(5.5, eye.x(), 1e-9);
        assertEquals(5.0, eye.distance(), 1e-9);
    }

    @Test
    void backsOffWhenTheExtrapolatedEyeIsOccluded() {
        LookWorld world = new LookWorld();
        for (int x = 3; x <= 12; x++) {
            world.solid(x, 10, 0);
        }
        MovementLookAhead.Eye eye = MovementLookAhead.predict(world, 0.5, 10.0, 0.5,
                1.0, 0.0, 0.0, 10, 8.0);
        assertEquals(2.5, eye.x(), 1e-9);
        assertEquals(2.0, eye.distance(), 1e-9);
    }

    @Test
    void doesNotExtrapolateThroughAWallIntoOpenSpaceBehindIt() {
        LookWorld world = new LookWorld();
        for (int x = 2; x <= 12; x++) {
            for (int y = 9; y <= 11; y++) {
                world.solid(x, y, 0);
            }
        }
        assertNull(MovementLookAhead.predict(world, 0.5, 10.0, 0.5, 1.0, 0.0, 0.0, 10, 8.0),
                "a wall between the eye and the extrapolated cell blocks look-ahead");
    }

    @Test
    void stationaryOrUnloadedMovementDoesNotPredict() {
        LookWorld world = new LookWorld();
        assertNull(MovementLookAhead.predict(world, 0.5, 10.0, 0.5, 0.0, 0.0, 0.0, 15, 12.0));
        world.unload(0, 0);
        assertNull(MovementLookAhead.predict(world, 0.5, 10.0, 0.5, 1.0, 0.0, 0.0, 15, 12.0));
    }

    @Test
    void clipsAtTheFirstBarrierBetweenQuarterStepsInBothDirections() {
        for (int sign : new int[]{1, -1}) {
            LookWorld world = new LookWorld();
            world.solid(sign * 6, 10, 0);
            var eye = MovementLookAhead.predict(world, 0.5, 10.0, 0.5, sign, 0, 0, 15, 12);
            assertEquals(5.0, eye.distance(), 1e-8);
            assertEquals(0.5 + sign * 5, eye.x(), 1e-8);
        }
    }

    @Test
    void neverPredictsFromInsideASolidOrAcrossAnUnloadedChunk() {
        LookWorld world = new LookWorld();
        world.solid(0, 10, 0);
        assertNull(MovementLookAhead.predict(world, 0.5, 10, 0.5, 1, 0, 0, 15, 12));
        world.unload(16, 0);
        var eye = MovementLookAhead.predict(world, 8.5, 10, 0.5, 1, 0, 0, 15, 12);
        assertEquals(15.5, eye.x(), 1e-8);
    }

    @Test
    void handlesMixedSignDiagonalEndingOnVoxelEdge() {
        var eye = MovementLookAhead.predict(new LookWorld(), 1, 11, 0, -1, -1, 1, 1, 5);
        assertEquals(0, eye.x(), 1e-8);
        assertEquals(10, eye.y(), 1e-8);
        assertEquals(1, eye.z(), 1e-8);
    }
}
