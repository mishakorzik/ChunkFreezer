package com.heonezen.chunkfreezer.redstone;

import java.util.Arrays;

/** Minimal open-addressing set of non-negative ints, reused across measurement windows: adding
 *  never boxes, clearing keeps the table, so a chunk with constant redstone activity produces no
 *  garbage at all. Not thread-safe (one instance per chunk, used by that chunk's thread only). */
final class IntSet {

    private static final int EMPTY = -1;

    private int[] table = newTable(32);
    private int size;

    private static int[] newTable(int capacity) {
        int[] t = new int[capacity];
        Arrays.fill(t, EMPTY);
        return t;
    }

    /** Adds v (must be >= 0); returns whether it was new. */
    boolean add(int v) {
        if ((size + 1) * 2 > table.length) grow();
        int mask = table.length - 1;
        for (int i = mix(v) & mask; ; i = (i + 1) & mask) {
            int cur = table[i];
            if (cur == EMPTY) {
                table[i] = v;
                size++;
                return true;
            }
            if (cur == v) return false;
        }
    }

    int size() { return size; }

    void clear() {
        if (size == 0) return;
        Arrays.fill(table, EMPTY);
        size = 0;
    }

    private void grow() {
        int[] old = table;
        table = newTable(old.length * 2);
        size = 0;
        for (int v : old) if (v != EMPTY) add(v);
    }

    private static int mix(int x) {
        x *= 0x9E3779B9;
        return x ^ (x >>> 16);
    }
}
