package dev.serverdev.vision.core.mask;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.HeightmapType;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.DataPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.GlobalPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.ListPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.Palette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.PaletteType;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.SingletonPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.storage.BitStorage;
import dev.serverdev.vision.core.visibility.PlayerVisibility;
import dev.serverdev.vision.core.world.ChunkData;
import dev.serverdev.vision.core.world.SectionData;

import java.util.ArrayList;
import java.util.List;

/**
 * Produces the per-player, per-column packet data.
 *
 * <p>Only blocks that are below the protected surface layer and not visible to
 * the player are replaced. The top of every column (minimaps) and every block
 * reached by the visibility pass stay real.</p>
 */
public final class ChunkMasker {
    private ChunkMasker() {
    }

    public static Column mask(Column column, ChunkData data, PlayerVisibility visibility,
                              MaskSettings settings, ClientVersion version) {
        data.lockSections();
        try {
            // The player-independent base is always built from the cached real
            // sections, never from a per-player column returned by an earlier
            // layer (AntiXray may have restored ores for one specific viewer).
            BaseChunk[] source = data.sections();
            BaseChunk[] result = source.clone();
            int minSectionY = data.minSectionY();
            int layers = settings.surfaceLayers();
            int highestProtected = data.maxSurfaceY() - layers;
            for (int i = 0; i < result.length; i++) {
                int sectionY = minSectionY + i;
                int baseY = sectionY << 4;
                if (baseY > highestProtected) {
                    continue;
                }
                boolean anyHidden = false;
                for (int z = 0; z < 16 && !anyHidden; z++) {
                    for (int x = 0; x < 16; x++) {
                        if (data.surfaceY(x, z) - layers >= baseY) {
                            anyHidden = true;
                            break;
                        }
                    }
                }
                if (!anyHidden) {
                    continue;
                }
                long[] visible = visibility == null ? null
                        : visibility.mask(PlayerVisibility.sectionKey(data.chunkX(), data.chunkZ(), sectionY));
                boolean fullyBelow = !settings.hasExempt() && !data.sectionTouchesGrassBand(baseY, layers);
                if (fullyBelow) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            if (data.surfaceY(x, z) - layers < baseY + 15) {
                                fullyBelow = false;
                                break;
                            }
                        }
                        if (!fullyBelow) {
                            break;
                        }
                    }
                }
                SectionData sectionData = data.section(i);
                int fill = settings.fillStateId() > 0 ? settings.fillStateId()
                        : (sectionData != null && sectionData.fillStateId() > 0 ? sectionData.fillStateId()
                        : data.defaultFillStateId());
                if (fullyBelow && visible == null && !data.hasFloatingIslands() && !settings.hasExempt()) {
                    result[i] = hiddenSection(source[i], data, sectionData, fill, baseY, version);
                    continue;
                }
                result[i] = mixedSection(source[i], data, sectionData, visible, settings, baseY, version);
            }
            TileEntity[] tiles = settings.hideTileEntities()
                    ? filterTileEntities(column.getTileEntities(), data, visibility, layers, settings)
                    : column.getTileEntities();
            return rebuild(column, result, tiles);
        } finally {
            data.unlockSections();
        }
    }

    private static BaseChunk mixedSection(BaseChunk source, ChunkData data, SectionData sectionData,
                                          long[] visible, MaskSettings settings, int baseY, ClientVersion version) {
        BaseChunk copy = copyCompact(source, version);
        int nonAir = 0;
        int layers = settings.surfaceLayers();
        int fill = settings.fillStateId() > 0 ? settings.fillStateId()
                : (sectionData != null && sectionData.fillStateId() > 0 ? sectionData.fillStateId()
                : data.defaultFillStateId());
        for (int y = 0; y < 16; y++) {
            int worldY = baseY + y;
            for (int z = 0; z < 16; z++) {
                int worldZ = (data.chunkZ() << 4) + z;
                for (int x = 0; x < 16; x++) {
                    int surface = data.surfaceY(x, z);
                    boolean protectedBlock = worldY > surface - layers
                            || data.isGrassProtected(x, worldY, z, layers);
                    boolean floatingGap = data.isFloatingGap(x, worldY, z);
                    boolean exempt = settings.hasExempt()
                            && settings.isExempt((data.chunkX() << 4) + x, worldY, worldZ);
                    if (exempt) {
                        int id = source == null ? 0 : source.getBlockId(x, y, z);
                        if (id != 0) {
                            nonAir++;
                        }
                        continue;
                    }
                    if (!protectedBlock && data.isFloatingPillar(x, worldY, z)) {
                        // A 1x1 terrain pillar standing inside an open gap under
                        // a floating island is not a natural island surface:
                        // replace it with the surrounding gap medium (air or
                        // water) so no thin column remains connecting it to the
                        // ground.
                        int medium = 0;
                        if (x > 0 && data.isFloatingGap(x - 1, worldY, z)) {
                            medium = source == null ? 0 : source.getBlockId(x - 1, y, z);
                        } else if (x < 15 && data.isFloatingGap(x + 1, worldY, z)) {
                            medium = source == null ? 0 : source.getBlockId(x + 1, y, z);
                        } else if (z > 0 && data.isFloatingGap(x, worldY, z - 1)) {
                            medium = source == null ? 0 : source.getBlockId(x, y, z - 1);
                        } else if (z < 15 && data.isFloatingGap(x, worldY, z + 1)) {
                            medium = source == null ? 0 : source.getBlockId(x, y, z + 1);
                        }
                        copy.set(x, y, z, medium);
                        if (medium != 0) {
                            nonAir++;
                        }
                        continue;
                    }
                    int idx = SectionData.index(x, y, z);
                    boolean visibleBlock = false;
                    if (!protectedBlock && !floatingGap && visible != null) {
                        visibleBlock = (visible[idx >>> 6] & (1L << (idx & 63))) != 0;
                    }
                    if (protectedBlock || floatingGap || visibleBlock) {
                        int id = source == null ? 0 : source.getBlockId(x, y, z);
                        if (id != 0) {
                            nonAir++;
                        }
                    } else if (sectionData != null && !sectionData.isAirIndex(idx)) {
                        int id = source == null ? 0 : source.getBlockId(x, y, z);
                        if (data.isPreservableState(x, worldY, z, id)) {
                            // Keep rock/soil variety (granite, diorite, andesite,
                            // gravel, dirt, deepslate, ...) visible. Liquids,
                            // dripstone spikes and other non-full blocks are
                            // hidden with fill instead of staying exposed.
                            nonAir++;
                        } else {
                            copy.set(x, y, z, fill);
                            if (fill != 0) {
                                nonAir++;
                            }
                        }
                    } else {
                        // Hidden air always becomes fill so caves (and the air
                        // above hidden lakes) stay sealed. Visible liquids are
                        // preserved through their visibility bits; no blanket
                        // gap is kept above hidden liquids.
                        // DataPalette.set may resize and replace its storage; always
                        // go through Chunk_v1_18#set instead of holding palette.storage.
                        copy.set(x, y, z, fill);
                        if (fill != 0) {
                            nonAir++;
                        }
                    }
                }
            }
        }
        if (copy instanceof Chunk_v1_18 chunk) {
            chunk.setBlockCount(nonAir);
        }
        return copy;
    }

    /**
     * Fully hidden section: open air becomes fill (caves hidden), non-terrain
     * blocks become fill (ores/chests hidden), natural terrain keeps its
     * original type so hidden rock does not turn into uniform stone.
     */
    private static BaseChunk hiddenSection(BaseChunk source, ChunkData data, SectionData sectionData,
                                           int fill, int baseY, ClientVersion version) {
        if (sectionData == null) {
            return filledSection(source, fill, version);
        }
        if (!sectionData.hasAir() && sectionData.terrainOnly() && source != null) {
            return source;
        }
        if (source == null) {
            return filledSection(null, fill, version);
        }
        BaseChunk copy = copyCompact(source, version);
        long[] nonAirMask = sectionData.nonAir();
        int count = 0;
        for (int word = 0; word < 64; word++) {
            long solidBits = nonAirMask[word];
            long airBits = ~solidBits;
            if (airBits != 0) {
                long bits = airBits;
                while (bits != 0) {
                    int bit = Long.numberOfTrailingZeros(bits);
                    bits &= bits - 1;
                    int idx = (word << 6) | bit;
                    int x = idx & 15;
                    int y = (idx >> 8) & 15;
                    int z = (idx >> 4) & 15;
                    copy.set(x, y, z, fill);
                    if (fill != 0) {
                        count++;
                    }
                }
            }
            while (solidBits != 0) {
                int bit = Long.numberOfTrailingZeros(solidBits);
                solidBits &= solidBits - 1;
                int idx = (word << 6) | bit;
                int x = idx & 15;
                int y = (idx >> 8) & 15;
                int z = (idx >> 4) & 15;
                int id = source.getBlockId(x, y, z);
                if (data.isPreservableState(x, baseY + y, z, id)) {
                    count++;
                } else {
                    copy.set(x, y, z, fill);
                    if (fill != 0) {
                        count++;
                    }
                }
            }
        }
        if (copy instanceof Chunk_v1_18 chunk) {
            chunk.setBlockCount(count);
        }
        return copy;
    }

    private static BaseChunk filledSection(BaseChunk source, int fill, ClientVersion version) {
        DataPalette palette = new DataPalette(new SingletonPalette(fill), null, PaletteType.CHUNK);
        DataPalette biomes = source instanceof Chunk_v1_18 chunk ? chunk.getBiomeData() : emptyBiomes(version);
        Chunk_v1_18 section = new Chunk_v1_18(version, fill == 0 ? 0 : SectionData.VOLUME, 0, palette, biomes);
        return section;
    }

    private static DataPalette emptyBiomes(ClientVersion version) {
        return new DataPalette(new SingletonPalette(0), null, PaletteType.getBiomePaletteType(version));
    }

    private static BaseChunk emptySection(ClientVersion version) {
        return new Chunk_v1_18(version, 0, 0,
                new DataPalette(new SingletonPalette(0), null, PaletteType.CHUNK), emptyBiomes(version));
    }

    /** Copy of a section with its compact palette preserved, safe to mutate per player. */
    public static BaseChunk copySection(BaseChunk source, ClientVersion version) {
        return copyCompact(source, version);
    }

    public static BaseChunk copyCompact(BaseChunk source, ClientVersion version) {
        if (source == null) {
            return emptySection(version);
        }
        if (!(source instanceof Chunk_v1_18 chunk)) {
            BaseChunk copy = BaseChunk.create();
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        copy.set(x, y, z, source.getBlockId(x, y, z));
                    }
                }
            }
            return copy;
        }
        DataPalette data = chunk.getChunkData();
        if (data == null || data.palette == null) {
            return new Chunk_v1_18(version, chunk.getBlockCount(), chunk.getFluidCount(),
                    new DataPalette(new SingletonPalette(0), null, PaletteType.CHUNK), chunk.getBiomeData());
        }
        Palette palette = data.palette;
        DataPalette copyPalette;
        if (palette instanceof SingletonPalette single) {
            // Singleton sections legitimately have no storage; preserve their state
            // instead of turning them into an empty list palette (palette size 0).
            copyPalette = new DataPalette(new SingletonPalette(single.idToState(0)), null, PaletteType.CHUNK);
        } else if (data.storage == null) {
            int state = palette.size() > 0 ? palette.idToState(0) : 0;
            copyPalette = new DataPalette(new SingletonPalette(state), null, PaletteType.CHUNK);
        } else if (palette instanceof GlobalPalette) {
            // Keep the source bit width: 26.x state ids exceed 15 bits and the
            // client/encoder packs the global palette with the stream's width.
            int bits = data.storage.getBitsPerEntry();
            BitStorage storage = new BitStorage(bits, SectionData.VOLUME, data.storage.getData().clone());
            copyPalette = new DataPalette(GlobalPalette.INSTANCE, storage, PaletteType.CHUNK);
        } else {
            int bits = data.storage.getBitsPerEntry();
            int size = palette.size();
            int[] states = new int[size];
            for (int i = 0; i < size; i++) {
                states[i] = palette.idToState(i);
            }
            BitStorage storage = new BitStorage(bits, SectionData.VOLUME, data.storage.getData().clone());
            copyPalette = new DataPalette(new ListPalette(bits, states), storage, PaletteType.CHUNK);
        }
        return new Chunk_v1_18(version, chunk.getBlockCount(), chunk.getFluidCount(),
                copyPalette, chunk.getBiomeData());
    }

    private static TileEntity[] filterTileEntities(TileEntity[] tiles, ChunkData data,
                                                   PlayerVisibility visibility, int layers,
                                                   MaskSettings settings) {
        if (tiles == null || tiles.length == 0) {
            return tiles == null ? new TileEntity[0] : tiles;
        }
        List<TileEntity> kept = new ArrayList<>(tiles.length);
        for (TileEntity tile : tiles) {
            int x = tile.getX();
            int y = tile.getY();
            int z = tile.getZ();
            boolean protectedBlock = data.isProtected(x, y, z, layers);
            boolean visibleBlock = visibility != null && visibility.isVisible(x, y, z);
            if (protectedBlock || visibleBlock || settings.isExempt(x, y, z)) {
                kept.add(tile);
            }
        }
        return kept.toArray(new TileEntity[0]);
    }

    /**
     * Restores only blocks that are actually visible for one player onto a
     * shared, player-independent base column. The base (hidden terrain) is
     * built once per chunk; this method copies only sections that contain a
     * visible block whose original state differs from the base.
     */
    public static Column reveal(Column base, Column original, ChunkData data, PlayerVisibility visibility,
                                MaskSettings settings, ClientVersion version) {
        BaseChunk[] baseChunks = base.getChunks();
        BaseChunk[] originalChunks = original.getChunks();
        BaseChunk[] result = baseChunks.clone();
        boolean changed = false;
        int layers = settings.surfaceLayers();
        int minSurface = data.minSurfaceY();
        int maxSurface = data.maxSurfaceY();
        for (int i = 0; i < result.length; i++) {
            int sectionY = data.minSectionY() + i;
            int baseY = sectionY << 4;
            // Only sections overlapping the protected surface band need the
            // protected-cell overlay; everything else is decided by the mask.
            boolean hasProtected = layers > 0 && baseY <= maxSurface
                    && baseY + 15 >= minSurface - layers + 1;
            long[] mask = visibility == null ? null
                    : visibility.mask(PlayerVisibility.sectionKey(data.chunkX(), data.chunkZ(), sectionY));
            if (mask == null && !hasProtected) {
                continue;
            }
            BaseChunk baseSection = baseChunks[i];
            BaseChunk originalSection = originalChunks[i];
            if (originalSection == null) {
                continue;
            }
            if (mask != null && allVisible(mask)) {
                if (baseSection != originalSection) {
                    result[i] = originalSection;
                    changed = true;
                }
                continue;
            }
            BaseChunk copy = null;
            if (mask != null) {
                for (int word = 0; word < 64; word++) {
                    long bits = mask[word];
                    while (bits != 0) {
                        int bit = Long.numberOfTrailingZeros(bits);
                        bits &= bits - 1;
                        int index = (word << 6) | bit;
                        int x = index & 15;
                        int y = (index >> 8) & 15;
                        int z = (index >> 4) & 15;
                        int originalId = originalSection.getBlockId(x, y, z);
                        int baseId = baseSection == null ? 0 : baseSection.getBlockId(x, y, z);
                        if (originalId == baseId) {
                            continue;
                        }
                        if (copy == null) {
                            copy = copyCompact(baseSection, version);
                            result[i] = copy;
                        }
                        copy.set(x, y, z, originalId);
                        changed = true;
                    }
                }
            }
            if (hasProtected) {
                // The shared base keeps the real surface band, but the incoming
                // column already carries AntiXray's per-player ore decision for
                // those cells. Overlaying it stops the protected band from
                // re-revealing buried ores that AntiXray hid.
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int surface = data.surfaceY(x, z);
                        int from = Math.max(baseY, surface - layers + 1);
                        int to = Math.min(baseY + 15, surface);
                        for (int worldY = from; worldY <= to; worldY++) {
                            int y = worldY - baseY;
                            int originalId = originalSection.getBlockId(x, y, z);
                            int baseId = baseSection == null ? 0 : baseSection.getBlockId(x, y, z);
                            if (originalId == baseId) {
                                continue;
                            }
                            if (copy == null) {
                                copy = copyCompact(baseSection, version);
                                result[i] = copy;
                            }
                            copy.set(x, y, z, originalId);
                            changed = true;
                        }
                    }
                }
            }
        }
        if (!changed) {
            return base;
        }
        TileEntity[] tiles = settings.hideTileEntities()
                ? filterTileEntities(original.getTileEntities(), data, visibility, layers, settings)
                : original.getTileEntities();
        return rebuild(base, result, tiles);
    }

    private static boolean allVisible(long[] mask) {
        for (long word : mask) {
            if (word != -1L) {
                return false;
            }
        }
        return true;
    }

    /** Rebuilds a column with replaced sections while preserving heightmaps/biomes. */
    public static Column rebuildColumn(Column source, BaseChunk[] chunks, TileEntity[] tiles) {
        return rebuild(source, chunks, tiles);
    }

    private static Column rebuild(Column source, BaseChunk[] chunks, TileEntity[] tiles) {
        if (source.hasHeightMaps()) {
            var heightmaps = source.getHeightmaps();
            if (heightmaps != null && !heightmaps.isEmpty()) {
                return new Column(source.getX(), source.getZ(), source.isFullChunk(), chunks, tiles, heightmaps);
            }
            return new Column(source.getX(), source.getZ(), source.isFullChunk(), chunks, tiles, source.getHeightMaps());
        }
        if (source.hasBiomeData()) {
            if (source.getBiomeDataBytes() != null) {
                return new Column(source.getX(), source.getZ(), source.isFullChunk(), chunks, tiles, source.getBiomeDataBytes());
            }
            return new Column(source.getX(), source.getZ(), source.isFullChunk(), chunks, tiles, source.getBiomeDataInts());
        }
        return new Column(source.getX(), source.getZ(), source.isFullChunk(), chunks, tiles);
    }

    /**
     * Convenience for single block-change packets.
     */
    public static boolean shouldHide(ChunkData data, PlayerVisibility visibility, int x, int y, int z, int layers) {
        if (data == null) {
            return false;
        }
        if (data.isProtected(x, y, z, layers)) {
            return false;
        }
        return visibility == null || !visibility.isVisible(x, y, z);
    }
}

