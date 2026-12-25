package dev.serverdev.vision.anticore.world;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ColumnStoreTest {
    private static WorldCache.CachedColumn at(long time) {
        return new WorldCache.CachedColumn(null, null, null, time);
    }

    @Test
    void replacementMovesToTailAndUnloadRemovesAgeEntry() {
        var store = new WorldCache.ColumnStore();
        assertNull(store.put(-1L, at(0), 2, 30));
        assertNull(store.put(2L, at(1), 2, 30));
        assertNull(store.put(-1L, at(2), 2, 30));
        assertNull(store.put(3L, at(30), 2, 30));
        assertEquals(3, store.size());
        assertEquals(2L, store.put(4L, at(31), 2, 30));
        store.remove(-1L);
        assertEquals(3L, store.put(5L, at(60), 2, 30));
        assertEquals(2, store.size());
    }

    @Test
    void dispersedColumnsRetainYoungEntriesAndEvictInInsertionOrder() {
        var store = new WorldCache.ColumnStore();
        for (long i = 0; i < 65536; i++) {
            assertNull(store.put(i, at(0), 32768, 30000));
        }
        for (long i = 0; i < 65536; i++) {
            assertEquals(i, store.put(i + 65536, at(30000), 32768, 30000));
        }
        assertEquals(65536, store.size());
    }
}
