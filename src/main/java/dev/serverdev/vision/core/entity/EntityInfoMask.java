package dev.serverdev.vision.core.entity;

import java.util.Locale;
import java.util.UUID;

/**
 * Pure rules and deterministic decoys for player-information hiding. No Bukkit or PacketEvents
 * types live here, so the policy is unit-testable and shared by every delivery path.
 */
public final class EntityInfoMask {
    public static final int INDEX_FLAGS = 0;
    public static final int INDEX_CUSTOM_NAME = 2;
    public static final int INDEX_CUSTOM_NAME_VISIBLE = 3;
    public static final int INDEX_POSE = 6;
    public static final int INDEX_LIVING_FLAGS = 8;
    public static final int INDEX_HEALTH = 9;
    public static final int INDEX_ARROWS = 12;
    public static final int INDEX_STINGERS = 13;
    public static final int INDEX_SLEEPING_POS = 14;
    public static final int INDEX_ABSORPTION = 17;
    public static final int INDEX_SCORE = 18;

    private EntityInfoMask() {
    }

    /** Metadata kept for rendering and for the vanilla nameplate in STRIPPED mode. */
    public static boolean isSafeMetadata(int index) {
        return index == INDEX_FLAGS
                || index == INDEX_CUSTOM_NAME
                || index == INDEX_CUSTOM_NAME_VISIBLE
                || index == INDEX_POSE;
    }

    /** Metadata indexes that reveal combat/status information and must be neutralised in STRIPPED. */
    public static boolean isStrippedMetadata(int index) {
        return index == INDEX_LIVING_FLAGS
                || index == INDEX_HEALTH
                || index == INDEX_ARROWS
                || index == INDEX_STINGERS
                || index == INDEX_SLEEPING_POS
                || index == INDEX_ABSORPTION
                || index == INDEX_SCORE;
    }

    /** Attribute keys whose values are replaced for a visible player. */
    public static boolean isSpoofedAttribute(String key) {
        if (key == null) {
            return false;
        }
        String k = key.toLowerCase(Locale.ROOT);
        return k.endsWith("max_health")
                || k.endsWith("max_absorption")
                || k.endsWith("armor_toughness")
                || k.endsWith("attack_damage")
                || k.endsWith("armor");
    }

    public static float decoyHealth(UUID observer, int entityId) {
        return 1.0f + (float) unit(observer, entityId, 1) * 19.0f;
    }

    public static float decoyAbsorption(UUID observer, int entityId) {
        return (float) unit(observer, entityId, 2) * 10.0f;
    }

    /** NameTags must always see a full stack; counts are deliberately constant. */
    public static int decoyCount(UUID observer, int entityId, int slot) {
        return 64;
    }

    public static double decoyMaxHealth(UUID observer, int entityId) {
        return 20.0 + unit(observer, entityId, 3) * 80.0;
    }

    public static double decoyMaxAbsorption(UUID observer, int entityId) {
        return unit(observer, entityId, 4) * 20.0;
    }

    public static double decoyArmor(UUID observer, int entityId) {
        return unit(observer, entityId, 5) * 30.0;
    }

    public static double decoyArmorToughness(UUID observer, int entityId) {
        return unit(observer, entityId, 6) * 20.0;
    }

    public static double decoyAttackDamage(UUID observer, int entityId) {
        return 1.0 + unit(observer, entityId, 7) * 49.0;
    }

    public static double decoyAttribute(String key, UUID observer, int entityId) {
        String k = key == null ? "" : key.toLowerCase(Locale.ROOT);
        if (k.endsWith("max_health")) {
            return decoyMaxHealth(observer, entityId);
        }
        if (k.endsWith("max_absorption")) {
            return decoyMaxAbsorption(observer, entityId);
        }
        if (k.endsWith("armor_toughness")) {
            return decoyArmorToughness(observer, entityId);
        }
        if (k.endsWith("attack_damage")) {
            return decoyAttackDamage(observer, entityId);
        }
        return decoyArmor(observer, entityId);
    }

    /** Stable unit value in [0, 1) for one observer/target/field triple. */
    public static double unit(UUID observer, int entityId, int salt) {
        long h = observer.getMostSignificantBits()
                ^ Long.rotateLeft(observer.getLeastSignificantBits(), 29)
                ^ ((long) entityId * 0x9E3779B97F4A7C15L)
                ^ ((long) salt * 0xBF58476D1CE4E5B9L);
        long z = mix(h);
        return (z >>> 11) * 0x1.0p-53;
    }

    private static long mix(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
