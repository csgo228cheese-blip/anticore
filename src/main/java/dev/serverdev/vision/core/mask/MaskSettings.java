package dev.serverdev.vision.core.mask;

/**
 * @param surfaceLayers number of blocks below a column's top that always stay real
 * @param fillStateId   explicit protocol fill state, or a negative value to use
 *                      the section's dominant natural material
 * @param hideTileEntities strip tile entities that belong to hidden blocks
 */
public record MaskSettings(int surfaceLayers, int fillStateId, boolean hideTileEntities) {
    public MaskSettings {
        if (surfaceLayers < 0) {
            surfaceLayers = 0;
        }
    }
}