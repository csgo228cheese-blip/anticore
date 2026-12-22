package dev.serverdev.vision.anticore.config;

import dev.serverdev.vision.core.visibility.VisibilitySettings;

import java.util.Map;

public record PluginConfig(
        int configVersion,
        boolean enabled,
        VisibilitySettings visibility,
        int updateIntervalTicks,
        double movementThreshold,
        long maxComputeMillisPerTick,
        int workerThreads,
        int persistenceTicks,
        int maxCachedSections,
        LookAhead lookAhead,
        Resend resend,
        EntityInfo entityInfo,
        SharedCache sharedCache,
        boolean strictRaycast,
        Map<String, Boolean> worlds,
        Landscape landscape,
        boolean debug
) {
    public record LookAhead(boolean enabled, int ticks, double maxBlocks, int rayCount) {
    }

    /**
     * @param transparentBlocks block names forced transparent (rays pass
     *                          through like water; never define landscape surface)
     * @param opaqueBlocks      block names forced opaque, overriding built-in
     *                          see-through materials
     * @param playerBuildsTransparent treat blocks placed by players as transparent
     */
    public record Landscape(java.util.Set<String> transparentBlocks, java.util.Set<String> opaqueBlocks,
                            boolean playerBuildsTransparent) {
        public Landscape {
            transparentBlocks = transparentBlocks == null ? java.util.Set.of() : java.util.Set.copyOf(transparentBlocks);
            opaqueBlocks = opaqueBlocks == null ? java.util.Set.of() : java.util.Set.copyOf(opaqueBlocks);
        }
    }

    public record Resend(int maxChunksPerTick, int minChangedBlocks, int maxChunksPerUpdate) {
    }

    public record EntityInfo(boolean spoofVisible) {
    }

    public record SharedCache(boolean enabled, int maxEntries, double cellSize) {
    }

    public boolean worldEnabled(String worldName) {
        return worlds.getOrDefault(worldName, true);
    }
}