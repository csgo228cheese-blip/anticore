package dev.serverdev.vision.core.visibility;

import dev.serverdev.vision.core.ray.RayDirections;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VisibilityCoreTest {
    @Test
    void fibonacciDirectionsAreUnitLengthAndDeterministic() {
        double[] first = RayDirections.fibonacci(512);
        double[] second = RayDirections.fibonacci(512);
        assertEquals(512 * 3, first.length);
        for (int i = 0; i < 512; i++) {
            double x = first[i * 3];
            double y = first[i * 3 + 1];
            double z = first[i * 3 + 2];
            assertEquals(1.0, Math.sqrt(x * x + y * y + z * z), 1e-9);
            assertEquals(first[i * 3], second[i * 3], 0.0);
        }
    }

    @Test
    void markAndVisibilityUseTheSameSectionIndexing() {
        Map<Long, long[]> masks = new HashMap<>();
        VisibilityEngine.mark(masks, 10, 75, 0);
        VisibilityEngine.mark(masks, -8, 74, -3);

        PlayerVisibility visibility = new PlayerVisibility(UUID.randomUUID());
        visibility.publish(masks, 0.5, 75.62, 0.5, 0, 0);
        assertTrue(visibility.isVisible(10, 75, 0));
        assertTrue(visibility.isVisible(-8, 74, -3));
        assertFalse(visibility.isVisible(10, 74, 0));

        long key = PlayerVisibility.sectionKey(0, 0, 4);
        assertTrue(visibility.mask(key) != null);
    }

    @Test
    void settingsClampUnsafeValues() {
        VisibilitySettings settings = new VisibilitySettings(1.0, 0.0, 100.0, 1, -4);
        assertEquals(8.0, settings.revealRadius());
        assertEquals(1.0, settings.nearRadius());
        assertEquals(8.0, settings.dilationRadius());
        assertEquals(16, settings.rayCount());
        assertEquals(0, settings.backfillDepth());
        assertEquals(20, settings.prediction().depth());
        assertEquals(64.0, settings.prediction().eyeRadius());
        assertEquals(24576, settings.prediction().maxCells());
        assertEquals(8192, SpaceVisibility.DEFAULT_MAX_SECTIONS);
        assertEquals(512.0, VisibilityEngine.MAX_VISIBLE_DISTANCE);
        assertEquals(8, new VisibilitySettings(40, 6, 16, 512, 99).backfillDepth());
    }

    @Test
    void bufferKeepsSeenSectionsUntilPersistenceExpires() {
        VisibilityBuffer buffer = new VisibilityBuffer();
        long[] first = new long[64];
        first[0] = 1L;
        Map<Long, long[]> one = Map.of(11L, first);
        assertEquals(one.keySet(), buffer.merge(one, 1, 2).keySet());

        Map<Long, long[]> merged = buffer.merge(Map.of(), 2, 2);
        assertTrue(merged.containsKey(11L));
        assertTrue(buffer.merge(Map.of(), 3, 2).containsKey(11L));
        assertFalse(buffer.merge(Map.of(), 5, 2).containsKey(11L));
    }

    @Test
    void publishSharedKeepsTheMapIdentityAndChunkIndex() {
        PlayerVisibility visibility = new PlayerVisibility(UUID.randomUUID());
        Map<Long, long[]> masks = Map.of(PlayerVisibility.sectionKey(2, 3, 4), new long[]{1L});
        visibility.publishShared(masks, 1.5, 2.5, 3.5, 0f, 0f);
        assertSame(masks, visibility.masks());
        assertTrue(visibility.hasVisibilityInChunk(2, 3));
        assertTrue(visibility.isVisible(32, 64, 48));
    }

    @Test
    void viewFromSnapshotsPublishedVisibilityWithoutCopying() {
        PlayerVisibility visibility = new PlayerVisibility(UUID.randomUUID());
        Map<Long, long[]> first = new HashMap<>();
        VisibilityEngine.mark(first, 0, 0, 0);
        visibility.publish(first, 0, 0, 0, 0, 0);
        PlayerVisibility snapshot = PlayerVisibility.viewFrom(visibility);

        Map<Long, long[]> second = new HashMap<>();
        VisibilityEngine.mark(second, 32, 64, 48);
        visibility.publish(second, 10, 20, 30, 0, 0);

        assertTrue(snapshot.isVisible(0, 0, 0), "snapshot keeps the old masks");
        assertFalse(snapshot.isVisible(32, 64, 48));
        assertTrue(snapshot.hasVisibilityInChunk(0, 0));
        assertFalse(snapshot.hasVisibilityInChunk(2, 3));
        assertTrue(visibility.isVisible(32, 64, 48), "live visibility moved on");
    }

    @Test
    void clearRemovesAllMasks() {
        PlayerVisibility visibility = new PlayerVisibility(UUID.randomUUID());
        Map<Long, long[]> masks = new HashMap<>();
        VisibilityEngine.mark(masks, 0, 0, 0);
        visibility.publish(masks, 0, 0, 0, 0, 0);
        assertTrue(visibility.isVisible(0, 0, 0));
        visibility.clear();
        assertFalse(visibility.isVisible(0, 0, 0));
    }
}