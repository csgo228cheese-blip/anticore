package dev.serverdev.vision.core.occlusion;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OcclusionCoreTest {
    private static OcclusionSource emptySource() {
        Map<Long, SectionMask> sections = new HashMap<>();
        return (sx, sy, sz) -> sections.getOrDefault(key(sx, sy, sz), SectionMask.EMPTY);
    }

    private static long key(int x, int y, int z) {
        return (((long) x) << 42) ^ (((long) z) << 21) ^ (y & 0x1FFFFF);
    }

    @Test
    void emptySourceHasLineOfSight() {
        OcclusionSource source = emptySource();
        assertTrue(RayCaster.isClear(source, 0.5, 0.5, 0.5, 8.5, 0.5, 0.5));
        assertEquals(-1.0, RayCaster.trace(source, 0.5, 0.5, 0.5, 8.5, 0.5, 0.5));
    }

    @Test
    void fullCubeBlocksTheRay() {
        long[] bits = new long[64];
        bits[SectionMask.index(3, 0, 0) >>> 6] |= 1L << (SectionMask.index(3, 0, 0) & 63);
        SectionMask mask = new SectionMask(bits, null, null);
        OcclusionSource source = (sx, sy, sz) -> (sx == 0 && sy == 0 && sz == 0) ? mask : SectionMask.EMPTY;
        assertFalse(RayCaster.isClear(source, 0.5, 0.5, 0.5, 8.5, 0.5, 0.5));
        assertTrue(RayCaster.trace(source, 0.5, 0.5, 0.5, 8.5, 0.5, 0.5) >= 0.0);
    }

    @Test
    void incrementalBlockUpdateAddsAndRemovesFullCubes() {
        SectionMask empty = new SectionMask(null, null, null);
        int index = SectionMask.index(2, 3, 4);
        SectionMask full = empty.withBlock(index, true, null);
        assertTrue(full.isFull(index));
        assertFalse(empty.isFull(index));

        SectionMask cleared = full.withBlock(index, false, null);
        assertFalse(cleared.isFull(index));

        SectionMask partial = empty.withBlock(index, false,
                new VoxelBox[]{new VoxelBox(0.0, 0.0, 0.0, 1.0, 0.5, 1.0)});
        assertEquals(1, partial.partialCount());
        assertFalse(partial.isFull(index));
        assertTrue(partial.partial(index) != null);

        SectionMask replaced = partial.withBlock(index, true, null);
        assertEquals(0, replaced.partialCount());
        assertTrue(replaced.isFull(index));
    }

    @Test
    void sameCellOccluderBlocksRay() {
        SectionMask full = new SectionMask(null, null, null).withBlock(SectionMask.index(0, 0, 0), true, null);
        OcclusionSource source = (sx, sy, sz) -> (sx == 0 && sy == 0 && sz == 0) ? full : SectionMask.EMPTY;
        assertTrue(RayCaster.trace(source, 0.1, 0.5, 0.5, 0.9, 0.5, 0.5) >= 0.0);
        assertEquals(-1.0, RayCaster.trace(source, 0.1, 0.5, 0.5, 0.9, 0.5, 0.5, false));
    }

    @Test
    void partialOccluderInEndCellBlocksRay() {
        int idx = SectionMask.index(1, 0, 0);
        SectionMask partial = new SectionMask(new long[64], new int[]{idx},
                new VoxelBox[][]{{new VoxelBox(0.0, 0.0, 0.0, 0.3, 1.0, 1.0)}});
        OcclusionSource source = (sx, sy, sz) -> (sx == 0 && sy == 0 && sz == 0) ? partial : SectionMask.EMPTY;
        assertTrue(RayCaster.trace(source, 0.5, 0.5, 0.5, 1.5, 0.5, 0.5) >= 0.0);
        assertEquals(-1.0, RayCaster.trace(source, 0.5, 0.5, 0.5, 1.5, 0.5, 0.5, false));
    }

    @Test
    void hitAtExactEndpointIsIgnored() {
        int idx = SectionMask.index(1, 0, 0);
        SectionMask partial = new SectionMask(new long[64], new int[]{idx},
                new VoxelBox[][]{{new VoxelBox(0.5, 0.0, 0.0, 1.0, 1.0, 1.0)}});
        OcclusionSource source = (sx, sy, sz) -> (sx == 0 && sy == 0 && sz == 0) ? partial : SectionMask.EMPTY;
        assertTrue(RayCaster.isClear(source, 0.5, 0.5, 0.5, 1.5, 0.5, 0.5));
    }

    @Test
    void lineOfSightTesterFindsPartialBoxGap() {
        SectionMask mask = new SectionMask(new long[64], new int[]{SectionMask.index(4, 0, 0)},
                new VoxelBox[][]{{new VoxelBox(0.0, 0.0, 0.0, 1.0, 0.5, 1.0)}});
        OcclusionSource source = (sx, sy, sz) -> (sx == 0 && sy == 0 && sz == 0) ? mask : SectionMask.EMPTY;
        assertTrue(LineOfSightTester.anySampleClear(source, 0.5, 0.5, 0.5, 0.4, 0.4, 0.4, 0.6, 0.6, 0.6) > 0);
        assertTrue(LineOfSightTester.isPointOccluded(source, 4.5, 0.25, 0.5));
        assertFalse(LineOfSightTester.isPointOccluded(source, 4.5, 0.75, 0.5));
    }

    @Test
    void fullWallStopsAfterOneRayButAnOpeningStillUsesTheSilhouette() {
        SectionMask wall = SectionMask.EMPTY;
        for (int y = 0; y < 4; y++) wall = wall.withBlock(SectionMask.index(5, y, 0), true, null);
        SectionMask solid = wall;
        SectionMask gap = wall.withBlock(SectionMask.index(5, 1, 0), false, null);
        assertEquals(-1, LineOfSightTester.anySampleClear((x,y,z) -> solid,
                0.5, 2.7, 0.5, 8, 0.1, 0.2, 8.6, 2.3, 0.8));
        assertTrue(LineOfSightTester.anySampleClear((x,y,z) -> gap,
                0.5, 2.7, 0.5, 8, 0.1, 0.2, 8.6, 2.3, 0.8) > 0);
    }

    @Test
    void strictSamplingAgreesWithEquivalentFullSizePartialBoxes() {
        java.util.Random random = new java.util.Random(12493);
        for (int run = 0; run < 500; run++) {
            SectionMask full = SectionMask.EMPTY, partial = SectionMask.EMPTY;
            for (int i = 0; i < 32; i++) {
                int index = SectionMask.index(4 + random.nextInt(6), random.nextInt(5), random.nextInt(5));
                full = full.withBlock(index, true, null);
                partial = partial.withBlock(index, false, new VoxelBox[]{VoxelBox.FULL});
            }
            double y = 0.5 + random.nextDouble() * 3, z = 0.5 + random.nextDouble() * 3;
            assertEquals(seesTarget(partial, y, z), seesTarget(full, y, z), "layout " + run);
        }
    }

    private boolean seesTarget(SectionMask mask, double eyeY, double eyeZ) {
        return LineOfSightTester.anySampleClear((x,y,z) -> mask,
                0.5, eyeY, eyeZ, 12, 1, 1.8, 12.6, 3, 2.4) > 0;
    }
}
