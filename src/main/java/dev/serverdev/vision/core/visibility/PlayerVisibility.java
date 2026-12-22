package dev.serverdev.vision.core.visibility;

import dev.serverdev.vision.core.util.Long2ObjectMap;
import dev.serverdev.vision.core.util.LongHashSet;

import java.util.Collections;
import java.util.Map;
import java.util.UUID;

/**
 * Per-player, per-section visibility bitsets.
 *
 * <p>A missing section mask means "nothing in this section is visible to the
 * player". Masks are replaced as a whole (copy-on-publish), so packet threads
 * always read a consistent snapshot.</p>
 */
public final class PlayerVisibility {
    private final UUID playerId;
    private volatile Map<Long, long[]> masks = Collections.emptyMap();
    private volatile Long2ObjectMap<long[]> primitiveMasks = new Long2ObjectMap<>(0);
    private volatile LongHashSet chunks = new LongHashSet(0);
    private volatile long epoch;
    private volatile long lastComputeNanos;
    private volatile double eyeX;
    private volatile double eyeY;
    private volatile double eyeZ;
    private volatile float yaw;
    private volatile float pitch;

    /**
     * Primitive structures built from a mask snapshot, normally on the compute
     * worker so the main thread can publish without scanning boxed entries.
     */
    public record Prepared(Map<Long, long[]> masks, Long2ObjectMap<long[]> primitiveMasks,
                           LongHashSet chunks) {
    }

    public PlayerVisibility(UUID playerId) {
        this.playerId = playerId;
    }

    /** Builds the primitive mask map and chunk index in one pass. */
    public static Prepared prepare(Map<Long, long[]> masks) {
        Map<Long, long[]> stored = masks == null ? Collections.emptyMap() : masks;
        if (stored.isEmpty()) {
            return new Prepared(Collections.emptyMap(), new Long2ObjectMap<>(0), new LongHashSet(0));
        }
        Long2ObjectMap<long[]> primitive = new Long2ObjectMap<>(stored.size());
        LongHashSet chunks = new LongHashSet(stored.size());
        for (Map.Entry<Long, long[]> entry : stored.entrySet()) {
            long key = entry.getKey();
            primitive.put(key, entry.getValue());
            chunks.add(chunkKey((int) (key >> 38), (int) ((key << 26) >> 38)));
        }
        return new Prepared(stored, primitive, chunks);
    }

    /**
     * Lightweight read-only view of an existing mask map for a resend worker.
     * The map is not copied; callers must pass an immutable or no-longer-mutated
     * snapshot (published snapshots and per-chunk pending base maps qualify).
     */
    public static PlayerVisibility view(UUID playerId, Map<Long, long[]> masks,
                                        double eyeX, double eyeY, double eyeZ) {
        PlayerVisibility view = new PlayerVisibility(playerId);
        view.installPrepared(prepare(masks));
        view.eyeX = eyeX;
        view.eyeY = eyeY;
        view.eyeZ = eyeZ;
        return view;
    }

    /**
     * O(1) immutable snapshot of an already published visibility. The mask
     * snapshot and chunk set are shared, never mutated, so a resend worker can
     * capture the exact state queued on the main thread without copying.
     */
    public static PlayerVisibility viewFrom(PlayerVisibility source) {
        PlayerVisibility view = new PlayerVisibility(source.playerId);
        view.masks = source.masks;
        view.primitiveMasks = source.primitiveMasks;
        view.chunks = source.chunks;
        view.eyeX = source.eyeX;
        view.eyeY = source.eyeY;
        view.eyeZ = source.eyeZ;
        return view;
    }

    public UUID playerId() {
        return playerId;
    }

    public static long sectionKey(int chunkX, int chunkZ, int sectionY) {
        return ((long) (chunkX & 0x3FFFFFF) << 38)
                | ((long) (chunkZ & 0x3FFFFFF) << 12)
                | ((sectionY + 2048) & 0xFFF);
    }

    public void publish(Map<Long, long[]> newMasks, double eyeX, double eyeY, double eyeZ, float yaw, float pitch) {
        publishPrepared(prepare(newMasks == null || newMasks.isEmpty() ? Collections.emptyMap()
                : Map.copyOf(newMasks)), eyeX, eyeY, eyeZ, yaw, pitch);
    }

    /**
     * Publishes an already immutable, shared mask map without copying it.
     * Used by the shared visibility cache; the caller must keep the map
     * immutable (arrays are copy-on-write in {@link SpaceVisibility}).
     */
    public void publishShared(Map<Long, long[]> sharedMasks, double eyeX, double eyeY, double eyeZ,
                              float yaw, float pitch) {
        publishPrepared(prepare(sharedMasks == null || sharedMasks.isEmpty() ? Collections.emptyMap()
                : sharedMasks), eyeX, eyeY, eyeZ, yaw, pitch);
    }

    /**
     * Publishes primitive structures built off-thread by {@link #prepare(Map)}.
     * The mask map must be an immutable or no-longer-mutated snapshot.
     */
    public void publishPrepared(Prepared prepared, double eyeX, double eyeY, double eyeZ,
                                float yaw, float pitch) {
        installPrepared(prepared);
        this.eyeX = eyeX;
        this.eyeY = eyeY;
        this.eyeZ = eyeZ;
        this.yaw = yaw;
        this.pitch = pitch;
        this.lastComputeNanos = System.nanoTime();
        this.epoch++;
    }

    private void installPrepared(Prepared prepared) {
        this.masks = prepared.masks();
        this.primitiveMasks = prepared.primitiveMasks();
        this.chunks = prepared.chunks();
    }

    public Map<Long, long[]> masks() {
        return masks;
    }

    public long[] mask(long sectionKey) {
        return primitiveMasks.get(sectionKey);
    }

    public boolean hasVisibilityInChunk(int chunkX, int chunkZ) {
        return chunks.contains(chunkKey(chunkX, chunkZ));
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    public boolean isVisible(int x, int y, int z) {
        long key = sectionKey(x >> 4, z >> 4, y >> 4);
        long[] mask = primitiveMasks.get(key);
        if (mask == null) {
            return false;
        }
        int i = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        return (mask[i >>> 6] & (1L << (i & 63))) != 0;
    }

    public long epoch() {
        return epoch;
    }

    public long lastComputeNanos() {
        return lastComputeNanos;
    }

    public double eyeX() {
        return eyeX;
    }

    public double eyeY() {
        return eyeY;
    }

    public double eyeZ() {
        return eyeZ;
    }

    public float yaw() {
        return yaw;
    }

    public float pitch() {
        return pitch;
    }

    public void clear() {
        masks = Collections.emptyMap();
        primitiveMasks = new Long2ObjectMap<>(0);
        chunks = new LongHashSet(0);
        epoch++;
    }
}