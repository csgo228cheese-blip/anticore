package dev.serverdev.vision.core.util;

/** Minimal open-addressing long -> long map (linear probing). Not thread-safe. */
public final class Long2LongMap {
    private static final long MISSING = Long.MIN_VALUE;
    private long[] keys;
    private long[] values;
    private boolean[] used;
    private int size;
    private int mask;
    private int threshold;

    public Long2LongMap() {
        this(16);
    }

    public Long2LongMap(int expected) {
        int cap = 16;
        while (cap * 0.6f < expected) {
            cap <<= 1;
        }
        alloc(cap);
    }

    private void alloc(int cap) {
        keys = new long[cap];
        values = new long[cap];
        used = new boolean[cap];
        mask = cap - 1;
        threshold = (int) (cap * 0.6f);
        size = 0;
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

    /** Returns the stored value, or {@link Long#MIN_VALUE} when absent. */
    public long get(long key) {
        int i = mix(key) & mask;
        while (used[i]) {
            if (keys[i] == key) {
                return values[i];
            }
            i = (i + 1) & mask;
        }
        return MISSING;
    }

    public boolean containsKey(long key) {
        return get(key) != MISSING;
    }

    public void put(long key, long value) {
        if (size + 1 > threshold) {
            rehash(keys.length << 1);
        }
        int i = mix(key) & mask;
        while (used[i]) {
            if (keys[i] == key) {
                values[i] = value;
                return;
            }
            i = (i + 1) & mask;
        }
        used[i] = true;
        keys[i] = key;
        values[i] = value;
        size++;
    }

    public long remove(long key) {
        int i = mix(key) & mask;
        while (used[i]) {
            if (keys[i] == key) {
                long old = values[i];
                int hole = i;
                int next = (i + 1) & mask;
                while (used[next]) {
                    int home = mix(keys[next]) & mask;
                    boolean movable = (hole <= next) ? (home <= hole || home > next)
                            : (home <= hole && home > next);
                    if (movable) {
                        keys[hole] = keys[next];
                        values[hole] = values[next];
                        hole = next;
                    }
                    next = (next + 1) & mask;
                }
                used[hole] = false;
                size--;
                return old;
            }
            i = (i + 1) & mask;
        }
        return MISSING;
    }

    public void clear() {
        if (size == 0) {
            return;
        }
        java.util.Arrays.fill(used, false);
        size = 0;
    }

    private void rehash(int newCap) {
        long[] oldKeys = keys;
        long[] oldValues = values;
        boolean[] oldUsed = used;
        alloc(newCap);
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldUsed[i]) {
                put(oldKeys[i], oldValues[i]);
            }
        }
    }
}
