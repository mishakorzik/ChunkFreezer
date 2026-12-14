package com.heonezen.chunkfreezer.freeze;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkIndexTest {

    private static final UUID OVERWORLD = new UUID(1, 1);
    private static final UUID NETHER = new UUID(2, 2);

    private static Map<ChunkId, Long> of(Object... worldXZValue) {
        Map<ChunkId, Long> m = new HashMap<>();
        for (int i = 0; i < worldXZValue.length; i += 4) {
            m.put(new ChunkId((UUID) worldXZValue[i], (int) worldXZValue[i + 1], (int) worldXZValue[i + 2]), (Long) worldXZValue[i + 3]);
        }
        return m;
    }

    @Test
    void emptyIndexIsShared() {
        assertSame(ChunkIndex.EMPTY, ChunkIndex.of(Map.of()));
        assertTrue(ChunkIndex.EMPTY.isEmpty());
        assertFalse(ChunkIndex.EMPTY.contains(OVERWORLD, 0, 0));
        assertFalse(ChunkIndex.EMPTY.anyWithin(OVERWORLD, 0, 0, 100));
        assertEquals(-7L, ChunkIndex.EMPTY.get(OVERWORLD, 0, 0, -7L));
    }

    @Test
    void containsAndGetRespectWorldAndSign() {
        ChunkIndex idx = ChunkIndex.of(of(
                OVERWORLD, 0, 0, 10L,
                OVERWORLD, -1, -1, 11L,
                OVERWORLD, -1, 1, 12L,
                OVERWORLD, Integer.MAX_VALUE, Integer.MIN_VALUE, 13L,
                NETHER, 5, -5, 14L));
        assertEquals(5, idx.size());
        assertTrue(idx.contains(OVERWORLD, 0, 0));
        assertTrue(idx.contains(OVERWORLD, -1, -1));
        assertTrue(idx.contains(OVERWORLD, -1, 1));
        assertTrue(idx.contains(OVERWORLD, Integer.MAX_VALUE, Integer.MIN_VALUE));
        assertFalse(idx.contains(OVERWORLD, 1, -1));
        assertFalse(idx.contains(OVERWORLD, 5, -5)); // other world
        assertTrue(idx.contains(NETHER, 5, -5));
        assertEquals(12L, idx.get(OVERWORLD, -1, 1, 0L));
        assertEquals(14L, idx.get(NETHER, 5, -5, 0L));
        assertEquals(-1L, idx.get(NETHER, 0, 0, -1L));
    }

    @Test
    void nullValuesBecomeZero() {
        Map<ChunkId, Long> m = new HashMap<>();
        m.put(new ChunkId(OVERWORLD, 3, 4), null);
        ChunkIndex idx = ChunkIndex.of(m);
        assertTrue(idx.contains(OVERWORLD, 3, 4));
        assertEquals(0L, idx.get(OVERWORLD, 3, 4, -1L));
    }

    @Test
    void anyWithinEdges() {
        ChunkIndex idx = ChunkIndex.of(of(OVERWORLD, 10, -10, 0L));
        assertTrue(idx.anyWithin(OVERWORLD, 10, -10, 0));
        assertFalse(idx.anyWithin(OVERWORLD, 11, -10, 0));
        assertTrue(idx.anyWithin(OVERWORLD, 12, -8, 2));
        assertFalse(idx.anyWithin(OVERWORLD, 13, -10, 2));
        assertFalse(idx.anyWithin(OVERWORLD, 10, -13, 2));
        assertFalse(idx.anyWithin(NETHER, 10, -10, 5));
        // Extreme centres/radii must not overflow: [MIN, 0] excludes x = 10, [0, 2^32 - 2] includes it.
        assertFalse(idx.anyWithin(OVERWORLD, Integer.MIN_VALUE + 1, 0, Integer.MAX_VALUE));
        assertTrue(idx.anyWithin(OVERWORLD, Integer.MAX_VALUE, 0, Integer.MAX_VALUE));
        assertFalse(idx.anyWithin(OVERWORLD, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE));
    }

    /** Cross-check against a brute-force square scan on random data, negative coordinates and
     *  chunks sharing an x column included. */
    @Test
    void matchesBruteForce() {
        Random rnd = new Random(42);
        for (int round = 0; round < 200; round++) {
            Map<ChunkId, Long> m = new HashMap<>();
            int n = rnd.nextInt(40);
            for (int i = 0; i < n; i++) m.put(new ChunkId(rnd.nextBoolean() ? OVERWORLD : NETHER, rnd.nextInt(41) - 20, rnd.nextInt(41) - 20), (long) i);
            ChunkIndex idx = ChunkIndex.of(m);
            assertEquals(m.size(), idx.size());
            for (int q = 0; q < 200; q++) {
                UUID w = rnd.nextBoolean() ? OVERWORLD : NETHER;
                int x = rnd.nextInt(51) - 25, z = rnd.nextInt(51) - 25, r = rnd.nextInt(6);
                assertEquals(m.containsKey(new ChunkId(w, x, z)), idx.contains(w, x, z));
                boolean expected = false;
                for (ChunkId id : m.keySet()) {
                    if (id.worldId().equals(w) && Math.abs(id.x() - x) <= r && Math.abs(id.z() - z) <= r) {
                        expected = true;
                        break;
                    }
                }
                assertEquals(expected, idx.anyWithin(w, x, z, r), "anyWithin(" + x + "," + z + "," + r + ")");
            }
        }
    }

    @Test
    void chunkIdHelpers() {
        ChunkId id = new ChunkId(OVERWORLD, -3, 7);
        assertTrue(id.is(OVERWORLD, -3, 7));
        assertFalse(id.is(NETHER, -3, 7));
        assertFalse(id.is(OVERWORLD, 7, -3));
        long packed = ChunkId.pack(-3, 7);
        assertEquals(-3, (int) (packed >> 32));
        assertEquals(7, (int) packed);
    }
}
