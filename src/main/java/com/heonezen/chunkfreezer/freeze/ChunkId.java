package com.heonezen.chunkfreezer.freeze;

import org.bukkit.World;

import java.util.UUID;

/** A chunk position in one specific world. */
public record ChunkId(UUID worldId, int x, int z) {

    public static ChunkId of(World world, int chunkX, int chunkZ) {
        return new ChunkId(world.getUID(), chunkX, chunkZ);
    }

    /** Whether this is the chunk (worldId, x, z) - a comparison that needs no second ChunkId. */
    public boolean is(UUID worldId, int x, int z) {
        return this.x == x && this.z == z && this.worldId.equals(worldId);
    }

    /** Packs chunk coordinates into one long: x in the high 32 bits, z in the low 32 bits. Sorting
     *  packed keys orders them by x first, which {@link ChunkIndex#anyWithin} relies on. */
    public static long pack(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }
}
