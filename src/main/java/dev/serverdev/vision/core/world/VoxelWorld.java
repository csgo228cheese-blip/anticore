package dev.serverdev.vision.core.world;

import dev.serverdev.vision.core.block.BlockFlags;

/**
 * Minimal block view used by the line-of-sight visibility pass.
 *
 * <p>Keeping this as an interface lets the core visibility algorithm run
 * against a synthetic world in unit tests without the protocol state registry
 * or chunk packets.</p>
 */
public interface VoxelWorld {
    int minHeight();

    int maxHeight();

    /**
     * Flags of the block at the position. Unloaded chunks are reported as
     * {@code BlockFlags.OCCLUDING} so rays stop at the edge of cached terrain
     * instead of leaking through missing data. Liquids carry
     * {@code BlockFlags.LIQUID} in addition to their media/occluding flags.
     */
    int flags(int x, int y, int z);

    /** Highest landscape block Y in the column, or {@code minHeight() - 1} when unknown. */
    int surfaceY(int x, int z);

    boolean isChunkLoaded(int x, int z);

    /**
     * Reusable cell lookup for one compute pass. {@link WorldData} returns a
     * probe that caches the current chunk section, which removes a hash lookup
     * and two atomic array reads from every voxel step of a DDA.
     */
    interface Probe {
        int flags(int x, int y, int z);

        boolean occluding(int x, int y, int z);

        int surfaceY(int x, int z);

        boolean loaded(int x, int z);

        /** Upper bound on landscape Y within this 16x16 chunk. */
        default int chunkCeiling(int x, int z) {
            return Integer.MAX_VALUE;
        }
    }

    default Probe probe() {
        return new Probe() {
            @Override
            public int flags(int x, int y, int z) {
                return VoxelWorld.this.flags(x, y, z);
            }

            @Override
            public boolean occluding(int x, int y, int z) {
                return (VoxelWorld.this.flags(x, y, z) & BlockFlags.OCCLUDING) != 0;
            }

            @Override
            public int surfaceY(int x, int z) {
                return VoxelWorld.this.surfaceY(x, z);
            }

            @Override
            public boolean loaded(int x, int z) {
                return VoxelWorld.this.isChunkLoaded(x, z);
            }
        };
    }
}
