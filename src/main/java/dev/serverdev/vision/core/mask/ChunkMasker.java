package dev.serverdev.vision.core.mask;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.HeightmapType;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.DataPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.GlobalPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.PaletteType;
import com.github.retrooper.packetevents.protocol.world.chunk.storage.BitStorage;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.SingletonPalette;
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
    /** Vanilla chunk global palette width for 1.18+ (ceil(log2(block state count))). */
    private static final int GLOBAL_BITS = 15;

    private ChunkMasker() {
    }

    public static Column mask(Column column, ChunkData data, PlayerVisibility visibility,
                              MaskSettings settings, ClientVersion version) {
        data.lockSections();
        try {
            BaseChunk[] source = column.getChunks();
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
                boolean fullyBelow = true;
                for (int z = 0; z < 16 && fullyBelow; z++) {
                    for (int x = 0; x < 16; x++) {
                        if (data.surfaceY(x, z) - layers < baseY + 15) {
                            fullyBelow = false;
                            break;
                        }
                    }
                }
                SectionData sectionData = data.section(i);
                int fill = settings.fillStateId() > 0 ? settings.fillStateId()
                        : (sectionData != null && sectionData.fillStateId() > 0 ? sectionData.fillStateId()
                        : data.defaultFillStateId());
                if (fullyBelow && visible == null) {
                    result[i] = filledSection(source[i], fill, version);
                    continue;
                }
                result[i] = mixedSection(source[i], data, visible, fill, layers, baseY, version);
            }
            TileEntity[] tiles = settings.hideTileEntities()
                    ? filterTileEntities(column.getTileEntities(), data, visibility, layers)
                    : column.getTileEntities();
            return rebuild(column, result, tiles);
        } finally {
            data.unlockSections();
        }
    }

    private static BaseChunk mixedSection(BaseChunk source, ChunkData data, long[] visible, int fill,
                                          int layers, int baseY, ClientVersion version) {
        BaseChunk copy = copyOf(source, version);
        DataPalette palette = copy instanceof Chunk_v1_18 chunk ? chunk.getChunkData() : null;
        int nonAir = 0;
        for (int y = 0; y < 16; y++) {
            int worldY = baseY + y;
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int surface = data.surfaceY(x, z);
                    boolean protectedBlock = worldY > surface - layers;
                    boolean visibleBlock = false;
                    if (!protectedBlock && visible != null) {
                        int idx = SectionData.index(x, y, z);
                        visibleBlock = (visible[idx >>> 6] & (1L << (idx & 63))) != 0;
                    }
                    if (protectedBlock || visibleBlock) {
                        int id = source == null ? 0 : source.getBlockId(x, y, z);
                        if (id != 0) {
                            nonAir++;
                        }
                    } else {
                        if (palette != null && palette.storage != null) {
                            palette.storage.set(SectionData.index(x, y, z), fill);
                        } else {
                            copy.set(x, y, z, fill);
                        }
                        nonAir++;
                    }
                }
            }
        }
        if (copy instanceof Chunk_v1_18 chunk) {
            chunk.setBlockCount(nonAir);
        }
        return copy;
    }

    private static BaseChunk filledSection(BaseChunk source, int fill, ClientVersion version) {
        DataPalette palette = new DataPalette(new SingletonPalette(fill), null, PaletteType.CHUNK);
        DataPalette biomes = source instanceof Chunk_v1_18 chunk ? chunk.getBiomeData() : PaletteType.BIOME.create();
        Chunk_v1_18 section = new Chunk_v1_18(version, SectionData.VOLUME, 0, palette, biomes);
        return section;
    }

    /** Copy of a section with a global palette, safe to mutate per player. */
    public static BaseChunk copySection(BaseChunk source, ClientVersion version) {
        return copyOf(source, version);
    }

    private static BaseChunk copyOf(BaseChunk source, ClientVersion version) {
        if (source == null) {
            return new Chunk_v1_18(version, 0, 0, PaletteType.CHUNK.create(), PaletteType.BIOME.create());
        }
        if (source instanceof Chunk_v1_18 chunk) {
            // Global palette keeps the copy O(4096) with no palette resizing.
            BitStorage storage = new BitStorage(GLOBAL_BITS, SectionData.VOLUME);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        storage.set(SectionData.index(x, y, z), chunk.getBlockId(x, y, z));
                    }
                }
            }
            DataPalette target = new DataPalette(GlobalPalette.INSTANCE, storage, PaletteType.CHUNK);
            Chunk_v1_18 copy = new Chunk_v1_18(version, chunk.getBlockCount(), chunk.getFluidCount(),
                    target, chunk.getBiomeData());
            return copy;
        }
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

    private static TileEntity[] filterTileEntities(TileEntity[] tiles, ChunkData data,
                                                   PlayerVisibility visibility, int layers) {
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
            if (protectedBlock || visibleBlock) {
                kept.add(tile);
            }
        }
        return kept.toArray(new TileEntity[0]);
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

