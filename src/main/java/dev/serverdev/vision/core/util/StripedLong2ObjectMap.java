package dev.serverdev.vision.core.util;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Concurrent long -> Object map with no boxing and mixed hashing.
 *
 * <p>The table is split into independent stripes. Reads are lock-free against
 * an immutable table snapshot; writes copy the stripe's small table under a
 * per-stripe lock and publish it through a volatile reference. This avoids the
 * {@code Long.hashCode} clustering of {@code ConcurrentHashMap<Long, V>} and
 * keeps the visibility hot path to a handful of array reads.</p>
 */
public final class StripedLong2ObjectMap<V> {
    private static final int STRIPES = 64;
    private static final int STRIPE_MASK = STRIPES - 1;
    private static final int INITIAL_CAPACITY = 16;

    private static final class Table<V> {
        final long[] keys;
        final Object[] values;
        final int mask;
        final int size;

        Table(int capacity) {
            this.keys = new long[capacity];
            this.values = new Object[capacity];
            this.mask = capacity - 1;
            this.size = 0;
        }

        Table(long[] keys, Object[] values, int size) {
            this.keys = keys;
            this.values = values;
            this.mask = keys.length - 1;
            this.size = size;
        }
    }

    private final AtomicReference<Table<V>>[] stripes;
    private final Object[] locks;

    @SuppressWarnings("unchecked")
    public StripedLong2ObjectMap() {
        this.stripes = new AtomicReference[STRIPES];
        this.locks = new Object[STRIPES];
        for (int i = 0; i < STRIPES; i++) {
            this.stripes[i] = new AtomicReference<>(new Table<>(INITIAL_CAPACITY));
            this.locks[i] = new Object();
        }
    }

    private static long mix(long x) {
        x ^= x >>> 33;
        x *= 0xff51afd7ed558ccdL;
        x ^= x >>> 33;
        x *= 0xc4ceb9fe1a85ec53L;
        x ^= x >>> 33;
        return x;
    }

    private static int stripeOf(long hash) {
        return (int) (hash & STRIPE_MASK);
    }

    private static int indexOf(long hash, int mask) {
        return (int) ((hash >>> 6) & mask);
    }

    @SuppressWarnings("unchecked")
    public V get(long key) {
        long hash = mix(key);
        Table<V> table = stripes[stripeOf(hash)].get();
        int i = indexOf(hash, table.mask);
        while (true) {
            Object value = table.values[i];
            if (value == null) {
                return null;
            }
            if (table.keys[i] == key) {
                return (V) value;
            }
            i = (i + 1) & table.mask;
        }
    }

    public boolean containsKey(long key) {
        return get(key) != null;
    }

    public V put(long key, V value) {
        return putInternal(key, value, false);
    }

    public V putIfAbsent(long key, V value) {
        return putInternal(key, value, true);
    }

    @SuppressWarnings("unchecked")
    private V putInternal(long key, V value, boolean onlyIfAbsent) {
        if (value == null) {
            throw new NullPointerException("value");
        }
        long hash = mix(key);
        int stripe = stripeOf(hash);
        synchronized (locks[stripe]) {
            Table<V> old = stripes[stripe].get();
            int slot = findSlot(old, hash, key);
            if (slot >= 0) {
                Object previous = old.values[slot];
                if (onlyIfAbsent) {
                    return (V) previous;
                }
                Object[] values = old.values.clone();
                values[slot] = value;
                stripes[stripe].set(new Table<>(old.keys, values, old.size));
                return (V) previous;
            }
            int mask;
            long[] keys;
            Object[] values;
            if (old.size + 1 > (old.keys.length * 7) / 10) {
                Table<V> grown = new Table<>(old.keys.length << 1);
                for (int n = 0; n < old.values.length; n++) {
                    Object existing = old.values[n];
                    if (existing != null) {
                        long existingHash = mix(old.keys[n]);
                        int target = indexOf(existingHash, grown.mask);
                        while (grown.values[target] != null) {
                            target = (target + 1) & grown.mask;
                        }
                        grown.keys[target] = old.keys[n];
                        grown.values[target] = existing;
                    }
                }
                keys = grown.keys;
                values = grown.values;
                mask = grown.mask;
            } else {
                keys = old.keys.clone();
                values = old.values.clone();
                mask = old.mask;
            }
            int target = indexOf(hash, mask);
            while (values[target] != null) {
                target = (target + 1) & mask;
            }
            keys[target] = key;
            values[target] = value;
            stripes[stripe].set(new Table<>(keys, values, old.size + 1));
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public V remove(long key) {
        long hash = mix(key);
        int stripe = stripeOf(hash);
        synchronized (locks[stripe]) {
            Table<V> old = stripes[stripe].get();
            int slot = findSlot(old, hash, key);
            if (slot < 0) {
                return null;
            }
            Object previous = old.values[slot];
            long[] keys = new long[old.keys.length];
            Object[] values = new Object[old.values.length];
            int write = 0;
            for (int n = 0; n < old.values.length; n++) {
                Object existing = old.values[n];
                if (existing == null || n == slot) {
                    continue;
                }
                long existingHash = mix(old.keys[n]);
                int target = indexOf(existingHash, old.mask);
                while (values[target] != null) {
                    target = (target + 1) & old.mask;
                }
                keys[target] = old.keys[n];
                values[target] = existing;
                write++;
            }
            stripes[stripe].set(new Table<>(keys, values, write));
            return (V) previous;
        }
    }

    public void clear() {
        for (int i = 0; i < STRIPES; i++) {
            synchronized (locks[i]) {
                stripes[i].set(new Table<>(INITIAL_CAPACITY));
            }
        }
    }

    public int size() {
        int total = 0;
        for (AtomicReference<Table<V>> stripe : stripes) {
            total += stripe.get().size;
        }
        return total;
    }

    private static <V> int findSlot(Table<V> table, long hash, long key) {
        int i = indexOf(hash, table.mask);
        while (true) {
            Object value = table.values[i];
            if (value == null) {
                return -1;
            }
            if (table.keys[i] == key) {
                return i;
            }
            i = (i + 1) & table.mask;
        }
    }
}
