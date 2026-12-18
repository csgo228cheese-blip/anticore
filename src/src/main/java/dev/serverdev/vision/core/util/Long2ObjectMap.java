package dev.serverdev.vision.core.util;

/** Minimal open-addressing long -> Object hash map (linear probing). Not thread-safe. */
public final class Long2ObjectMap<V> {
    private long[] keys;
    private Object[] values;
    private boolean[] used;
    private int size;
    private int mask;
    private int threshold;

    public Long2ObjectMap() {
        this(16);
    }

    public Long2ObjectMap(int expected) {
        int cap = 16;
        while (cap * 0.6f < expected) cap <<= 1;
        alloc(cap);
    }

    private void alloc(int cap) {
        keys = new long[cap];
        values = new Object[cap];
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

    @SuppressWarnings("unchecked")
    public V get(long key) {
        int i = mix(key) & mask;
        while (used[i]) {
            if (keys[i] == key) return (V) values[i];
            i = (i + 1) & mask;
        }
        return null;
    }

    public void put(long key, V value) {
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
    public V remove(long key) {
        int i = mix(key) & mask;
        while (used[i]) {
            if (keys[i] == key) {
                V old = (V) values[i];
                int hole = i;
                int next = (i + 1) & mask;
                while (used[next]) {
                    int home = mix(keys[next]) & mask;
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
        long[] ok = keys;
        Object[] ov = values;
        boolean[] ou = used;
        alloc(newCap);
        for (int i = 0; i < ok.length; i++) {
            if (ou[i]) {
                @SuppressWarnings("unchecked") V v = (V) ov[i];
                put(ok[i], v);
            }
        }
    }

    public void clear() {
        if (size == 0) return;
        java.util.Arrays.fill(used, false);
        java.util.Arrays.fill(values, null);
        size = 0;
    }

    public interface Visitor<V> {
        void accept(long key, V value);
    }

    @SuppressWarnings("unchecked")
    public void forEach(Visitor<? super V> visitor) {
        for (int i = 0; i < used.length; i++) {
            if (used[i]) visitor.accept(keys[i], (V) values[i]);
        }
    }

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

