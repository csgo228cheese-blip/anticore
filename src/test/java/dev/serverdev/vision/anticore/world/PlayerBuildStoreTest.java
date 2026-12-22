package dev.serverdev.vision.anticore.world;

import dev.serverdev.vision.anticore.world.PlayerBuildStore.WorldBuilds;
import dev.serverdev.vision.core.world.BlockTransparency;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerBuildStoreTest {
    @Test
    void placedPositionsAreTrackedPerChunkAndRemovedWhenBroken() {
        WorldBuilds builds = new WorldBuilds(UUID.randomUUID(), -64, 320);
        assertTrue(builds.add(5, 70, -3));
        assertFalse(builds.add(5, 70, -3), "duplicate placement is ignored");
        assertTrue(builds.contains(5, 70, -3));
        assertFalse(builds.add(5, 320, -3), "out-of-world Y is ignored");

        BlockTransparency chunk = builds.forChunk(0, -1);
        assertTrue(chunk.isTransparent(5, 70, -3));
        assertFalse(chunk.isTransparent(6, 70, -3));
        assertSame(chunk, builds.forChunk(0, -1));

        assertTrue(builds.remove(5, 70, -3));
        assertFalse(builds.contains(5, 70, -3));
        assertFalse(builds.remove(5, 70, -3));
        assertSame(BlockTransparency.NONE, builds.forChunk(0, -1),
                "an empty chunk is dropped so masking returns to the fast path");
    }

    @Test
    void snapshotBelongsToChunkBoundaries() {
        WorldBuilds builds = new WorldBuilds(UUID.randomUUID(), -64, 320);
        assertTrue(builds.add(15, 64, 15));
        BlockTransparency first = builds.forChunk(0, 0);
        assertNotSame(BlockTransparency.NONE, first);
        assertTrue(first.isTransparent(15, 64, 15));
        assertFalse(first.isTransparent(16, 64, 15), "a chunk rule rejects neighbouring chunk coordinates");
        assertTrue(builds.add(16, 64, 15));
        assertNotSame(first, builds.forChunk(1, 0));
    }

    @Test
    void packedPositionsRoundTripThroughChunkSerialization() {
        WorldBuilds builds = new WorldBuilds(UUID.randomUUID(), -64, 320);
        assertTrue(builds.add(5, -64, -3));    // chunk (0, -1)
        assertTrue(builds.add(15, 319, 15));   // chunk (0, 0)
        assertTrue(builds.add(-1, 0, 0));      // chunk (-1, 0)

        WorldBuilds loaded = new WorldBuilds(builds.worldId, -64, 320);
        int count = 0;
        for (int chunkX = -1; chunkX <= 0; chunkX++) {
            for (int chunkZ = -1; chunkZ <= 0; chunkZ++) {
                BlockTransparency chunk = builds.forChunk(chunkX, chunkZ);
                if (chunk == BlockTransparency.NONE) {
                    continue;
                }
                List<Integer> packed = new ArrayList<>();
                ((PlayerBuildStore.ChunkBuilds) chunk).appendPacked(packed::add);
                for (int position : packed) {
                    loaded.loadPacked(chunkX, chunkZ, position);
                    count++;
                }
            }
        }
        assertEquals(3, count);
        assertTrue(loaded.contains(5, -64, -3));
        assertTrue(loaded.contains(15, 319, 15));
        assertTrue(loaded.contains(-1, 0, 0));
        assertFalse(loaded.contains(5, -63, -3));
        assertFalse(loaded.contains(0, 0, 0));
    }
}
