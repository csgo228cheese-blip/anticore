package dev.serverdev.vision.core.world;

/**
 * Position-aware transparency rule applied on top of the state classifier.
 *
 * <p>It is used for blocks that are transparent because of where or how they
 * were placed (for example player-built blocks), not because of their block
 * type. A transparent cell behaves like water for line-of-sight rays: it does
 * not occlude, stays visible media and never defines the landscape surface.</p>
 */
@FunctionalInterface
public interface BlockTransparency {
    /** No cell is transparent by position. */
    BlockTransparency NONE = (x, y, z) -> false;

    /** True when the cell at world coordinates must be treated as transparent. */
    boolean isTransparent(int x, int y, int z);

    /** Resolves the transparency rule of one chunk; may return {@link #NONE}. */
    @FunctionalInterface
    interface Source {
        Source NONE = (chunkX, chunkZ) -> BlockTransparency.NONE;

        BlockTransparency forChunk(int chunkX, int chunkZ);
    }
}
