package dev.serverdev.vision.core.visibility;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Bounded cache of completed visibility snapshots shared between players at the
 * same eye position.
 *
 * <p>The cache key is the world UUID plus the quantized eye cell. A snapshot is
 * valid only for the {@link WorldData#visibilityVersion()} it was computed
 * against; any chunk or block edit changes that version and makes older entries
 * miss. Mask arrays are never cloned: they stay immutable through the
 * copy-on-write contract in {@link SpaceVisibility.State}, so every player
 * reading the same snapshot shares the same arrays.</p>
 *
 * <p>Only snapshots produced by a fresh single-eye pass are stored. A player
 * therefore never inherits another player's explored history.</p>
 */
public final class SharedVisibilityCache {
    public static final boolean DEFAULT_ENABLED = true;
    public static final int DEFAULT_MAX_ENTRIES = 32;
    public static final double DEFAULT_CELL_SIZE = 1.0;
    public static final int MAX_ENTRIES = 4096;

    /** Immutable masks plus the pass eye and terrain version they belong to. */
    public record Snapshot(Map<Long, long[]> masks, double eyeX, double eyeY, double eyeZ, long version) {
        public Snapshot {
            masks = masks == null ? Map.of() : masks;
        }
    }

    public record Stats(boolean enabled, int maxEntries, double cellSize, int entries,
                        long estimatedBytes, long hits, long misses, long stores, long evictions) {
    }

    private record Key(UUID worldId, long cellX, long cellY, long cellZ) {
    }

    private final LinkedHashMap<Key, Snapshot> entries = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Key, Snapshot> eldest) {
            if (size() > maxEntries) {
                evictions++;
                return true;
            }
            return false;
        }
    };
    private final Set<Key> inFlight = new HashSet<>();
    private boolean enabled = DEFAULT_ENABLED;
    private int maxEntries = DEFAULT_MAX_ENTRIES;
    private double cellSize = DEFAULT_CELL_SIZE;
    private long hits;
    private long misses;
    private long stores;
    private long evictions;

    public SharedVisibilityCache() {
    }

    public SharedVisibilityCache(boolean enabled, int maxEntries, double cellSize) {
        configure(enabled, maxEntries, cellSize);
    }

    public synchronized void configure(boolean enabled, int maxEntries, double cellSize) {
        int bounded = Math.max(0, Math.min(MAX_ENTRIES, maxEntries));
        double size = normalizeCellSize(cellSize);
        if (this.enabled == enabled && this.maxEntries == bounded && this.cellSize == size) {
            return;
        }
        this.enabled = enabled;
        this.maxEntries = bounded;
        this.cellSize = size;
        entries.clear();
        inFlight.clear();
        hits = 0;
        misses = 0;
        stores = 0;
        evictions = 0;
    }

    public synchronized boolean enabled() {
        return enabled;
    }

    /** True when snapshots are both enabled and actually stored. */
    public synchronized boolean storing() {
        return enabled && maxEntries > 0;
    }

    public synchronized Snapshot get(UUID worldId, long version, double eyeX, double eyeY, double eyeZ) {
        if (!enabled) {
            return null;
        }
        Key key = key(worldId, eyeX, eyeY, eyeZ);
        Snapshot snapshot = entries.get(key);
        if (snapshot == null) {
            misses++;
            return null;
        }
        if (snapshot.version() != version) {
            entries.remove(key);
            misses++;
            return null;
        }
        hits++;
        return snapshot;
    }

    /**
     * Stores a completed snapshot and returns the immutable snapshot that
     * callers should publish.
     */
    public synchronized Snapshot put(UUID worldId, long version, double eyeX, double eyeY, double eyeZ,
                                     Map<Long, long[]> masks) {
        if (!enabled || maxEntries <= 0 || masks == null || masks.isEmpty()) {
            return null;
        }
        Key key = key(worldId, eyeX, eyeY, eyeZ);
        Snapshot existing = entries.get(key);
        if (existing != null && existing.version() == version) {
            // Repeated passes at the same eye/version (for example while the
            // initial chunk burst keeps marking the runtime dirty) must not
            // copy the immutable map again.
            return existing;
        }
        Snapshot snapshot = new Snapshot(Map.copyOf(masks), eyeX, eyeY, eyeZ, version);
        entries.put(key, snapshot);
        stores++;
        return snapshot;
    }

    /**
     * Claims an in-flight computation for the key. Returns false when another
     * player is already computing the same eye cell and version, so the caller
     * can retry on the next tick and take the cache hit instead of duplicating
     * the pass.
     */
    public synchronized boolean tryBegin(UUID worldId, long version, double eyeX, double eyeY, double eyeZ) {
        if (!enabled || maxEntries <= 0) {
            return true;
        }
        // Claim by cell, not by terrain version: the terrain version changes
        // while the initial chunk burst is arriving, and every waiter at this
        // cell should wait for the one active pass instead of starting a
        // duplicate pass for each intermediate version.
        return inFlight.add(key(worldId, eyeX, eyeY, eyeZ));
    }

    public synchronized void end(UUID worldId, long version, double eyeX, double eyeY, double eyeZ) {
        if (enabled) {
            inFlight.remove(key(worldId, eyeX, eyeY, eyeZ));
        }
    }

    public synchronized void clear() {
        entries.clear();
        inFlight.clear();
    }

    public synchronized Stats stats() {
        long bytes = 0;
        for (Map.Entry<Key, Snapshot> entry : entries.entrySet()) {
            bytes += 96;
            for (long[] mask : entry.getValue().masks().values()) {
                bytes += 64 + (mask == null ? 0 : (long) mask.length * Long.BYTES);
            }
        }
        return new Stats(enabled, maxEntries, cellSize, entries.size(), bytes, hits, misses, stores, evictions);
    }

    private Key key(UUID worldId, double eyeX, double eyeY, double eyeZ) {
        return new Key(worldId, cell(eyeX), cell(eyeY), cell(eyeZ));
    }

    private long cell(double value) {
        double quantized = value / cellSize;
        if (!Double.isFinite(quantized)) {
            return 0L;
        }
        return (long) Math.floor(quantized);
    }

    private static double normalizeCellSize(double value) {
        if (!Double.isFinite(value) || value < 0.25) {
            return DEFAULT_CELL_SIZE;
        }
        return Math.min(16.0, value);
    }
}
