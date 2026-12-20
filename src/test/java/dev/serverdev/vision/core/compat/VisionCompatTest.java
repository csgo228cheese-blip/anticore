package dev.serverdev.vision.core.compat;

import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VisionCompatTest {
    @Test
    void fallbackUsesGetTrackedBy() {
        Player observer = player();
        Entity target = entity(Set.of(observer));

        assertTrue(VisionCompat.fallbackTrackedBy(target, observer));
        assertTrue(VisionCompat.isTrackedBy(target, observer));
    }

    @Test
    void fallbackReturnsFalseForObserverOutsideTrackingSet() {
        Player observer = player();
        Player other = player();
        Entity target = entity(Set.of(other));

        assertFalse(VisionCompat.fallbackTrackedBy(target, observer));
        assertFalse(VisionCompat.isTrackedBy(target, observer));
    }

    private static Player player() {
        return (Player) Proxy.newProxyInstance(
                VisionCompatTest.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "TestPlayer";
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Entity entity(Set<Player> tracked) {
        return (Entity) Proxy.newProxyInstance(
                VisionCompatTest.class.getClassLoader(),
                new Class<?>[]{Entity.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getTrackedBy" -> tracked;
                    case "isTrackedBy" -> args != null && args.length == 1 && tracked.contains(args[0]);
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "TestEntity";
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }
}