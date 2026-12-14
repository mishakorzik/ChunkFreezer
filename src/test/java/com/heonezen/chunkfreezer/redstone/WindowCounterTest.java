package com.heonezen.chunkfreezer.redstone;

import com.heonezen.chunkfreezer.TestConfigs;
import com.heonezen.chunkfreezer.config.Settings;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WindowCounterTest {

    /** 1 s windows, 100 events, 10 distinct blocks, 3 windows in a row, 5 s freeze. */
    private static final Settings S = new Settings(TestConfigs.yaml("""
            redstone-protection:
              window-ticks: 20
              max-events-per-window: 100
              required-windows: 3
              min-distinct-blocks: 10
              freeze-seconds: 5
            """), null);

    /** Feeds `events` changes spread over `distinct` blocks into the window starting at t; returns
     *  the first trigger result (or -1). */
    private static int window(RedstoneLoopProtector.WindowCounter c, long t, int events, int distinct) {
        int result = -1;
        for (int i = 0; i < events; i++) {
            int r = c.record(t + i % 900, RedstoneLoopProtector.WindowCounter.packPos(i % distinct, 64, 0), S);
            if (r >= 0 && result < 0) result = r;
        }
        return result;
    }

    @Test
    void triggersOnlyAfterRequiredConsecutiveWindows() {
        RedstoneLoopProtector.WindowCounter c = new RedstoneLoopProtector.WindowCounter(RedstoneLoopProtector.WindowCounter.windowIndex(0, S), 0);
        assertEquals(-1, window(c, 0, 150, 12));
        assertEquals(-1, window(c, 1000, 150, 12));
        assertEquals(12, window(c, 2000, 150, 12));
        // Cooldown: freeze-seconds + 3 s, nothing in between triggers again.
        assertEquals(-1, window(c, 3000, 150, 12));
        assertEquals(-1, window(c, 4000, 150, 12));
    }

    @Test
    void aQuietGapBreaksTheStreak() {
        RedstoneLoopProtector.WindowCounter c = new RedstoneLoopProtector.WindowCounter(0, 0);
        assertEquals(-1, window(c, 0, 150, 12));
        assertEquals(-1, window(c, 1000, 150, 12));
        // window 2 (2000..2999) is silent
        assertEquals(-1, window(c, 3000, 150, 12));
        assertEquals(-1, window(c, 4000, 150, 12));
        assertEquals(12, window(c, 5000, 150, 12));
    }

    @Test
    void tooFewDistinctBlocksNeverTriggers() {
        RedstoneLoopProtector.WindowCounter c = new RedstoneLoopProtector.WindowCounter(0, 0);
        for (int w = 0; w < 10; w++) assertEquals(-1, window(c, w * 1000L, 500, 5));
    }

    @Test
    void gracePeriodIgnoresEverything() {
        RedstoneLoopProtector.WindowCounter c = new RedstoneLoopProtector.WindowCounter(0, 3000);
        assertEquals(-1, window(c, 0, 150, 12));
        assertEquals(-1, window(c, 1000, 150, 12));
        assertEquals(-1, window(c, 2000, 150, 12));
        assertEquals(-1, window(c, 3000, 150, 12)); // first counted window
        assertEquals(-1, window(c, 4000, 150, 12));
        assertEquals(12, window(c, 5000, 150, 12));
    }

    @Test
    void packPosIsUniqueWithinAChunk() {
        Set<Integer> seen = new HashSet<>();
        for (int x = 0; x < 16; x++)
            for (int z = 0; z < 16; z++)
                for (int y = -64; y < 320; y += 7)
                    assertTrue(seen.add(RedstoneLoopProtector.WindowCounter.packPos(x + 32, y, z - 48)));
    }

    @Test
    void intSetBehavesLikeASet() {
        IntSet set = new IntSet();
        Set<Integer> ref = new HashSet<>();
        Random rnd = new Random(7);
        for (int round = 0; round < 5; round++) {
            for (int i = 0; i < 3000; i++) {
                int v = rnd.nextInt(1 << 18);
                assertEquals(ref.add(v), set.add(v));
                assertEquals(ref.size(), set.size());
            }
            set.clear();
            ref.clear();
            assertEquals(0, set.size());
            assertTrue(set.add(5));
            assertFalse(set.add(5));
            set.clear();
        }
    }
}
