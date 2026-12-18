package dev.serverdev.vision.core.block;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.MaterialType;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/**
 * Translates protocol block-state ids into compact {@link BlockFlags}.
 *
 * <p>Occlusion is deliberately conservative: any block that is not explicitly
 * known to be see-through is treated as a full occluder. This avoids leaking
 * hidden terrain through stairs, fences, doors and other partial shapes while
 * keeping glass, leaves, water, plants and similar media non-occluding.</p>
 */
public final class BlockClassifier {
    private static final Set<MaterialType> NON_OCCLUDING_MATERIALS = EnumSet.of(
            MaterialType.AIR,
            MaterialType.STRUCTURAL_AIR,
            MaterialType.PORTAL,
            MaterialType.CLOTH_DECORATION,
            MaterialType.PLANT,
            MaterialType.WATER_PLANT,
            MaterialType.REPLACEABLE_PLANT,
            MaterialType.REPLACEABLE_FIREPROOF_PLANT,
            MaterialType.REPLACEABLE_WATER_PLANT,
            MaterialType.TOP_SNOW,
            MaterialType.FIRE,
            MaterialType.DECORATION,
            MaterialType.WEB,
            MaterialType.LEAVES,
            MaterialType.GLASS,
            MaterialType.ICE,
            MaterialType.SNOW,
            MaterialType.POWDER_SNOW,
            MaterialType.FROGSPAWN,
            MaterialType.SCULK,
            MaterialType.CACTUS,
            MaterialType.BAMBOO,
            MaterialType.BAMBOO_SAPLING
    );

    private static final Set<MaterialType> LIQUID_MATERIALS = EnumSet.of(
            MaterialType.WATER,
            MaterialType.BUBBLE_COLUMN,
            MaterialType.LAVA
    );

    private static final Set<MaterialType> NATURAL_MATERIALS = EnumSet.of(
            MaterialType.STONE,
            MaterialType.DIRT,
            MaterialType.GRASS,
            MaterialType.SAND,
            MaterialType.CLAY,
            MaterialType.MOSS,
            MaterialType.ICE_SOLID,
            MaterialType.SNOW
    );

    private final ClientVersion version;
    /** Global ids are well below this bound on every vanilla version; larger ids bypass the cache. */
    private final byte[] cache = new byte[131_072];

    public BlockClassifier(ClientVersion version) {
        this.version = version;
    }

    /**
     * Returns the flags for a protocol block state id.
     */
    public int flags(int stateId) {
        if (stateId >= 0 && stateId < cache.length) {
            byte cached = cache[stateId];
            if (cached != 0) {
                return cached & 0xFF;
            }
            int flags = classify(stateId);
            cache[stateId] = (byte) (flags == 0 ? 0xFF : flags);
            return flags;
        }
        return classify(stateId);
    }

    private int classify(int stateId) {
        WrappedBlockState state;
        try {
            state = WrappedBlockState.getByGlobalId(version, stateId, false);
        } catch (Throwable ignored) {
            return BlockFlags.OCCLUDING;
        }
        if (state == null) {
            return BlockFlags.OCCLUDING;
        }
        StateType type = state.getType();
        if (type == null) {
            return BlockFlags.OCCLUDING;
        }
        if (type.isAir()) {
            return BlockFlags.AIR;
        }
        MaterialType material = type.getMaterialType();
        String name = type.getName() == null ? "" : type.getName().toLowerCase(Locale.ROOT);
        boolean liquid = material != null && LIQUID_MATERIALS.contains(material);
        boolean transparent = isTransparent(material, name);
        boolean occluding = !liquid && !transparent;
        // Lava is visually opaque even though it is a fluid.
        if (material == MaterialType.LAVA) {
            occluding = true;
        }
        int flags = 0;
        if (liquid) {
            flags |= BlockFlags.LIQUID;
        }
        if (material == MaterialType.LAVA) {
            flags |= BlockFlags.OPAQUE_FLUID;
        }
        if (occluding) {
            flags |= BlockFlags.OCCLUDING;
        } else {
            flags |= BlockFlags.VISIBLE_MEDIA;
        }
        if (material != null && NATURAL_MATERIALS.contains(material) && isNaturalName(name)) {
            flags |= BlockFlags.NATURAL;
        }
        return flags;
    }

    private static boolean isTransparent(MaterialType material, String name) {
        if (material != null && NON_OCCLUDING_MATERIALS.contains(material)) {
            return true;
        }
        // Material types are coarse (e.g. WOOD covers doors and planks). Keep a
        // small name-based table for the visually open states that matter.
        return name.contains("glass")
                || name.contains("pane")
                || name.contains("leaves")
                || name.contains("water")
                || name.contains("lava")
                || name.contains("bubble_column")
                || name.contains("torch")
                || name.contains("lantern")
                || name.contains("candle")
                || name.contains("sign")
                || name.contains("banner")
                || name.contains("rail")
                || name.contains("carpet")
                || name.contains("flower")
                || name.contains("sapling")
                || name.contains("fern")
                || name.contains("grass")
                || name.contains("vine")
                || name.contains("kelp")
                || name.contains("seagrass")
                || name.contains("coral")
                || name.contains("mushroom")
                || name.contains("roots")
                || name.contains("sprouts")
                || name.contains("wheat")
                || name.contains("carrots")
                || name.contains("potatoes")
                || name.contains("beetroots")
                || name.contains("berry")
                || name.contains("lily_pad")
                || name.contains("tripwire")
                || name.contains("scaffolding")
                || name.contains("cobweb")
                || name.contains("chain")
                || name.contains("bars")
                || name.contains("fence")
                || name.contains("gate")
                || name.contains("door")
                || name.contains("trapdoor")
                || name.contains("button")
                || name.contains("pressure_plate")
                || name.contains("lever")
                || name.contains("redstone_wire")
                || name.contains("repeater")
                || name.contains("comparator")
                || name.contains("daylight_detector")
                || name.contains("slime_block")
                || name.contains("honey_block");
    }

    private static boolean isNaturalName(String name) {
        return name.endsWith("stone")
                || name.endsWith("deepslate")
                || name.endsWith("tuff")
                || name.endsWith("andesite")
                || name.endsWith("diorite")
                || name.endsWith("granite")
                || name.endsWith("calcite")
                || name.endsWith("dirt")
                || name.endsWith("grass_block")
                || name.endsWith("sand")
                || name.endsWith("gravel")
                || name.endsWith("clay")
                || name.endsWith("moss_block")
                || name.endsWith("snow_block")
                || name.endsWith("netherrack")
                || name.endsWith("basalt")
                || name.endsWith("blackstone")
                || name.endsWith("end_stone");
    }
}