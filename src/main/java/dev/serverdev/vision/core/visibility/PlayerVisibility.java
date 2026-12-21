package dev.serverdev.vision.core.visibility;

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
    private volatile java.util.Set<Long> chunks = Collections.emptySet();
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
        view.masks = masks == null ? Collections.emptyMap() : masks;
        if (!view.masks.isEmpty()) {
            java.util.Set<Long> set = new java.util.HashSet<>();
            for (Long key : view.masks.keySet()) {
                int cx = (int) (key >> 38);
                int cz = (int) ((key << 26) >> 38);
                set.add(chunkKey(cx, cz));
            }
            view.chunks = java.util.Set.copyOf(set);
        }
        view.eyeX = eyeX;
        view.eyeY = eyeY;
        view.eyeZ = eyeZ;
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
        this.masks = newMasks == null || newMasks.isEmpty() ? Collections.emptyMap() : Map.copyOf(newMasks);
        this.chunks = chunksOf(this.masks);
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
        this.masks = sharedMasks == null || sharedMasks.isEmpty() ? Collections.emptyMap() : sharedMasks;
        this.chunks = chunksOf(this.masks);
        this.eyeX = eyeX;
        this.eyeY = eyeY;
        this.eyeZ = eyeZ;
        this.yaw = yaw;
        this.pitch = pitch;
        this.lastComputeNanos = System.nanoTime();
        this.epoch++;
    }

    private static java.util.Set<Long> chunksOf(Map<Long, long[]> masks) {
        if (masks.isEmpty()) {
            return Collections.emptySet();
        }
        java.util.Set<Long> set = new java.util.HashSet<>();
        for (Long key : masks.keySet()) {
            int cx = (int) (key >> 38);
            int cz = (int) ((key << 26) >> 38);
            set.add(chunkKey(cx, cz));
        }
        return java.util.Set.copyOf(set);
    }

    public Map<Long, long[]> masks() {
        return masks;
    }

    public long[] mask(long sectionKey) {
        return masks.get(sectionKey);
    }

    public boolean hasVisibilityInChunk(int chunkX, int chunkZ) {
        return chunks.contains(chunkKey(chunkX, chunkZ));
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    public boolean isVisible(int x, int y, int z) {
        long key = sectionKey(x >> 4, z >> 4, y >> 4);
        long[] mask = masks.get(key);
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
        chunks = Collections.emptySet();
        epoch++;
    }
}