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

    public PlayerVisibility(UUID playerId) {
        this.playerId = playerId;
    }

    /**
     * Lightweight read-only view of an existing mask map for a resend worker.
     * The map is not copied; callers must pass an immutable or no-longer-mutated
     * snapshot (published snapshots and per-chunk pending base maps qualify).
     */
    public static PlayerVisibility view(UUID playerId, Map<Long, long[]> masks,
                                        double eyeX, double eyeY, double eyeZ) {
        PlayerVisibility view = new PlayerVisibility(playerId);
        Map<Long, long[]> stored = masks == null ? Collections.emptyMap() : masks;
        view.masks = stored;
        view.primitiveMasks = primitiveOf(stored);
        view.chunks = chunksOf(stored);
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
        install(newMasks == null || newMasks.isEmpty() ? Collections.emptyMap() : Map.copyOf(newMasks));
        this.eyeX = eyeX;
        this.eyeY = eyeY;
        this.eyeZ = eyeZ;
        this.yaw = yaw;
        this.pitch = pitch;
        this.lastComputeNanos = System.nanoTime();
        this.epoch++;
    }

    /**
     * Publishes an already immutable, shared mask map without copying it.
     * Used by the shared visibility cache; the caller must keep the map
     * immutable (arrays are copy-on-write in {@link SpaceVisibility}).
     */
    public void publishShared(Map<Long, long[]> sharedMasks, double eyeX, double eyeY, double eyeZ,
                              float yaw, float pitch) {
        install(sharedMasks == null || sharedMasks.isEmpty() ? Collections.emptyMap() : sharedMasks);
        this.eyeX = eyeX;
        this.eyeY = eyeY;
        this.eyeZ = eyeZ;
        this.yaw = yaw;
        this.pitch = pitch;
        this.lastComputeNanos = System.nanoTime();
        this.epoch++;
    }

    private void install(Map<Long, long[]> stored) {
        Long2ObjectMap<long[]> primitive = primitiveOf(stored);
        LongHashSet chunkSet = chunksOf(stored);
        this.masks = stored;
        this.primitiveMasks = primitive;
        this.chunks = chunkSet;
    }

    private static Long2ObjectMap<long[]> primitiveOf(Map<Long, long[]> masks) {
        if (masks == null || masks.isEmpty()) {
            return new Long2ObjectMap<>(0);
        }
        Long2ObjectMap<long[]> primitive = new Long2ObjectMap<>(masks.size());
        for (Map.Entry<Long, long[]> entry : masks.entrySet()) {
            primitive.put(entry.getKey(), entry.getValue());
        }
        return primitive;
    }

    private static LongHashSet chunksOf(Map<Long, long[]> masks) {
        LongHashSet chunks = new LongHashSet(masks == null ? 0 : masks.size());
        if (masks == null || masks.isEmpty()) {
            return chunks;
        }
        for (Long key : masks.keySet()) {
            int cx = (int) (key >> 38);
            int cz = (int) ((key << 26) >> 38);
            chunks.add(chunkKey(cx, cz));
        }
        return chunks;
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