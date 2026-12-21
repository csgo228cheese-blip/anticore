package dev.serverdev.vision.core.visibility;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SharedVisibilityCacheTest {
    private static final UUID WORLD = UUID.randomUUID();
    private static final long SECTION = PlayerVisibility.sectionKey(1, 2, 3);

    @Test
    void sharesMasksForTheSameEyeCellAndChecksTheTerrainVersion() {
        SharedVisibilityCache cache = new SharedVisibilityCache(true, 8, 1.0);
        Map<Long, long[]> masks = Map.of(SECTION, new long[]{1L, 2L});
        SharedVisibilityCache.Snapshot stored = cache.put(WORLD, 7L, 10.2, 64.1, -3.7, masks);
        assertNotNull(stored);

        SharedVisibilityCache.Snapshot hit = cache.get(WORLD, 7L, 10.8, 64.9, -3.1);
        assertNotNull(hit, "sub-block positions in the same cell share the snapshot");
        assertSame(stored.masks(), hit.masks(), "the map is shared, not copied per player");
        assertSame(masks.get(SECTION), hit.masks().get(SECTION), "mask arrays are shared");

        assertNull(cache.get(WORLD, 8L, 10.2, 64.1, -3.7), "terrain edit invalidates the entry");
        assertNull(cache.get(UUID.randomUUID(), 7L, 10.2, 64.1, -3.7), "other worlds have separate keys");
        assertNull(cache.get(WORLD, 7L, 11.2, 64.1, -3.7), "a different eye cell is a miss");

        SharedVisibilityCache.Stats stats = cache.stats();
        assertEquals(1, stats.hits());
        assertEquals(3, stats.misses());
        assertEquals(1, stats.stores());
    }

    @Test
    void evictsTheLeastRecentlyUsedEntryAboveTheCap() {
        SharedVisibilityCache cache = new SharedVisibilityCache(true, 2, 1.0);
        Map<Long, long[]> masks = Map.of(SECTION, new long[]{1L});
        cache.put(WORLD, 1L, 1.2, 2.2, 3.2, masks);
        cache.put(WORLD, 1L, 20.2, 2.2, 3.2, masks);
        cache.get(WORLD, 1L, 1.2, 2.2, 3.2); // refresh the first entry
        cache.put(WORLD, 1L, 40.2, 2.2, 3.2, masks);

        assertNotNull(cache.get(WORLD, 1L, 1.2, 2.2, 3.2));
        assertNull(cache.get(WORLD, 1L, 20.2, 2.2, 3.2), "second cell is evicted");
        assertNotNull(cache.get(WORLD, 1L, 40.2, 2.2, 3.2));
        assertEquals(1, cache.stats().evictions());
    }

    @Test
    void disabledCacheDoesNotStoreAndDoesNotClaimInFlightWork() {
        SharedVisibilityCache cache = new SharedVisibilityCache(false, 8, 1.0);
        assertNull(cache.put(WORLD, 1L, 0.5, 0.5, 0.5, Map.of(SECTION, new long[]{1L})));
        assertNull(cache.get(WORLD, 1L, 0.5, 0.5, 0.5));
        assertTrue(cache.tryBegin(WORLD, 1L, 0.5, 0.5, 0.5));
        assertTrue(cache.tryBegin(WORLD, 1L, 0.5, 0.5, 0.5), "disabled cache never blocks compute");
        cache.clear();
    }

    @Test
    void inFlightClaimCoalescesTheSameCellAcrossTerrainVersions() {
        SharedVisibilityCache cache = new SharedVisibilityCache(true, 8, 1.0);
        assertTrue(cache.tryBegin(WORLD, 1L, 0.5, 0.5, 0.5));
        assertFalse(cache.tryBegin(WORLD, 1L, 0.9, 0.9, 0.9), "same cell waits for the first worker");
        assertFalse(cache.tryBegin(WORLD, 2L, 0.5, 0.5, 0.5),
                "a new terrain version still waits instead of duplicating the pass");
        cache.end(WORLD, 1L, 0.5, 0.5, 0.5);
        assertTrue(cache.tryBegin(WORLD, 2L, 0.5, 0.5, 0.5));
    }

    @Test
    void configurationIsClampedAndReloadClearsTheCache() {
        SharedVisibilityCache cache = new SharedVisibilityCache(true, 1, 0.1);
        cache.put(WORLD, 1L, 0.5, 0.5, 0.5, Map.of(SECTION, new long[]{1L}));
        assertEquals(1, cache.stats().entries());
        assertEquals(1.0, cache.stats().cellSize());

        cache.configure(true, 2, 2.0);
        assertEquals(2, cache.stats().maxEntries());
        assertEquals(2.0, cache.stats().cellSize());
        assertEquals(0, cache.stats().entries());
        assertEquals(0, cache.stats().hits());
        assertTrue(cache.stats().enabled());
        assertTrue(cache.enabled());
    }

    @Test
    void putRejectsEmptyAndCopiesTheMapButNotArrays() {
        SharedVisibilityCache cache = new SharedVisibilityCache(true, 8, 1.0);
        assertNull(cache.put(WORLD, 1L, 0.5, 0.5, 0.5, Map.of()));
        Map<Long, long[]> mutable = new HashMap<>();
        long[] array = {3L};
        mutable.put(SECTION, array);
        SharedVisibilityCache.Snapshot snapshot = cache.put(WORLD, 1L, 0.5, 0.5, 0.5, mutable);
        assertNotNull(snapshot);
        mutable.clear();
        assertNotNull(snapshot.masks().get(SECTION));
        assertSame(array, snapshot.masks().get(SECTION));
    }
}
