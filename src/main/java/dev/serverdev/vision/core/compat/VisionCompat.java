package dev.serverdev.vision.core.compat;

import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * The one place where the 1.21 API changes across the supported range.
 *
 * <p>{@link Entity#isTrackedBy(Player)} was added in 1.21.5. On 1.21.0–1.21.4
 * the same information is available through {@link Entity#getTrackedBy()}, so
 * the fast handle is resolved once and the fallback is only used where the
 * method genuinely does not exist.</p>
 */
public final class VisionCompat {
    private static final MethodHandle IS_TRACKED_BY = resolveFastPath();

    private VisionCompat() {
    }

    public static boolean isTrackedBy(Entity entity, Player observer) {
        if (entity == null || observer == null) {
            return false;
        }
        if (IS_TRACKED_BY == null) {
            return fallbackTrackedBy(entity, observer);
        }
        try {
            return (boolean) IS_TRACKED_BY.invokeExact(entity, observer);
        } catch (Throwable failure) {
            throw new IllegalStateException(
                    "Entity#isTrackedBy failed for " + entity.getUniqueId(), failure);
        }
    }

    static boolean fallbackTrackedBy(Entity entity, Player observer) {
        return entity.getTrackedBy().contains(observer);
    }

    public static boolean hasFastPath() {
        return IS_TRACKED_BY != null;
    }

    private static MethodHandle resolveFastPath() {
        try {
            return MethodHandles.lookup().findVirtual(
                    Entity.class,
                    "isTrackedBy",
                    MethodType.methodType(boolean.class, Player.class));
        } catch (NoSuchMethodException | IllegalAccessException missing) {
            return null;
        }
    }
}