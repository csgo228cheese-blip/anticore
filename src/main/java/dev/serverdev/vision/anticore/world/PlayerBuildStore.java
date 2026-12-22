package dev.serverdev.vision.anticore.world;

import dev.serverdev.vision.core.world.BlockTransparency;
import dev.serverdev.vision.core.world.WorldData;
import org.bukkit.World;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.IntConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Persistent index of blocks placed by players.
 *
 * <p>When {@code landscape.player-builds-transparent} is enabled, positions in
 * this store are treated as transparent: rays pass through them like water and
 * they never define the landscape surface. Positions are tracked from Bukkit
 * block events and persisted per world under {@code player-builds/<uuid>.bin},
 * so builds stay transparent across restarts.</p>
 *
 * <p>Events run on the server thread; chunk masking and visibility workers read
 * the immutable section bitsets lock-free.</p>
 */
public final class PlayerBuildStore {
    private static final int MAGIC = 0x41434231;
    private static final int FORMAT_VERSION = 1;
    private static final int SENTINEL = Integer.MIN_VALUE;
    /** Maximum cells in a 16x16 chunk column of a 384-block world (24 sections). */
    private static final int MAX_CELLS_PER_CHUNK = 16 * 16 * 384;
    private static final int SAVE_ATTEMPTS = 20;
    private static final long SAVE_RETRY_MILLIS = 10L;

    private final Logger logger;
    private final Path directory;
    private final Map<UUID, WorldBuilds> worlds = new ConcurrentHashMap<>();
    private final Set<UUID> dirty = ConcurrentHashMap.newKeySet();
    private final Object saveLock = new Object();

    public PlayerBuildStore(Logger logger, File directory) {
        this.logger = logger;
        this.directory = directory.toPath();
    }

    /** Returns the per-world transparency source; loads persisted positions on first use. */
    public BlockTransparency.Source sourceFor(World world) {
        return worlds.computeIfAbsent(world.getUID(),
                id -> loadWorld(id, world.getMinHeight(), world.getMaxHeight()));
    }

    /** Records a player placement at the given block position. */
    public boolean add(World world, int x, int y, int z) {
        WorldBuilds builds = worlds.computeIfAbsent(world.getUID(),
                id -> loadWorld(id, world.getMinHeight(), world.getMaxHeight()));
        if (!builds.add(x, y, z)) {
            return false;
        }
        dirty.add(world.getUID());
        return true;
    }

    /** Removes player-build provenance at the given block position. */
    public boolean remove(World world, int x, int y, int z) {
        WorldBuilds builds = worlds.get(world.getUID());
        if (builds == null || !builds.remove(x, y, z)) {
            return false;
        }
        dirty.add(world.getUID());
        return true;
    }

    /** True when this exact position currently has player-build transparency. */
    public boolean touches(World world, int x, int y, int z) {
        WorldBuilds builds = worlds.get(world.getUID());
        return builds != null && builds.contains(x, y, z);
    }

    /** Writes all worlds changed since the previous save. */
    public void saveDirty() {
        for (UUID worldId : new ArrayList<>(dirty)) {
            if (!dirty.remove(worldId)) {
                continue;
            }
            WorldBuilds builds = worlds.get(worldId);
            if (builds != null && !saveWorld(builds)) {
                dirty.add(worldId);
            }
        }
    }

    /** Writes every loaded world. */
    public void saveAll() {
        for (WorldBuilds builds : worlds.values()) {
            if (saveWorld(builds)) {
                dirty.remove(builds.worldId);
            }
        }
    }

    /** Saves and drops one world (world unload). */
    public void unloadWorld(World world) {
        WorldBuilds builds = worlds.remove(world.getUID());
        if (builds != null) {
            if (saveWorld(builds)) {
                dirty.remove(builds.worldId);
            }
        }
    }

    /** Flushes every tracked world; called on plugin disable/reload. */
    public void close() {
        saveAll();
        worlds.clear();
        dirty.clear();
    }

    private boolean saveWorld(WorldBuilds builds) {
        synchronized (saveLock) {
            return writeWorld(builds);
        }
    }

    private Path fileFor(UUID worldId) {
        return directory.resolve(worldId + ".bin");
    }

    private WorldBuilds loadWorld(UUID worldId, int minHeight, int maxHeight) {
        WorldBuilds builds = new WorldBuilds(worldId, minHeight, maxHeight);
        Path file = fileFor(worldId);
        if (!Files.isRegularFile(file)) {
            return builds;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC) {
                logger.warning("Player build file " + file.getFileName() + " has an unknown format; ignored");
                return builds;
            }
            int format = in.readInt();
            if (format != FORMAT_VERSION) {
                logger.warning("Player build file " + file.getFileName() + " has unsupported format "
                        + format + "; ignored");
                return builds;
            }
            while (true) {
                int chunkX = in.readInt();
                int chunkZ = in.readInt();
                if (chunkX == SENTINEL && chunkZ == SENTINEL) {
                    break;
                }
                int count = in.readInt();
                if (count <= 0 || count > MAX_CELLS_PER_CHUNK) {
                    logger.warning("Player build file " + file.getFileName() + " has invalid chunk count "
                            + count + "; ignored");
                    return new WorldBuilds(worldId, minHeight, maxHeight);
                }
                for (int i = 0; i < count; i++) {
                    builds.loadPacked(chunkX, chunkZ, in.readInt());
                }
            }
        } catch (IOException | RuntimeException ex) {
            logger.log(Level.WARNING, "Could not read player build file " + file + "; starting empty", ex);
            return new WorldBuilds(worldId, minHeight, maxHeight);
        }
        return builds;
    }

    private boolean writeWorld(WorldBuilds builds) {
        List<SavedChunk> saved = new ArrayList<>();
        for (ChunkBuilds chunk : builds.chunks.values()) {
            if (chunk.isEmpty()) {
                continue;
            }
            IntList positions = new IntList();
            chunk.appendPacked(positions::add);
            if (!positions.isEmpty()) {
                saved.add(new SavedChunk(chunk.chunkX, chunk.chunkZ, positions.toArray()));
            }
        }
        Path target = fileFor(builds.worldId);
        Path temp = directory.resolve(builds.worldId + ".bin.tmp");
        try {
            Files.createDirectories(directory);
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)))) {
                out.writeInt(MAGIC);
                out.writeInt(FORMAT_VERSION);
                for (SavedChunk chunk : saved) {
                    out.writeInt(chunk.chunkX);
                    out.writeInt(chunk.chunkZ);
                    out.writeInt(chunk.positions.length);
                    for (int position : chunk.positions) {
                        out.writeInt(position);
                    }
                }
                out.writeInt(SENTINEL);
                out.writeInt(SENTINEL);
            }
            moveWithRetry(temp, target);
            return true;
        } catch (IOException ex) {
            logger.log(Level.WARNING, "Could not save player builds to " + target, ex);
            try {
                Files.deleteIfExists(temp);
            } catch (IOException cleanup) {
                logger.log(Level.FINE, "Could not delete temporary build file " + temp, cleanup);
            }
            return false;
        }
    }

    private static void moveWithRetry(Path source, Path target) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < SAVE_ATTEMPTS; attempt++) {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException ex) {
                // Windows virus scanners can briefly hold a freshly written file.
                last = ex;
                try {
                    Thread.sleep(SAVE_RETRY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while replacing " + target, interrupted);
                }
            }
        }
        throw last == null ? new IOException("Could not replace " + target) : last;
    }

    private record SavedChunk(int chunkX, int chunkZ, int[] positions) {
    }

    /** Per-world placement map; {@link #forChunk} is called from the packet path. */
    static final class WorldBuilds implements BlockTransparency.Source {
        final UUID worldId;
        final int minHeight;
        final int maxHeight;
        final int minSectionY;
        final int sectionCount;
        final Map<Long, ChunkBuilds> chunks = new ConcurrentHashMap<>();

        WorldBuilds(UUID worldId, int minHeight, int maxHeight) {
            this.worldId = worldId;
            this.minHeight = minHeight;
            this.maxHeight = maxHeight;
            this.minSectionY = minHeight >> 4;
            this.sectionCount = ((maxHeight - 1) >> 4) - minSectionY + 1;
        }

        @Override
        public BlockTransparency forChunk(int chunkX, int chunkZ) {
            ChunkBuilds chunk = chunks.get(WorldData.chunkKey(chunkX, chunkZ));
            return chunk == null ? BlockTransparency.NONE : chunk;
        }

        synchronized boolean add(int x, int y, int z) {
            if (y < minHeight || y >= maxHeight) {
                return false;
            }
            int chunkX = x >> 4;
            int chunkZ = z >> 4;
            ChunkBuilds chunk = chunks.computeIfAbsent(WorldData.chunkKey(chunkX, chunkZ),
                    key -> new ChunkBuilds(chunkX, chunkZ, minSectionY, sectionCount));
            return chunk.add(x, y, z);
        }

        synchronized boolean remove(int x, int y, int z) {
            if (y < minHeight || y >= maxHeight) {
                return false;
            }
            int chunkX = x >> 4;
            int chunkZ = z >> 4;
            long key = WorldData.chunkKey(chunkX, chunkZ);
            ChunkBuilds chunk = chunks.get(key);
            if (chunk == null) {
                return false;
            }
            if (!chunk.remove(x, y, z)) {
                return false;
            }
            if (chunk.isEmpty()) {
                chunks.remove(key, chunk);
            }
            return true;
        }

        boolean contains(int x, int y, int z) {
            if (y < minHeight || y >= maxHeight) {
                return false;
            }
            ChunkBuilds chunk = chunks.get(WorldData.chunkKey(x >> 4, z >> 4));
            return chunk != null && chunk.isTransparent(x, y, z);
        }

        void loadPacked(int chunkX, int chunkZ, int packed) {
            int localX = packed & 15;
            int localZ = (packed >> 4) & 15;
            int worldY = packed >> 8;
            if (worldY < minHeight || worldY >= maxHeight) {
                return;
            }
            int x = (chunkX << 4) + localX;
            int z = (chunkZ << 4) + localZ;
            ChunkBuilds chunk = chunks.computeIfAbsent(WorldData.chunkKey(chunkX, chunkZ),
                    key -> new ChunkBuilds(chunkX, chunkZ, minSectionY, sectionCount));
            chunk.add(x, worldY, z);
        }
    }

    /**
     * Immutable-per-update section masks of one chunk. Placement updates clone
     * only the 64-long section bitset they touch, so readers never lock and see
     * a fully published array.
     */
    static final class ChunkBuilds implements BlockTransparency {
        final int chunkX;
        final int chunkZ;
        final int minSectionY;
        final int sectionCount;
        final AtomicReferenceArray<long[]> sections;
        volatile int count;

        ChunkBuilds(int chunkX, int chunkZ, int minSectionY, int sectionCount) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.minSectionY = minSectionY;
            this.sectionCount = sectionCount;
            this.sections = new AtomicReferenceArray<>(sectionCount);
        }

        boolean isEmpty() {
            return count == 0;
        }

        @Override
        public boolean isTransparent(int x, int y, int z) {
            if (count == 0 || (x >> 4) != chunkX || (z >> 4) != chunkZ) {
                return false;
            }
            int sectionIndex = (y >> 4) - minSectionY;
            if (sectionIndex < 0 || sectionIndex >= sectionCount) {
                return false;
            }
            long[] mask = sections.get(sectionIndex);
            if (mask == null) {
                return false;
            }
            int index = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
            return (mask[index >>> 6] & (1L << (index & 63))) != 0;
        }

        synchronized boolean add(int x, int y, int z) {
            int sectionIndex = (y >> 4) - minSectionY;
            if (sectionIndex < 0 || sectionIndex >= sectionCount) {
                return false;
            }
            int index = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
            int word = index >>> 6;
            long bit = 1L << (index & 63);
            long[] old = sections.get(sectionIndex);
            if (old != null && (old[word] & bit) != 0) {
                return false;
            }
            long[] next = old == null ? new long[64] : old.clone();
            next[word] |= bit;
            sections.set(sectionIndex, next);
            count++;
            return true;
        }

        synchronized boolean remove(int x, int y, int z) {
            int sectionIndex = (y >> 4) - minSectionY;
            if (sectionIndex < 0 || sectionIndex >= sectionCount) {
                return false;
            }
            long[] old = sections.get(sectionIndex);
            if (old == null) {
                return false;
            }
            int index = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
            int word = index >>> 6;
            long bit = 1L << (index & 63);
            if ((old[word] & bit) == 0) {
                return false;
            }
            long[] next = old.clone();
            next[word] &= ~bit;
            boolean empty = true;
            for (long value : next) {
                if (value != 0L) {
                    empty = false;
                    break;
                }
            }
            sections.set(sectionIndex, empty ? null : next);
            count--;
            return true;
        }

        synchronized void appendPacked(IntConsumer sink) {
            for (int sectionIndex = 0; sectionIndex < sectionCount; sectionIndex++) {
                long[] mask = sections.get(sectionIndex);
                if (mask == null) {
                    continue;
                }
                int baseY = (minSectionY + sectionIndex) << 4;
                for (int word = 0; word < 64; word++) {
                    long bits = mask[word];
                    while (bits != 0L) {
                        int bit = Long.numberOfTrailingZeros(bits);
                        bits &= bits - 1;
                        int index = (word << 6) | bit;
                        int localX = index & 15;
                        int localZ = (index >> 4) & 15;
                        int worldY = baseY + ((index >> 8) & 15);
                        sink.accept((worldY << 8) | (localZ << 4) | localX);
                    }
                }
            }
        }
    }

    private static final class IntList {
        private int[] data = new int[16];
        private int size;

        void add(int value) {
            if (size == data.length) {
                data = java.util.Arrays.copyOf(data, data.length * 2);
            }
            data[size++] = value;
        }

        boolean isEmpty() {
            return size == 0;
        }

        int[] toArray() {
            return java.util.Arrays.copyOf(data, size);
        }
    }
}
