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
    /**
     * The block is solid landscape: it defines the terrain surface of its
     * column. Water, leaves, logs and other tree parts are deliberately not
     * landscape so a canopy or an ocean never hides the ground below it.
     */
    public static final int LANDSCAPE = 1 << 6;
    /** The block is part of a tree (leaves, log, wood, giant mushroom, ...). */
    public static final int TREE = 1 << 7;
    /** The block is water or a bubble column (not lava). */
    public static final int WATER = 1 << 8;
    /**
     * Natural terrain material (stone variants, dirt, sand, gravel, water, ...).
     * Hidden terrain keeps its original block type so mines do not turn into a
     * uniform grey stone wall; only air and non-terrain blocks are replaced.
     */
    public static final int TERRAIN = 1 << 9;
    /**
     * Grass block: a strong natural ground-surface anchor. Used as an
     * additional signal (alongside the highest landscape block) for deciding
     * what is surface or near-surface, never as a replacement.
     */
    public static final int GRASS = 1 << 10;
    /**
     * The block state was made transparent by the configurable
     * {@code landscape.transparent-blocks} override.
     */
    public static final int TRANSPARENT_OVERRIDE = 1 << 11;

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

    public static boolean isLandscape(int flags) {
        return (flags & LANDSCAPE) != 0;
    }

    public static boolean isTree(int flags) {
        return (flags & TREE) != 0;
    }

    public static boolean isWater(int flags) {
        return (flags & WATER) != 0;
    }

    public static boolean isTerrain(int flags) {
        return (flags & TERRAIN) != 0;
    }

    public static boolean isGrass(int flags) {
        return (flags & GRASS) != 0;
    }

    public static boolean isTransparentOverride(int flags) {
        return (flags & TRANSPARENT_OVERRIDE) != 0;
    }
}