package dev.serverdev.vision.core.block;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.MaterialType;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;

import java.util.EnumSet;
import java.util.HashSet;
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
    private final Set<String> transparentNames;
    private final Set<String> opaqueNames;
    /**
     * Global ids are well below this bound on every vanilla version; larger
     * ids bypass the cache. Flags use bits up to 1 &lt;&lt; 11
     * (WATER/TERRAIN/GRASS/TRANSPARENT_OVERRIDE), so the cache must not be a
     * byte array: truncating to 8 bits silently dropped TERRAIN and WATER and
     * made hidden lava/terrain look like non-terrain fill.
     */
    private final short[] cache = new short[131_072];

    public BlockClassifier(ClientVersion version) {
        this(version, Set.of(), Set.of());
    }

    /**
     * @param transparent block names (with or without {@code minecraft:}) forced
     *                    transparent: rays pass through them like water and they
     *                    never define the landscape surface
     * @param opaque      block names forced opaque, overriding built-in
     *                    see-through materials
     */
    public BlockClassifier(ClientVersion version, Set<String> transparent, Set<String> opaque) {
        this.version = version;
        Set<String> transparentSet = normalizeNames(transparent);
        Set<String> opaqueSet = new HashSet<>(normalizeNames(opaque));
        opaqueSet.removeAll(transparentSet);
        this.transparentNames = Set.copyOf(transparentSet);
        this.opaqueNames = Set.copyOf(opaqueSet);
    }

    /** Normalises config/protocol block names to the bare lower-case name. */
    public static String normalizeName(String raw) {
        if (raw == null) {
            return "";
        }
        String name = raw.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        if (name.startsWith("minecraft:")) {
            name = name.substring("minecraft:".length());
        }
        return name;
    }

    private static Set<String> normalizeNames(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> result = new HashSet<>();
        for (String value : raw) {
            String name = normalizeName(value);
            if (!name.isEmpty()) {
                result.add(name);
            }
        }
        return result;
    }

    /**
     * Returns the flags for a protocol block state id.
     */
    public int flags(int stateId) {
        if (stateId >= 0 && stateId < cache.length) {
            return cachedFlags(cache, stateId, this::classify);
        }
        return classify(stateId);
    }

    /** Cache lookup shared with tests; keeps every flag bit (TERRAIN is bit 9). */
    static int cachedFlags(short[] cache, int stateId, java.util.function.IntUnaryOperator classifier) {
        short cached = cache[stateId];
        if (cached != 0) {
            return cached & 0xFFFF;
        }
        int flags = classifier.applyAsInt(stateId);
        cache[stateId] = (short) flags;
        return flags;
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
        String name = normalizeName(type.getName());
        boolean liquid = material != null && LIQUID_MATERIALS.contains(material);
        boolean transparent = isTransparent(material, name);
        // Every liquid, including lava, is see-through for visibility: a lava
        // block is rendered shorter than a full cube and the blocks below it
        // are lava too. Treating lava as an occluder hid those lower blocks and
        // cut visible lava lakes into stone-banded slices.
        boolean occluding = !liquid && !transparent;
        boolean tree = isTreeName(name);
        int flags = 0;
        if (liquid) {
            flags |= BlockFlags.LIQUID;
        }
        if (material == MaterialType.LAVA) {
            flags |= BlockFlags.OPAQUE_FLUID;
        } else if (liquid) {
            flags |= BlockFlags.WATER;
        }
        if (tree) {
            flags |= BlockFlags.TREE;
        }
        if (occluding) {
            flags |= BlockFlags.OCCLUDING;
        } else {
            flags |= BlockFlags.VISIBLE_MEDIA;
        }
        if (occluding && !liquid && !tree) {
            flags |= BlockFlags.LANDSCAPE;
        }
        if (isNaturalName(name)) {
            flags |= BlockFlags.NATURAL;
        }
        if (isTerrainName(name)) {
            flags |= BlockFlags.TERRAIN;
        }
        if (isGrassName(name)) {
            flags |= BlockFlags.GRASS;
        }
        if (!name.isEmpty()) {
            if (transparentNames.contains(name)) {
                flags = transparentFlags(flags);
                if ((flags & BlockFlags.AIR) == 0) {
                    flags |= BlockFlags.TRANSPARENT_OVERRIDE;
                }
            } else if (opaqueNames.contains(name)) {
                flags = opaqueFlags(flags);
            }
        }
        return flags;
    }

    /**
     * Applies transparent semantics to a classified block: like water it does
     * not occlude rays, is visible media and never defines the landscape
     * surface or the grass ground anchor.
     */
    public static int transparentFlags(int flags) {
        if ((flags & BlockFlags.AIR) != 0) {
            return flags;
        }
        flags &= ~(BlockFlags.OCCLUDING | BlockFlags.LANDSCAPE | BlockFlags.GRASS);
        flags |= BlockFlags.VISIBLE_MEDIA;
        return flags;
    }

    /**
     * Applies opaque semantics to a classified block: it occludes rays and, for
     * non-liquid non-tree blocks, defines the landscape surface again.
     */
    public static int opaqueFlags(int flags) {
        if ((flags & BlockFlags.AIR) != 0) {
            return flags;
        }
        flags &= ~BlockFlags.VISIBLE_MEDIA;
        flags |= BlockFlags.OCCLUDING;
        if ((flags & BlockFlags.LIQUID) == 0 && (flags & BlockFlags.TREE) == 0) {
            flags |= BlockFlags.LANDSCAPE;
        } else {
            flags &= ~BlockFlags.LANDSCAPE;
        }
        return flags;
    }

    /**
     * Natural terrain blocks keep their original type when hidden. Ores and
     * valuable blocks are excluded so they are still replaced by fill.
     */
    public static boolean isTerrainName(String name) {
        if (name.contains("_ore") || name.equals("ancient_debris") || name.startsWith("raw_")
                || name.equals("gilded_blackstone") || name.contains("chest") || name.contains("spawner")) {
            return false;
        }
        return name.equals("stone") || name.equals("granite") || name.equals("diorite")
                || name.equals("andesite") || name.contains("deepslate") || name.contains("tuff")
                || name.equals("calcite") || name.contains("dripstone")
                || name.contains("dirt") || name.equals("grass_block") || name.equals("podzol")
                || name.equals("mycelium") || name.equals("mud") || name.equals("packed_mud")
                || name.equals("clay") || name.equals("gravel") || name.contains("sand")
                || name.equals("moss_block") || name.equals("moss_carpet")
                || name.contains("snow") || name.contains("ice")
                || name.equals("water") || name.equals("lava") || name.equals("bubble_column")
                || name.equals("netherrack") || name.contains("basalt") || name.equals("blackstone")
                || name.equals("end_stone") || name.equals("soul_sand") || name.equals("soul_soil")
                || name.equals("magma_block") || name.equals("amethyst_block")
                || name.equals("budding_amethyst") || name.contains("terracotta")
                || name.contains("leaves") || name.endsWith("_log") || name.endsWith("_wood")
                || name.contains("mushroom_block") || name.equals("mangrove_roots")
                || name.equals("bamboo_block");
    }

    /** Grass block is the primary natural ground-surface anchor. */
    public static boolean isGrassName(String name) {
        return "grass_block".equals(name);
    }

    /** Tree parts never define the terrain surface of a column. */
    public static boolean isTreeName(String name) {
        return name.contains("leaves")
                || name.endsWith("_log")
                || name.endsWith("_wood")
                || name.contains("mushroom_block")
                || name.contains("mushroom_stem")
                || name.contains("mangrove_roots")
                || name.equals("bamboo_block")
                || name.endsWith("_sapling")
                || name.contains("azalea");
    }

    static boolean isTransparent(MaterialType material, String name) {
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
                || name.equals("short_grass")
                || name.equals("tall_grass")
                || name.equals("grass")
                || name.contains("vine")
                || name.contains("kelp")
                || name.contains("seagrass")
                || (name.contains("coral") && !name.endsWith("_block"))
                || name.equals("brown_mushroom")
                || name.equals("red_mushroom")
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
                // Spikes are opened/transparent shape-wise like a trapdoor: a
                // dripstone curtain must not block sight into a cave. The
                // full solid dripstone_block stays opaque.
                || name.equals("pointed_dripstone")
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

    /**
     * Natural blocks that are safe as a section fill material. This is an
     * explicit list of full, opaque, non-luminous cubes: suffix matching on
     * "stone" used to match pointed_dripstone, which turned hidden dripstone
     * cave sections into a solid cube of stalactites.
     */
    static boolean isNaturalName(String name) {
        return switch (name) {
            case "stone", "granite", "diorite", "andesite", "deepslate", "tuff", "calcite",
                 "dripstone_block", "dirt", "coarse_dirt", "rooted_dirt", "grass_block",
                 "podzol", "mycelium", "mud", "packed_mud", "clay", "gravel", "sand",
                 "red_sand", "sandstone", "red_sandstone", "smooth_stone", "smooth_sandstone",
                 "smooth_red_sandstone", "moss_block", "snow_block", "netherrack", "basalt",
                 "smooth_basalt", "blackstone", "end_stone", "soul_sand", "soul_soil",
                 "terracotta" -> true;
            default -> name.endsWith("_terracotta") && !name.startsWith("glazed_");
        };
    }
}