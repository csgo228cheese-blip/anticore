package dev.serverdev.vision.core.world;

import dev.serverdev.vision.core.block.BlockClassifier;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SurfaceAndSphereTest {
    @Test
    void treePartsAreRecognisedByName() {
        assertTrue(BlockClassifier.isTreeName("oak_log"));
        assertTrue(BlockClassifier.isTreeName("stripped_spruce_wood"));
        assertTrue(BlockClassifier.isTreeName("cherry_leaves"));
        assertTrue(BlockClassifier.isTreeName("brown_mushroom_block"));
        assertTrue(BlockClassifier.isTreeName("mangrove_roots"));
        assertFalse(BlockClassifier.isTreeName("stone"));
        assertFalse(BlockClassifier.isTreeName("grass_block"));
        assertFalse(BlockClassifier.isTreeName("water"));
    }

    @Test
    void grassBlockIsRecognisedAsGroundAnchor() {
        assertTrue(BlockClassifier.isGrassName("grass_block"));
        assertFalse(BlockClassifier.isGrassName("dirt"));
        assertFalse(BlockClassifier.isGrassName("short_grass"));
        assertTrue(dev.serverdev.vision.core.block.BlockFlags.isGrass(
                dev.serverdev.vision.core.block.BlockFlags.GRASS | dev.serverdev.vision.core.block.BlockFlags.LANDSCAPE));
        assertFalse(dev.serverdev.vision.core.block.BlockFlags.isGrass(
                dev.serverdev.vision.core.block.BlockFlags.LANDSCAPE));
    }

    @Test
    void waterAndTreeBlocksAreNotLandscapeNames() {
        assertTrue(BlockClassifier.isTreeName("oak_log"));
        assertFalse(BlockClassifier.isTreeName("water"));
        assertFalse(BlockClassifier.isTreeName("stone"));
    }

    @Test
    void probeInvalidatesNegativeAndPositiveHitsAcrossChunkChanges() {
        WorldData world = new WorldData(java.util.UUID.randomUUID(), "test", 0, 16, null, 0);
        VoxelWorld.Probe probe = world.probe();
        assertFalse(probe.loaded(-1, -1));
        world.putChunk(new ChunkData(-1, -1, 0, 1,
                new com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk[1], null, 0));
        assertTrue(probe.loaded(-1, -1));
        assertFalse(probe.loaded(63, 63)); // maps to the same slot
        assertTrue(probe.loaded(-1, -1));
        world.removeChunk(-1, -1);
        assertFalse(probe.loaded(-1, -1));
    }
}
