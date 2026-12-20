package dev.serverdev.vision.core.block;

import org.junit.jupiter.api.Test;

import java.util.function.IntUnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlockClassifierTest {
    @Test
    void cachedFlagsKeepTerrainAndWaterBits() {
        short[] cache = new short[16];
        IntUnaryOperator classifier = id -> BlockFlags.OCCLUDING | BlockFlags.LIQUID
                | BlockFlags.TERRAIN | BlockFlags.WATER;
        int first = BlockClassifier.cachedFlags(cache, 3, classifier);
        int cached = BlockClassifier.cachedFlags(cache, 3, id -> {
            throw new AssertionError("second call must hit the cache");
        });
        assertEquals(first, cached, "cache hit must match the first classification");
        assertTrue(BlockFlags.isTerrain(cached), "TERRAIN (bit 9) must survive the cache");
        assertTrue(BlockFlags.isWater(cached), "WATER (bit 8) must survive the cache");
        assertTrue(BlockFlags.isLiquid(cached));
    }

    @Test
    void naturalFillCandidatesAreFullSolidBlocksOnly() {
        assertTrue(BlockClassifier.isNaturalName("stone"));
        assertTrue(BlockClassifier.isNaturalName("deepslate"));
        assertTrue(BlockClassifier.isNaturalName("dripstone_block"));
        assertTrue(BlockClassifier.isNaturalName("red_terracotta"));
        assertFalse(BlockClassifier.isNaturalName("pointed_dripstone"),
                "a spike must never become a section fill material");
        assertFalse(BlockClassifier.isNaturalName("lava"));
        assertFalse(BlockClassifier.isNaturalName("water"));
        assertFalse(BlockClassifier.isNaturalName("glazed_terracotta"));
        assertFalse(BlockClassifier.isNaturalName("glowstone"));
    }

    @Test
    void pointedDripstoneAndOpeningsAreTransparent() {
        assertTrue(BlockClassifier.isTransparent(null, "pointed_dripstone"));
        assertTrue(BlockClassifier.isTransparent(null, "oak_trapdoor"));
        assertTrue(BlockClassifier.isTransparent(null, "oak_door"));
        assertFalse(BlockClassifier.isTransparent(null, "dripstone_block"),
                "the full solid dripstone block must stay opaque");
    }
}
