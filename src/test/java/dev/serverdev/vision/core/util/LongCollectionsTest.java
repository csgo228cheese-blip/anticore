package dev.serverdev.vision.core.util;

import org.junit.jupiter.api.Test;

import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LongCollectionsTest {
    @Test
    void setAddsContainsAndRejectsDuplicates() {
        LongHashSet set = new LongHashSet(2);
        assertTrue(set.add(0));
        assertTrue(set.add(-1));
        assertTrue(set.add(Long.MIN_VALUE));
        assertTrue(set.add(Long.MAX_VALUE));
        assertFalse(set.add(Long.MIN_VALUE));
        assertEquals(4, set.size());
        assertTrue(set.contains(0));
        assertTrue(set.contains(-1));
        assertTrue(set.contains(Long.MIN_VALUE));
        assertTrue(set.contains(Long.MAX_VALUE));
        assertFalse(set.contains(1));
    }

    @Test
    void setGrowsAndClears() {
        LongHashSet set = new LongHashSet(1);
        for (long i = -50_000; i < 50_000; i++) {
            assertTrue(set.add(i));
        }
        assertEquals(100_000, set.size());
        assertTrue(set.contains(-50_000));
        assertTrue(set.contains(49_999));
        set.clear();
        assertTrue(set.isEmpty());
        assertFalse(set.contains(0));
    }

    @Test
    void setReusesTombstonesWithoutDuplicatingKeys() {
        LongHashSet set = new LongHashSet(2);
        for (long i = 0; i < 40; i++) {
            assertTrue(set.add(i));
        }
        for (long i = 0; i < 40; i += 2) {
            assertTrue(set.remove(i));
        }
        for (long i = 0; i < 40; i += 2) {
            assertTrue(set.add(i), "removed key must be reinserted once");
            assertFalse(set.add(i), "existing key after a tombstone must not duplicate");
        }
        assertEquals(40, set.size());
        for (long i = 0; i < 40; i++) {
            assertTrue(set.contains(i));
        }
    }

    @Test
    void long2LongMapHandlesUpdatesRemovalsAndMissingSentinel() {
        Long2LongMap map = new Long2LongMap(2);
        assertEquals(Long.MIN_VALUE, map.get(7L));
        for (long i = 0; i < 500; i++) {
            map.put(i * 31L, i);
        }
        for (long i = 0; i < 500; i++) {
            assertEquals(i, map.get(i * 31L));
        }
        map.put(31L, 999L);
        assertEquals(999L, map.get(31L));
        assertEquals(999L, map.remove(31L));
        assertEquals(Long.MIN_VALUE, map.get(31L));
        assertEquals(499, map.size());
        map.clear();
        assertEquals(0, map.size());
        assertEquals(Long.MIN_VALUE, map.get(0L));
    }

    @Test
    void stripedMapKeepsCollidingLongHashesDistinct() {
        StripedLong2ObjectMap<String> map = new StripedLong2ObjectMap<>();
        // All these chunk keys have Long.hashCode() == 0; a plain Long-keyed
        // ConcurrentHashMap collapsed them into one tree bin.
        long[] keys = {
                WorldKey.of(1, 1), WorldKey.of(2, 2), WorldKey.of(3, 3),
                WorldKey.of(-1, -1), WorldKey.of(1024, 1024), WorldKey.of(0, 0)
        };
        for (int i = 0; i < keys.length; i++) {
            assertEquals(null, map.put(keys[i], "v" + i));
        }
        for (int i = 0; i < keys.length; i++) {
            assertEquals("v" + i, map.get(keys[i]));
            assertEquals("v" + i, map.putIfAbsent(keys[i], "other"));
        }
        assertEquals("v1", map.put(keys[1], "updated"));
        assertEquals("updated", map.get(keys[1]));
        assertEquals("v0", map.remove(keys[0]));
        assertEquals(null, map.get(keys[0]));
        assertEquals(keys.length - 1, map.size());
        map.clear();
        assertEquals(0, map.size());
    }

    private static final class WorldKey {
        static long of(int x, int z) {
            return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
        }
    }

    @Test
    void dequeIsFifoAndGrows() {
        LongArrayDeque deque = new LongArrayDeque(1);
        for (long i = 0; i < 10_000; i++) {
            deque.addLast(i);
        }
        assertEquals(10_000, deque.size());
        for (long i = 0; i < 10_000; i++) {
            assertEquals(i, deque.pollFirst());
        }
        assertTrue(deque.isEmpty());
    }

    @Test
    void emptyDequePollThrows() {
        assertThrows(NoSuchElementException.class, () -> new LongArrayDeque().pollFirst());
    }

    @Test
    void dequeClears() {
        LongArrayDeque deque = new LongArrayDeque();
        deque.addLast(1);
        deque.addLast(2);
        deque.clear();
        assertTrue(deque.isEmpty());
        deque.addLast(3);
        assertEquals(3, deque.pollFirst());
    }
}