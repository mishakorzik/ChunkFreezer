package com.heonezen.chunkfreezer.freeze;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Immutable, read-optimised set of chunk positions, each carrying one {@code long} value.
 *
 *  <p>The frozen-chunk set is read on the hottest paths this plugin hooks - every moving living
 *  entity while anything is frozen, every redstone update, every liquid flow, every block spread -
 *  but it changes only a few times a minute. So instead of a hash map that needs a freshly built
 *  key object for every single lookup, readers get a copy-on-write snapshot (published through a
 *  volatile field by {@link FrozenChunkManager}): one sorted array of packed coordinates per world,
 *  searched lock-free without allocating anything. Writers rebuild the snapshot, which is cheap at
 *  the sizes involved (tens to hundreds of chunks). */
final class ChunkIndex {

    static final ChunkIndex EMPTY = new ChunkIndex(Map.of(), 0);

    private static final class Table {
        final long[] keys;   // ChunkId.pack values, ascending
        final long[] values; // values[i] belongs to keys[i]

        Table(long[] keys, long[] values) {
            this.keys = keys;
            this.values = values;
        }
    }

    private final Map<UUID, Table> tables;
    private final int size;

    private ChunkIndex(Map<UUID, Table> tables, int size) {
        this.tables = tables;
        this.size = size;
    }

    /** Snapshot of {@code source}; an entry with a null value gets {@code 0}. The map may be
     *  modified concurrently - the snapshot then reflects some state it went through. */
    static ChunkIndex of(Map<ChunkId, ? extends Number> source) {
        if (source.isEmpty()) return EMPTY;
        Map<UUID, long[][]> perWorld = new HashMap<>();   // world -> {keys, values, {count}}
        int total = 0;
        for (Map.Entry<ChunkId, ? extends Number> e : source.entrySet()) {
            ChunkId id = e.getKey();
            Number v = e.getValue();
            long[][] acc = perWorld.computeIfAbsent(id.worldId(), w -> new long[][]{new long[8], new long[8], {0}});
            int n = (int) acc[2][0];
            if (n == acc[0].length) {
                acc[0] = Arrays.copyOf(acc[0], n * 2);
                acc[1] = Arrays.copyOf(acc[1], n * 2);
            }
            acc[0][n] = ChunkId.pack(id.x(), id.z());
            acc[1][n] = v == null ? 0L : v.longValue();
            acc[2][0] = n + 1;
            total++;
        }
        if (total == 0) return EMPTY;
        Map<UUID, Table> tables = new HashMap<>(perWorld.size() * 2);
        for (Map.Entry<UUID, long[][]> e : perWorld.entrySet()) {
            long[][] acc = e.getValue();
            tables.put(e.getKey(), sorted(acc[0], acc[1], (int) acc[2][0]));
        }
        return new ChunkIndex(Map.copyOf(tables), total);
    }

    /** Sorts the first n keys ascending, carrying their values along. */
    private static Table sorted(long[] keys, long[] values, int n) {
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Long.compare(keys[a], keys[b]));
        long[] k = new long[n], v = new long[n];
        for (int i = 0; i < n; i++) {
            k[i] = keys[order[i]];
            v[i] = values[order[i]];
        }
        return new Table(k, v);
    }

    boolean isEmpty() { return size == 0; }

    int size() { return size; }

    boolean contains(UUID worldId, int x, int z) {
        if (size == 0) return false;
        Table t = tables.get(worldId);
        return t != null && Arrays.binarySearch(t.keys, ChunkId.pack(x, z)) >= 0;
    }

    /** The value stored for (x, z), or {@code absent} if the position isn't in the index. */
    long get(UUID worldId, int x, int z, long absent) {
        if (size == 0) return absent;
        Table t = tables.get(worldId);
        if (t == null) return absent;
        int i = Arrays.binarySearch(t.keys, ChunkId.pack(x, z));
        return i >= 0 ? t.values[i] : absent;
    }

    /** Whether any indexed position lies within a square radius {@code r} (in chunks, centre
     *  included) of (cx, cz). Costs one binary search plus a scan of the indexed chunks in the
     *  x-range [cx - r, cx + r], independent of how large r is. */
    boolean anyWithin(UUID worldId, int cx, int cz, int r) {
        if (size == 0) return false;
        Table t = tables.get(worldId);
        if (t == null) return false;
        if (r <= 0) return Arrays.binarySearch(t.keys, ChunkId.pack(cx, cz)) >= 0;
        long minX = Math.max((long) cx - r, Integer.MIN_VALUE);
        long maxX = (long) cx + r;
        long minZ = (long) cz - r, maxZ = (long) cz + r;
        long[] keys = t.keys;
        int i = Arrays.binarySearch(keys, minX << 32); // smallest possible key with x == minX
        if (i < 0) i = -i - 1;
        for (; i < keys.length; i++) {
            long k = keys[i];
            int x = (int) (k >> 32);
            if (x > maxX) break;
            int z = (int) k;
            if (z >= minZ && z <= maxZ) return true;
        }
        return false;
    }
}
