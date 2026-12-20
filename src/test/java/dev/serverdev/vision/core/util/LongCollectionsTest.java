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