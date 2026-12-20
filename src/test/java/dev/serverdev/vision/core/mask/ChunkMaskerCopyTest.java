package dev.serverdev.vision.core.mask;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.DataPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.GlobalPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.PaletteType;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.SingletonPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.storage.BitStorage;
import dev.serverdev.vision.core.world.SectionData;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ChunkMaskerCopyTest {
    private static final ClientVersion VERSION = ClientVersion.V_26_3;

    private static DataPalette biome() {
        return new DataPalette(new SingletonPalette(0), null, PaletteType.getBiomePaletteType(VERSION));
    }

    @Test
    void keepsSingletonPaletteBlocksWhenCopying() {
        Chunk_v1_18 source = new Chunk_v1_18(VERSION, 4096, 0,
                new DataPalette(new SingletonPalette(1), null, PaletteType.CHUNK), biome());

        Chunk_v1_18 copy = (Chunk_v1_18) ChunkMasker.copyCompact(source, VERSION);

        assertEquals(1, copy.getBlockId(0, 0, 0));
        assertEquals(1, copy.getBlockId(15, 15, 15));
        copy.getChunkData().set(0, 0, 0, 33774);
        assertEquals(33774, copy.getBlockId(0, 0, 0));
        assertEquals(1, copy.getBlockId(1, 0, 0));
    }

    @Test
    void materialisesAnEmptySingletonSectionWhenFillingOneCell() {
        Chunk_v1_18 source = new Chunk_v1_18(VERSION, 0, 0,
                new DataPalette(new SingletonPalette(0), null, PaletteType.CHUNK), biome());

        Chunk_v1_18 copy = (Chunk_v1_18) ChunkMasker.copyCompact(source, VERSION);
        copy.getChunkData().set(0, 0, 0, 1);

        assertEquals(1, copy.getBlockId(0, 0, 0));
        assertEquals(0, copy.getBlockId(1, 0, 0));
    }

    @Test
    void preservesGlobalPaletteBitWidthAndHighStateIds() {
        BitStorage storage = new BitStorage(16, SectionData.VOLUME);
        storage.set(0, 33774);
        storage.set(1, 1);
        Chunk_v1_18 source = new Chunk_v1_18(VERSION, 2, 0,
                new DataPalette(GlobalPalette.INSTANCE, storage, PaletteType.CHUNK), biome());

        BaseChunk copy = ChunkMasker.copyCompact(source, VERSION);

        Chunk_v1_18 modernCopy = (Chunk_v1_18) copy;
        assertEquals(16, modernCopy.getChunkData().storage.getBitsPerEntry());
        assertEquals(33774, copy.getBlockId(0, 0, 0));
        assertEquals(1, copy.getBlockId(1, 0, 0));
    }
}
