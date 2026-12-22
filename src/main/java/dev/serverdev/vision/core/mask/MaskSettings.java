package dev.serverdev.vision.core.mask;

/**
 * @param surfaceLayers number of blocks below a column's top that always stay real
 * @param fillStateId   explicit protocol fill state, or a negative value to use
 *                      the section's dominant natural material
 * @param hideTileEntities strip tile entities that belong to hidden blocks
 * @param exempt        optional world-coordinate volumes kept completely real
 *                      (for example generated structures the server wants shown)
 */
public record MaskSettings(int surfaceLayers, int fillStateId, boolean hideTileEntities, Exempt exempt) {
    public MaskSettings {
        if (surfaceLayers < 0) {
            surfaceLayers = 0;
        }
    }

    public MaskSettings(int surfaceLayers, int fillStateId, boolean hideTileEntities) {
        this(surfaceLayers, fillStateId, hideTileEntities, null);
    }

    /** Volume predicate in world block coordinates. */
    public interface Exempt {
        boolean contains(int x, int y, int z);
    }

    public boolean hasExempt() {
        return exempt != null;
    }

    public boolean isExempt(int x, int y, int z) {
        return exempt != null && exempt.contains(x, y, z);
    }

    public MaskSettings withExempt(Exempt volume) {
        return new MaskSettings(surfaceLayers, fillStateId, hideTileEntities, volume);
    }
}
