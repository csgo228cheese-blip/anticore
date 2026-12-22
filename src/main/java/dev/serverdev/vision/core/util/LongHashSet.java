package dev.serverdev.vision.core.util;

import java.util.Arrays;

/** Minimal open-addressing long set. Not thread-safe. */
public final class LongHashSet {
    private static final byte EMPTY = 0;
    private static final byte USED = 1;
    private static final byte DELETED = 2;

    private long[] keys;
    private byte[] states;
    private int deletedCount;
    private int size;
    private int mask;
    private int threshold;

    public LongHashSet() {
        this(16);
    }

    public LongHashSet(int expected) {
        int cap = 16;
        while (cap * 0.6f < expected) {
            cap <<= 1;
        }
        alloc(cap);
    }

    private void alloc(int cap) {
        keys = new long[cap];
        states = new byte[cap];
        mask = cap - 1;
        threshold = (int) (cap * 0.6f);
        size = 0;
        deletedCount = 0;
    }

    private static int mix(long x) {
        x ^= x >>> 33;
        x *= 0xff51afd7ed558ccdL;
        x ^= x >>> 33;
        x *= 0xc4ceb9fe1a85ec53L;
        x ^= x >>> 33;
        return (int) x;
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public boolean add(long key) {
        if (size + deletedCount + 1 > threshold) {
            rehash(keys.length << 1);
        }
        int i = mix(key) & mask;
        int firstDeleted = -1;
        while (states[i] != EMPTY) {
            if (states[i] == USED && keys[i] == key) {
                return false;
            }
            if (states[i] == DELETED && firstDeleted < 0) {
                firstDeleted = i;
            }
            i = (i + 1) & mask;
        }
        if (firstDeleted >= 0) {
            i = firstDeleted;
            deletedCount--;
        }
        states[i] = USED;
        keys[i] = key;
        size++;
        return true;
    }

    public boolean contains(long key) {
        int i = mix(key) & mask;
        while (states[i] != EMPTY) {
            if (states[i] == USED && keys[i] == key) {
                return true;
            }
            i = (i + 1) & mask;
        }
        return false;
    }

    public boolean remove(long key) {
        int i = mix(key) & mask;
        while (states[i] != EMPTY) {
            if (states[i] == USED && keys[i] == key) {
                states[i] = DELETED;
                deletedCount++;
                size--;
                return true;
            }
            i = (i + 1) & mask;
        }
        return false;
    }

    public void clear() {
        if (size == 0 && deletedCount == 0) {
            return;
        }
        Arrays.fill(states, EMPTY);
        size = 0;
        deletedCount = 0;
    }

    private void rehash(int newCapacity) {
        long[] oldKeys = keys;
        byte[] oldStates = states;
        alloc(newCapacity);
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldStates[i] == USED) {
                add(oldKeys[i]);
            }
        }
    }
}
