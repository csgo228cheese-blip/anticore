package dev.serverdev.vision.core.visibility;

import dev.serverdev.vision.core.block.BlockFlags;
import dev.serverdev.vision.core.prediction.PredictionSettings;
import dev.serverdev.vision.core.ray.RayDirections;
import dev.serverdev.vision.core.world.VoxelWorld;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpaceVisibilityTest {
    private static final byte AIR = 0;
    private static final byte SOLID = 1;
    private static final byte MEDIA = 2;
    private static final byte LAVA = 3;

    private static final class GridWorld implements VoxelWorld {
        final int sizeX;
        final int sizeY;
        final int sizeZ;
        final int surfaceY;
        final java.util.function.IntBinaryOperator surfaceFn;
        final byte[] cells;
        final Set<Long> unloaded = new HashSet<>();
        boolean bounded;

        @Override
        public Probe probe() {
            Probe delegate = VoxelWorld.super.probe();
            if (!bounded) return delegate;
            return new Probe() {
                public int flags(int x, int y, int z) { return delegate.flags(x, y, z); }
                public boolean occluding(int x, int y, int z) { return delegate.occluding(x, y, z); }
                public int surfaceY(int x, int z) { return delegate.surfaceY(x, z); }
                public boolean loaded(int x, int z) { return delegate.loaded(x, z); }
                public int chunkCeiling(int x, int z) { return surfaceY(x, z); }
            };
        }

        GridWorld(int sizeX, int sizeY, int sizeZ, int surfaceY) {
            this(sizeX, sizeY, sizeZ, surfaceY, (x, z) -> surfaceY);
        }

        GridWorld(int sizeX, int sizeY, int sizeZ, int surfaceY,
                  java.util.function.IntBinaryOperator surfaceFn) {
            this.sizeX = sizeX;
            this.sizeY = sizeY;
            this.sizeZ = sizeZ;
            this.surfaceY = surfaceY;
            this.surfaceFn = surfaceFn;
            this.cells = new byte[sizeX * sizeY * sizeZ];
        }

        private int index(int x, int y, int z) {
            return (x * sizeY + y) * sizeZ + z;
        }

        private boolean inside(int x, int y, int z) {
            return x >= 0 && x < sizeX && y >= 0 && y < sizeY && z >= 0 && z < sizeZ;
        }

        void set(int x, int y, int z, byte value) {
            cells[index(x, y, z)] = value;
        }

        void solid(int x, int y, int z) {
            set(x, y, z, SOLID);
        }

        void media(int x, int y, int z) {
            set(x, y, z, MEDIA);
        }

        void lava(int x, int y, int z) {
            set(x, y, z, LAVA);
        }

        void unloadChunk(int chunkX, int chunkZ) {
            unloaded.add(chunkKey(chunkX, chunkZ));
        }

        private static long chunkKey(int cx, int cz) {
            return ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
        }

        @Override
        public int minHeight() {
            return 0;
        }

        @Override
        public int maxHeight() {
            return sizeY;
        }

        @Override
        public int flags(int x, int y, int z) {
            if (!inside(x, y, z)) {
                return BlockFlags.OCCLUDING;
            }
            if (unloaded.contains(chunkKey(x >> 4, z >> 4))) {
                return BlockFlags.OCCLUDING;
            }
            return switch (cells[index(x, y, z)]) {
                case SOLID -> BlockFlags.OCCLUDING;
                case MEDIA -> BlockFlags.VISIBLE_MEDIA;
                case LAVA -> BlockFlags.VISIBLE_MEDIA | BlockFlags.LIQUID;
                default -> BlockFlags.AIR;
            };
        }

        @Override
        public int surfaceY(int x, int z) {
            if (x < 0 || x >= sizeX || z < 0 || z >= sizeZ) {
                return -1;
            }
            return surfaceFn.applyAsInt(x, z);
        }

        @Override
        public boolean isChunkLoaded(int x, int z) {
            if (x < 0 || x >= sizeX || z < 0 || z >= sizeZ) {
                return false;
            }
            return !unloaded.contains(chunkKey(x >> 4, z >> 4));
        }
    }

    private static final double EYE_X = 16.5;
    private static final double EYE_Y = 16.62;
    private static final double EYE_Z = 16.5;

    private static SpaceVisibility.Result runToCompletion(VoxelWorld world, SpaceVisibility.State state,
                                                          double eyeX, double eyeY, double eyeZ,
                                                          double[] rays, int rayCount) {
        SpaceVisibility.Result result;
        int guard = 0;
        do {
            long deadline = System.nanoTime() + 200_000_000L;
            result = SpaceVisibility.expand(world, state, eyeX, eyeY, eyeZ, deadline,
                    250_000, rays, rayCount, 256.0, 2.0);
            guard++;
        } while (result.incomplete() && guard < 10_000);
        assertFalse(result.incomplete(), "pass did not complete");
        return result;
    }

    private static SpaceVisibility.Result runToCompletion(VoxelWorld world, SpaceVisibility.State state,
                                                          double eyeX, double eyeY, double eyeZ,
                                                          PredictionSettings prediction) {
        SpaceVisibility.Result result;
        int guard = 0;
        do {
            long deadline = System.nanoTime() + 200_000_000L;
            result = SpaceVisibility.expand(world, state, eyeX, eyeY, eyeZ, deadline,
                    250_000, null, 0, 256.0, 2.0, SpaceVisibility.DEFAULT_MAX_SECTIONS, prediction);
            guard++;
        } while (result.incomplete() && guard < 10_000);
        assertFalse(result.incomplete(), "pass did not complete");
        return result;
    }

    private static SpaceVisibility.Result runToCompletion(VoxelWorld world, SpaceVisibility.State state,
                                                          double eyeX, double eyeY, double eyeZ,
                                                          double rayDistance) {
        SpaceVisibility.Result result;
        int guard = 0;
        do {
            long deadline = System.nanoTime() + 200_000_000L;
            result = SpaceVisibility.expand(world, state, eyeX, eyeY, eyeZ, deadline,
                    250_000, null, 0, rayDistance, 2.0);
            guard++;
        } while (result.incomplete() && guard < 10_000);
        assertFalse(result.incomplete(), "pass did not complete");
        return result;
    }

    private static PlayerVisibility visibilityOf(SpaceVisibility.Result result) {
        PlayerVisibility visibility = new PlayerVisibility(java.util.UUID.randomUUID());
        visibility.publish(result.masks(), 0, 0, 0, 0, 0);
        return visibility;
    }

    private static int totalBits(SpaceVisibility.Result result) {
        int bits = 0;
        for (long[] mask : result.masks().values()) {
            for (long word : mask) {
                bits += Long.bitCount(word);
            }
        }
        return bits;
    }

    @Test
    void fillsVisibleVolumeAndMarksEyeAndFeet() {
        GridWorld world = new GridWorld(33, 33, 33, 31);
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result = runToCompletion(world, state, EYE_X, EYE_Y, EYE_Z, null, 0);
        PlayerVisibility visibility = visibilityOf(result);

        assertTrue(visibility.isVisible(16, 16, 16), "eye cell");
        assertTrue(visibility.isVisible(16, 15, 16), "feet cell");
        assertTrue(visibility.isVisible(1, 1, 1), "far corner inside hideable volume");
        assertTrue(visibility.isVisible(16, 31, 16), "cell at surface");
        assertFalse(visibility.isVisible(16, 32, 16), "air above surface stays protected");
        // Every underground cell is visible: the gaps between any sampling
        // rays must be filled, not just the ray lines.
        assertEquals(33 * 32 * 33, totalBits(result));
    }

    @Test
    void wallFacesAreVisibleAcrossTheWholeLoadedViewDistance() {
        GridWorld world = new GridWorld(320, 33, 33, 31);
        for (int x = 0; x < 320; x++) {
            for (int y = 0; y <= 31; y++) {
                for (int z = 0; z < 33; z++) {
                    world.solid(x, y, z);
                }
            }
        }
        for (int x = 10; x <= 310; x++) {
            world.set(x, 16, 16, AIR);
        }
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result = runToCompletion(world, state, 10.5, 16.62, 16.5, 512.0);
        PlayerVisibility visibility = visibilityOf(result);

        assertTrue(visibility.isVisible(300, 16, 16), "far tunnel air is visible");
        assertTrue(visibility.isVisible(300, 16, 15),
                "a far wall face (the cell AntiXray restores an ore from) is visible");
        assertTrue(visibility.isVisible(300, 17, 16), "far floor/ceiling faces are visible");
    }

    @Test
    void wallBlocksEverythingBehindIt() {
        GridWorld world = new GridWorld(33, 33, 33, 31);
        for (int y = 0; y <= 31; y++) {
            for (int z = 0; z < 33; z++) {
                world.solid(20, y, z);
            }
        }
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result = runToCompletion(world, state, 10.5, 16.62, 16.5, null, 0);
        PlayerVisibility visibility = visibilityOf(result);

        assertTrue(visibility.isVisible(10, 16, 16));
        assertTrue(visibility.isVisible(19, 16, 16), "cell next to wall");
        assertTrue(visibility.isVisible(20, 16, 16), "wall face is exposed and marked");
        assertFalse(visibility.isVisible(21, 16, 16), "cell behind wall must stay hidden");
        assertFalse(visibility.isVisible(28, 16, 16), "far cell behind wall must stay hidden");
        assertFalse(visibility.isVisible(21, 5, 5), "cave behind wall must stay hidden");
    }

    @Test
    void closedCornerDoesNotLeak() {
        GridWorld world = new GridWorld(33, 33, 33, 31);
        for (int y = 0; y <= 31; y++) {
            for (int z = 0; z < 33; z++) {
                world.solid(12, y, z);
            }
            for (int x = 0; x < 33; x++) {
                world.solid(x, y, 12);
            }
        }
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result = runToCompletion(world, state, 10.5, 16.62, 10.5, null, 0);
        PlayerVisibility visibility = visibilityOf(result);

        assertTrue(visibility.isVisible(11, 16, 11));
        assertFalse(visibility.isVisible(13, 16, 13), "diagonal corner must not leak");
        assertFalse(visibility.isVisible(13, 16, 10), "behind wall");
        assertFalse(visibility.isVisible(10, 16, 13), "behind wall");
    }

    @Test
    void mediaIsVisibleAndTraversed() {
        GridWorld world = new GridWorld(33, 33, 33, 31);
        for (int y = 0; y <= 31; y++) {
            for (int z = 0; z < 33; z++) {
                world.media(12, y, z);
            }
        }
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result = runToCompletion(world, state, 10.5, 16.62, 16.5, null, 0);
        PlayerVisibility visibility = visibilityOf(result);

        assertTrue(visibility.isVisible(12, 16, 16), "glass/water face stays visible");
        assertTrue(visibility.isVisible(13, 16, 16), "visible through non-occluding media");
        assertTrue(visibility.isVisible(20, 16, 16));
    }

    @Test
    void resumesAcrossBudgetedPassesWithSameResult() {
        GridWorld full = new GridWorld(33, 33, 33, 31);
        SpaceVisibility.Result expected = runToCompletion(full, new SpaceVisibility.State(),
                EYE_X, EYE_Y, EYE_Z, null, 0);

        GridWorld world = new GridWorld(33, 33, 33, 31);
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result = null;
        int passes = 0;
        boolean sawIncomplete = false;
        do {
            long deadline = System.nanoTime() + 100_000L;
            result = SpaceVisibility.expand(world, state, EYE_X, EYE_Y, EYE_Z, deadline,
                    250_000, null, 0, 256.0, 2.0);
            sawIncomplete |= result.incomplete();
            passes++;
        } while (result.incomplete() && passes < 100_000);
        assertTrue(sawIncomplete, "tiny budget must split the pass");
        assertFalse(result.incomplete());
        assertEquals(totalBits(expected), totalBits(result));
    }

    @Test
    void capsExploredSections() {
        GridWorld world = new GridWorld(64, 33, 64, 31);
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result;
        int guard = 0;
        do {
            long deadline = System.nanoTime() + 200_000_000L;
            result = SpaceVisibility.expand(world, state, EYE_X, EYE_Y, EYE_Z, deadline,
                    250_000, null, 0, 256.0, 2.0, 2);
            guard++;
        } while (result.incomplete() && guard < 10_000);
        assertFalse(result.incomplete(), "pass did not complete");
        assertTrue(result.masks().size() <= 2, "explored sections exceed the cap");
        assertEquals(result.masks().size(), state.exploredSections());
        assertTrue(result.changedSections().length > 0, "evicted sections must be reported changed");
    }

    @Test
    void chunkArrivalRestartsCompletedPass() {
        GridWorld world = new GridWorld(48, 33, 48, 31);
        world.unloadChunk(2, 2);
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result first = runToCompletion(world, state, EYE_X, EYE_Y, EYE_Z, null, 0);
        assertFalse(visibilityOf(first).isVisible(40, 16, 40), "unloaded chunk is not visible");

        world.unloaded.clear();
        state.chunkLoaded();
        SpaceVisibility.Result second = runToCompletion(world, state, EYE_X, EYE_Y, EYE_Z, null, 0);
        assertTrue(visibilityOf(second).isVisible(40, 16, 40), "loaded chunk becomes visible");
    }

    @Test
    void openingBlockRevealsHiddenAreaAndClosingClearsCell() {
        GridWorld world = new GridWorld(33, 33, 33, 31);
        for (int y = 0; y <= 31; y++) {
            for (int z = 0; z < 33; z++) {
                world.solid(20, y, z);
            }
        }
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result first = runToCompletion(world, state, 10.5, 16.62, 16.5, null, 0);
        assertFalse(visibilityOf(first).isVisible(21, 16, 16));

        world.set(20, 16, 16, AIR);
        state.blockChanged(20, 16, 16);
        SpaceVisibility.Result opened = runToCompletion(world, state, 10.5, 16.62, 16.5, null, 0);
        PlayerVisibility afterOpen = visibilityOf(opened);
        assertTrue(afterOpen.isVisible(21, 16, 16), "opening reveals the cell behind it");

        world.solid(21, 16, 16);
        state.blockChanged(21, 16, 16);
        SpaceVisibility.Result closed = runToCompletion(world, state, 10.5, 16.62, 16.5, null, 0);
        assertTrue(visibilityOf(closed).isVisible(21, 16, 16),
                "a block placed into revealed air stays visible");
    }

    @Test
    void blockEditsDuringAnUnfinishedPassDoNotStarveIt() {
        GridWorld world = new GridWorld(33, 33, 33, 31);
        SpaceVisibility.State state = new SpaceVisibility.State();
        boolean completed = false;
        for (int i = 0; i < 2000 && !completed; i++) {
            int x = 2 + (i % 12);
            int y = 2 + ((i / 12) % 12);
            world.set(x, y, 16, (i & 1) == 0 ? AIR : SOLID);
            state.blockChanged(x, y, 16);
            SpaceVisibility.Result result = SpaceVisibility.expand(world, state, EYE_X, EYE_Y, EYE_Z,
                    System.nanoTime() + 200_000_000L, 32, null, 0, 256.0, 2.0);
            completed = result.passComplete();
        }
        assertTrue(completed, "continuous block edits must not prevent a pass from completing");
    }

    @Test
    void skirtDoesNotCreepBehindThickWallAcrossSmallMoves() {
        GridWorld world = new GridWorld(33, 33, 33, 31);
        for (int x = 12; x <= 20; x++) {
            for (int y = 0; y <= 31; y++) {
                for (int z = 0; z < 33; z++) {
                    world.solid(x, y, z);
                }
            }
        }
        SpaceVisibility.State state = new SpaceVisibility.State();
        runToCompletion(world, state, 8.5, 16.62, 16.5, null, 0);
        // Repeated small eye nudges restart the pass; old skirt cells are not
        // allowed to seed deeper expansion into the wall's shadow.
        for (int i = 0; i < 12; i++) {
            double dz = (i & 1) == 0 ? 1.0 : -1.0;
            runToCompletion(world, state, 8.5, 16.62, 16.5 + dz, null, 0);
        }
        PlayerVisibility visibility = visibilityOf(runToCompletion(world, state, 8.5, 16.62, 16.5, null, 0));
        assertFalse(visibility.isVisible(22, 16, 10), "skirt must not creep into wall shadow");
        assertFalse(visibility.isVisible(22, 10, 16), "skirt must not creep into wall shadow");
    }

    @Test
    void penetrationRevealsBehindAThinColumnButNotSealedRoom() {
        GridWorld world = new GridWorld(40, 33, 33, 31);
        // A 1x1 mineshaft-style column in the middle of the room.
        for (int y = 0; y <= 31; y++) {
            world.solid(12, y, 16);
        }
        // A sealed stone box inside the room (different space).
        for (int x = 20; x <= 26; x++) {
            for (int y = 10; y <= 18; y++) {
                for (int z = 20; z <= 26; z++) {
                    boolean shell = x == 20 || x == 26 || y == 10 || y == 18 || z == 20 || z == 26;
                    if (shell) {
                        world.solid(x, y, z);
                    }
                }
            }
        }
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result = runToCompletion(world, state, 8.5, 16.62, 16.5, null, 0);
        PlayerVisibility visibility = visibilityOf(result);
        assertTrue(visibility.isVisible(14, 16, 16),
                "the space directly behind a thin column is revealed");
        assertTrue(visibility.isVisible(20, 16, 16),
                "line of sight passes through a thin column and reaches the room");
        assertFalse(visibility.isVisible(23, 14, 23),
                "air in a sealed room behind real walls must stay hidden");
    }

    @Test
    void thickWallIsNotPenetrated() {
        GridWorld world = new GridWorld(40, 33, 33, 31);
        for (int x = 12; x <= 18; x++) {
            for (int y = 0; y <= 31; y++) {
                for (int z = 0; z < 33; z++) {
                    world.solid(x, y, z);
                }
            }
        }
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result = runToCompletion(world, state, 8.5, 16.62, 16.5, null, 0);
        PlayerVisibility visibility = visibilityOf(result);
        assertFalse(visibility.isVisible(20, 16, 16),
                "a seven-block-thick wall must still block sight");
    }

    @Test
    void predictionRevealsTheCornerAheadOfLineOfSight() {
        GridWorld world = new GridWorld(40, 33, 33, 31);
        // Small room so the prediction budget is spent on this corner.
        for (int x = 0; x < 40; x++) {
            for (int y = 0; y < 33; y++) {
                for (int z = 0; z < 33; z++) {
                    world.solid(x, y, z);
                }
            }
        }
        for (int x = 0; x <= 25; x++) {
            for (int y = 14; y <= 18; y++) {
                for (int z = 4; z <= 18; z++) {
                    world.set(x, y, z, AIR);
                }
            }
        }
        // Wall with a doorway; the room behind wraps around a corner.
        for (int y = 14; y <= 18; y++) {
            for (int z = 4; z <= 18; z++) {
                if (!(y == 16 && z == 16)) {
                    world.solid(12, y, z);
                }
            }
        }
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result = runToCompletion(world, state, 8.5, 16.62, 16.5, null, 0);
        PlayerVisibility visibility = visibilityOf(result);
        assertTrue(visibility.isVisible(13, 16, 4),
                "the deeper default shell reaches around the corner");

        SpaceVisibility.State shallowState = new SpaceVisibility.State();
        SpaceVisibility.Result shallow = runToCompletion(world, shallowState, 8.5, 16.62, 16.5,
                new PredictionSettings(true, 10, 48.0, 12288));
        PlayerVisibility shallowVisibility = visibilityOf(shallow);
        assertTrue(shallowVisibility.isVisible(13, 16, 6),
                "a shallow shell still reveals the immediate corner");
        assertFalse(shallowVisibility.isVisible(13, 16, 4),
                "the shell obeys its configured depth");
    }

    @Test
    void mergeMediaAddsLookAheadCellsWithoutSeedingLaterPasses() {
        GridWorld world = new GridWorld(48, 33, 33, 31);
        for (int x = 0; x < 48; x++) {
            for (int y = 0; y < 33; y++) {
                for (int z = 0; z < 33; z++) {
                    world.solid(x, y, z);
                }
            }
        }
        // Room A (visible from the current eye), wall, room B (future eye),
        // wall, room C (must stay hidden even after room B is merged).
        for (int x = 5; x <= 10; x++) {
            for (int y = 14; y <= 18; y++) {
                for (int z = 14; z <= 18; z++) {
                    world.set(x, y, z, AIR);
                }
            }
        }
        for (int x = 19; x <= 26; x++) {
            for (int y = 14; y <= 18; y++) {
                for (int z = 14; z <= 18; z++) {
                    world.set(x, y, z, AIR);
                }
            }
        }
        for (int x = 35; x <= 40; x++) {
            for (int y = 14; y <= 18; y++) {
                for (int z = 14; z <= 18; z++) {
                    world.set(x, y, z, AIR);
                }
            }
        }
        PredictionSettings noShell = new PredictionSettings(false, 10, 48.0, 12288);
        SpaceVisibility.State main = new SpaceVisibility.State();
        SpaceVisibility.Result base = runToCompletion(world, main, 7.5, 16.62, 16.5, noShell);
        PlayerVisibility before = visibilityOf(base);
        assertTrue(before.isVisible(7, 16, 16));
        assertFalse(before.isVisible(24, 16, 16), "room B starts hidden");
        assertFalse(before.isVisible(37, 16, 16), "room C starts hidden");

        SpaceVisibility.State ahead = new SpaceVisibility.State();
        SpaceVisibility.Result future = runToCompletion(world, ahead, 24.5, 16.62, 16.5, noShell);
        SpaceVisibility.Result merged = SpaceVisibility.mergeMedia(main, base, future.masks());
        PlayerVisibility afterMerge = visibilityOf(merged);
        assertTrue(afterMerge.isVisible(24, 16, 16), "look-ahead media reaches the future room");
        assertFalse(afterMerge.isVisible(37, 16, 16), "look-ahead pass must not see through real walls");
        assertFalse(merged.cacheable(), "a velocity-dependent merge must not be cached");
        assertTrue(merged.changedSections().length > 0, "merged sections must be reported changed");

        SpaceVisibility.Result next = runToCompletion(world, main, 7.5, 16.62, 16.5, noShell);
        PlayerVisibility after = visibilityOf(next);
        assertTrue(after.isVisible(24, 16, 16), "merged media persists in the explored snapshot");
        assertFalse(after.isVisible(37, 16, 16),
                "merged media must not seed expansion into a hidden room behind it");
    }

    @Test
    void surfaceEntranceAboveEyeIsRevealed() {
        // A tunnel mouth in a hill above the player's eye level. The eye is in
        // the open valley (surface 20), the hill surface is 28 and the mouth
        // is at y=24..26. A ray fan that skips upward directions never enters
        // the mouth, so the entrance renders as a wall until the player is on
        // top of it.
        int hillMinX = 14;
        int hillMaxX = 24;
        int hillMinZ = 8;
        int hillMaxZ = 24;
        GridWorld world = new GridWorld(48, 36, 33, 20,
                (x, z) -> x >= hillMinX && x <= hillMaxX && z >= hillMinZ && z <= hillMaxZ ? 28 : 20);
        for (int x = hillMinX; x <= hillMaxX; x++) {
            for (int z = hillMinZ; z <= hillMaxZ; z++) {
                for (int y = 0; y <= 28; y++) {
                    world.solid(x, y, z);
                }
            }
        }
        for (int x = hillMinX; x <= hillMaxX - 1; x++) {
            for (int y = 24; y <= 26; y++) {
                for (int z = 15; z <= 17; z++) {
                    world.set(x, y, z, AIR);
                }
            }
        }
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result = runToCompletion(world, state, 8.5, 21.62, 16.5,
                RayDirections.fibonacci(4096), 4096);
        PlayerVisibility visibility = visibilityOf(result);
        assertTrue(visibility.isVisible(16, 25, 16),
                "a visible tunnel entrance above the eye must reveal the tunnel behind it");
        assertTrue(visibility.isVisible(20, 25, 16),
                "the tunnel interior along the line of sight is revealed");
    }

    @Test
    void liquidOnlyRevealsVisibleCellsNotTheWholeConnectedBody() {
        GridWorld world = new GridWorld(33, 33, 33, 31);
        for (int y = 0; y <= 31; y++) {
            for (int z = 0; z < 33; z++) {
                if (!(y == 16 && z == 16)) {
                    world.solid(12, y, z);
                }
            }
        }
        for (int x = 13; x <= 15; x++) {
            for (int z = 14; z <= 18; z++) {
                world.lava(x, 16, z);
            }
        }
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result = runToCompletion(world, state, 8.5, 16.62, 16.5, null, 0);
        PlayerVisibility visibility = visibilityOf(result);

        assertTrue(visibility.isVisible(13, 16, 16), "lava seen through the hole");
        assertFalse(visibility.isVisible(15, 16, 14),
                "connected liquid behind the wall must stay hidden");
        assertFalse(visibility.isVisible(13, 16, 18),
                "far liquid corner in the flooded shaft must stay hidden");
    }

    @Test
    void exploredVolumeSurvivesEyeMoveIntoAnotherRoom() {
        GridWorld world = new GridWorld(33, 33, 33, 31);
        for (int y = 0; y <= 31; y++) {
            for (int z = 0; z < 33; z++) {
                world.solid(16, y, z);
            }
        }
        SpaceVisibility.State state = new SpaceVisibility.State();
        runToCompletion(world, state, 8.5, 16.62, 16.5, null, 0);
        SpaceVisibility.Result moved = runToCompletion(world, state, 24.5, 16.62, 16.5, null, 0);
        PlayerVisibility visibility = visibilityOf(moved);

        assertTrue(visibility.isVisible(8, 16, 16), "explored room stays revealed");
        assertFalse(moved.cacheable(), "a state that moved its eye must not be shared as a fresh snapshot");
        assertTrue(visibility.isVisible(24, 16, 16), "new room is revealed from the new eye");
    }

    @Test
    void aboveGroundEyeUsesRaysToSeedUndergroundVolume() {
        GridWorld world = new GridWorld(33, 33, 40, 10);
        double[] rays = RayDirections.fibonacci(2048);
        SpaceVisibility.State state = new SpaceVisibility.State();
        SpaceVisibility.Result result = runToCompletion(world, state, 16.5, 20.0, 16.5, rays, 2048);
        PlayerVisibility visibility = visibilityOf(result);

        assertFalse(visibility.isVisible(16, 20, 16), "above-surface air is never marked");
        assertTrue(visibility.isVisible(16, 10, 16), "underground volume seeded through rays");
        assertTrue(visibility.isVisible(5, 5, 5), "far underground cell filled between ray seeds");
    }

    @Test
    void terrainBoundPreservesCrossChunkCliffsAndFloorFaces() {
        var world = new GridWorld(48, 32, 48, 25, (x,z) -> x < 16 || x >= 32 || z < 16 || z >= 32 ? 25 : 8);
        for (int x = 0; x < 48; x++) {
            for (int z = 0; z < 48; z++) {
                for (int y = 0; y <= world.surfaceY(x,z); y++) world.solid(x,y,z);
            }
        }
        double[] rays = RayDirections.fibonacci(2048);
        var original = runToCompletion(world, new SpaceVisibility.State(), 22.5, 11.6, 25.5, rays, 2048);
        world.bounded = true;
        var fast = runToCompletion(world, new SpaceVisibility.State(), 22.5, 11.6, 25.5, rays, 2048);
        assertFalse(original.masks().isEmpty());
        assertEquals(original.masks().keySet(), fast.masks().keySet());
        original.masks().forEach((key, mask) ->
                org.junit.jupiter.api.Assertions.assertArrayEquals(mask, fast.masks().get(key)));
    }

    @Test
    void rewalkingAnUnchangedRoomKeepsSnapshotArrays() {
        GridWorld world = new GridWorld(12, 6, 12, 5);
        var state = new SpaceVisibility.State();
        var first = runToCompletion(world, state, 3.5, 2.5, 3.5, null, 0);
        var second = runToCompletion(world, state, 7.5, 2.5, 3.5, null, 0);
        assertFalse(first.masks().isEmpty());
        assertEquals(0, second.changedSections().length);
        first.masks().forEach((key, mask) ->
                org.junit.jupiter.api.Assertions.assertSame(mask, second.masks().get(key)));
    }
}
