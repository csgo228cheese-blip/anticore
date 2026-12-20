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
        Map<String, Boolean> worlds,
        boolean debug
) {
    public record LookAhead(boolean enabled, int ticks, double maxBlocks, int rayCount) {
    }

    public record Resend(int maxChunksPerTick, int minChangedBlocks, int maxChunksPerUpdate) {
    }

    public boolean worldEnabled(String worldName) {
        return worlds.getOrDefault(worldName, true);
    }
}