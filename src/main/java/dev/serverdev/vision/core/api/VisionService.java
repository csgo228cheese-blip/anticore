package dev.serverdev.vision.core.api;

import java.util.UUID;

/**
 * Public bridge for companion modules (AntiESP, Orebfuscator adapters, ...).
 * Implementations are registered through Bukkit's {@code ServicesManager}.
 */
public interface VisionService {
    boolean isBlockVisible(UUID playerId, UUID worldId, int x, int y, int z);

    boolean hasLineOfSight(UUID playerId, UUID worldId,
                           double startX, double startY, double startZ,
                           double endX, double endY, double endZ);

    int surfaceY(UUID worldId, int x, int z);
}