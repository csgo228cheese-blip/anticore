package dev.serverdev.vision.core.util;

import java.util.Arrays;

/** Minimal open-addressing long set. Not thread-safe. */
public final class LongHashSet {
    private long[] keys;
    private boolean[] used;
    private boolean[] deleted;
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
        used = new boolean[cap];
        deleted = new boolean[cap];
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
        while (used[i]) {
            if (keys[i] == key) {
                return false;
            }
            i = (i + 1) & mask;
        }
        // Tombstones may sit before the empty slot; reuse the first one.
        for (int j = mix(key) & mask; j != i; j = (j + 1) & mask) {
            if (deleted[j]) {
                firstDeleted = j;
                break;
            }
        }
        if (firstDeleted >= 0) {
            i = firstDeleted;
            deleted[i] = false;
            deletedCount--;
        }
        used[i] = true;
        keys[i] = key;
        size++;
        return true;
    }

    public boolean contains(long key) {
        int i = mix(key) & mask;
        while (used[i] || deleted[i]) {
            if (used[i] && keys[i] == key) {
                return true;
            }
            i = (i + 1) & mask;
        }
        return false;
    }

    public boolean remove(long key) {
        int i = mix(key) & mask;
        while (used[i] || deleted[i]) {
            if (used[i] && keys[i] == key) {
                used[i] = false;
                deleted[i] = true;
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
        Arrays.fill(used, false);
        Arrays.fill(deleted, false);
        size = 0;
        deletedCount = 0;
    }

    private void rehash(int newCapacity) {
        long[] oldKeys = keys;
        boolean[] oldUsed = used;
        alloc(newCapacity);
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldUsed[i]) {
                add(oldKeys[i]);
            }
        }
    }
}