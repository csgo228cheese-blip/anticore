package dev.serverdev.vision.core.util;

import java.util.Arrays;

/**
 * Minimal open-addressing int -> Object hash map (linear probing, power-of-two capacity) for
 * main-thread data structures. Not thread-safe. Zero boxing on int keys.
 */
public final class Int2ObjectMap<V> {
    private static final float LOAD = 0.6f;

    private int[] keys;
    private Object[] values;
    private boolean[] used;
    private int size;
    private int mask;
    private int threshold;

    public Int2ObjectMap() {
        this(16);
    }

    public Int2ObjectMap(int expected) {
        int cap = 16;
        while (cap * LOAD < expected) cap <<= 1;
        alloc(cap);
    }

    private void alloc(int cap) {
        keys = new int[cap];
        values = new Object[cap];
        used = new boolean[cap];
        mask = cap - 1;
        threshold = (int) (cap * LOAD);
        size = 0;
    }

    private static int mix(int x) {
        x ^= x >>> 16;
        x *= 0x7feb352d;
        x ^= x >>> 15;
        x *= 0x846ca68b;
        x ^= x >>> 16;
        return x;
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    @SuppressWarnings("unchecked")
    public V get(int key) {
        int i = mix(key) & mask;
        while (used[i]) {
            if (keys[i] == key) return (V) values[i];
            i = (i + 1) & mask;
        }
        return null;
    }

    public boolean containsKey(int key) {
        int i = mix(key) & mask;
        while (used[i]) {
            if (keys[i] == key) return true;
            i = (i + 1) & mask;
        }
        return false;
    }

    public void put(int key, V value) {
        if (size + 1 > threshold) rehash(keys.length << 1);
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

    @SuppressWarnings("unchecked")
    public V remove(int key) {
        int i = mix(key) & mask;
        while (used[i]) {
            if (keys[i] == key) {
                V old = (V) values[i];
                // backward-shift deletion keeps probe chains intact
                int hole = i;
                int next = (i + 1) & mask;
                while (used[next]) {
                    int home = mix(keys[next]) & mask;
                    // move entry into hole if its home is not between hole and next (circularly)
                    boolean movable = (hole <= next) ? (home <= hole || home > next) : (home <= hole && home > next);
                    if (movable) {
                        keys[hole] = keys[next];
                        values[hole] = values[next];
                        hole = next;
                    }
                    next = (next + 1) & mask;
                }
                used[hole] = false;
                values[hole] = null;
                size--;
                return old;
            }
            i = (i + 1) & mask;
        }
        return null;
    }

    private void rehash(int newCap) {
        int[] oldKeys = keys;
        Object[] oldValues = values;
        boolean[] oldUsed = used;
        alloc(newCap);
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldUsed[i]) {
                putRaw(oldKeys[i], oldValues[i]);
            }
        }
    }

    private void putRaw(int key, Object value) {
        int i = mix(key) & mask;
        while (used[i]) i = (i + 1) & mask;
        used[i] = true;
        keys[i] = key;
        values[i] = value;
        size++;
    }

    public void clear() {
        if (size == 0) return;
        Arrays.fill(used, false);
        Arrays.fill(values, null);
        size = 0;
    }

    public interface Visitor<V> {
        void accept(int key, V value);
    }

    @SuppressWarnings("unchecked")
    public void forEach(Visitor<? super V> visitor) {
        for (int i = 0; i < used.length; i++) {
            if (used[i]) visitor.accept(keys[i], (V) values[i]);
        }
    }

    /** Iterates a snapshot of values; safe against removal during iteration. */
    @SuppressWarnings("unchecked")
    public Object[] valuesSnapshot() {
        Object[] out = new Object[size];
        int n = 0;
        for (int i = 0; i < used.length; i++) {
            if (used[i]) out[n++] = values[i];
        }
        return out;
    }
}

