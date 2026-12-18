package dev.serverdev.vision.core.occlusion;

/**
 * Provider of immutable occlusion masks for 16x16x16 sections.
 * Implementations may build masks lazily; {@link RayCaster} calls this on the thread that owns the source
 * (always the server main thread for the Bukkit-backed implementation).
 */
public interface OcclusionSource {
    /**
     * @return the mask of the section with the given section coordinates (block coordinates >> 4).
     *         Never null; returns {@link SectionMask#EMPTY} for air/unloaded/out-of-range sections.
     */
    SectionMask section(int sectionX, int sectionY, int sectionZ);
}

