package dev.serverdev.vision.core.block;

/**
 * Compact per-state flags used by the visibility engine.
 *
 * <p>Every block state is classified once and cached. A single integer is kept
 * per state so the hot raycast loop only performs an array lookup.</p>
 */
public final class BlockFlags {
    /** The block is air or structural air and does not render. */
    public static final int AIR = 1;
    /** The block is water/lava/bubble column. */
    public static final int LIQUID = 1 << 1;
    /** The block stops a line of sight completely. */
    public static final int OCCLUDING = 1 << 2;
    /** The block is not air but does not stop a line of sight (glass, leaves, water, plants). */
    public static final int VISIBLE_MEDIA = 1 << 3;
    /** The block is a natural terrain block suitable as a fill material. */
    public static final int NATURAL = 1 << 4;
    /** The block is a fluid that renders opaque enough to stop sight (lava). */
    public static final int OPAQUE_FLUID = 1 << 5;

    private BlockFlags() {
    }

    public static boolean isAir(int flags) {
        return (flags & AIR) != 0;
    }

    public static boolean isOccluding(int flags) {
        return (flags & OCCLUDING) != 0;
    }

    public static boolean isVisibleMedia(int flags) {
        return (flags & VISIBLE_MEDIA) != 0;
    }

    public static boolean isLiquid(int flags) {
        return (flags & LIQUID) != 0;
    }

    public static boolean isNatural(int flags) {
        return (flags & NATURAL) != 0;
    }
}