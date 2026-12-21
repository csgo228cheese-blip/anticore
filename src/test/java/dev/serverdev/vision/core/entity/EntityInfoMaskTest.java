package dev.serverdev.vision.core.entity;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntityInfoMaskTest {
    private static final UUID OBSERVER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID OTHER = UUID.fromString("00000000-0000-0000-0000-000000000002");

    @Test
    void safeMetadataKeepsOnlyRenderingIndexes() {
        assertTrue(EntityInfoMask.isSafeMetadata(0));
        assertTrue(EntityInfoMask.isSafeMetadata(2));
        assertTrue(EntityInfoMask.isSafeMetadata(3));
        assertTrue(EntityInfoMask.isSafeMetadata(6));
        assertFalse(EntityInfoMask.isSafeMetadata(9));
        assertFalse(EntityInfoMask.isSafeMetadata(17));
    }

    @Test
    void strippedMetadataCoversHealthAndCombatFields() {
        assertTrue(EntityInfoMask.isStrippedMetadata(9));
        assertTrue(EntityInfoMask.isStrippedMetadata(12));
        assertTrue(EntityInfoMask.isStrippedMetadata(13));
        assertTrue(EntityInfoMask.isStrippedMetadata(14));
        assertTrue(EntityInfoMask.isStrippedMetadata(17));
        assertTrue(EntityInfoMask.isStrippedMetadata(18));
        assertFalse(EntityInfoMask.isStrippedMetadata(0));
    }

    @Test
    void spoofedAttributesMatchVersionedAndLegacyKeys() {
        assertTrue(EntityInfoMask.isSpoofedAttribute("generic.max_health"));
        assertTrue(EntityInfoMask.isSpoofedAttribute("minecraft:max_health"));
        assertTrue(EntityInfoMask.isSpoofedAttribute("generic.armor"));
        assertTrue(EntityInfoMask.isSpoofedAttribute("generic.armor_toughness"));
        assertTrue(EntityInfoMask.isSpoofedAttribute("generic.attack_damage"));
        assertTrue(EntityInfoMask.isSpoofedAttribute("generic.max_absorption"));
        assertFalse(EntityInfoMask.isSpoofedAttribute("generic.scale"));
        assertFalse(EntityInfoMask.isSpoofedAttribute("generic.movement_speed"));
    }

    @Test
    void decoysAreDeterministicPerObserverAndTarget() {
        assertEquals(EntityInfoMask.decoyHealth(OBSERVER, 42), EntityInfoMask.decoyHealth(OBSERVER, 42));
        assertEquals(EntityInfoMask.decoyCount(OBSERVER, 42, 1), EntityInfoMask.decoyCount(OBSERVER, 42, 1));
        assertFalse(EntityInfoMask.decoyHealth(OBSERVER, 42) == EntityInfoMask.decoyHealth(OTHER, 42));
        assertFalse(EntityInfoMask.decoyHealth(OBSERVER, 42) == EntityInfoMask.decoyHealth(OBSERVER, 43));
    }

    @Test
    void decoysStayInsidePlausibleRanges() {
        for (int entityId = 0; entityId < 500; entityId++) {
            float health = EntityInfoMask.decoyHealth(OBSERVER, entityId);
            assertTrue(health >= 1.0f && health <= 20.0f);
            float absorption = EntityInfoMask.decoyAbsorption(OBSERVER, entityId);
            assertTrue(absorption >= 0.0f && absorption <= 10.0f);
            for (int slot = 0; slot < 8; slot++) {
                int count = EntityInfoMask.decoyCount(OBSERVER, entityId, slot);
                assertTrue(count >= 2 && count <= 64);
            }
            double maxHealth = EntityInfoMask.decoyMaxHealth(OBSERVER, entityId);
            assertTrue(maxHealth >= 20.0 && maxHealth <= 100.0);
            assertTrue(EntityInfoMask.decoyArmor(OBSERVER, entityId) <= 30.0);
            assertTrue(EntityInfoMask.decoyAttackDamage(OBSERVER, entityId) <= 50.0);
        }
    }
}
