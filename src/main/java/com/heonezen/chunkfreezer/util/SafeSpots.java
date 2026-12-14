package com.heonezen.chunkfreezer.util;

import com.heonezen.chunkfreezer.freeze.FrozenChunkManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;

/** Finding a spot just outside a frozen chunk where a player or mob actually fits. */
public final class SafeSpots {

    private SafeSpots() {}

    /** The closest spot just across the nearest unfrozen face of the chunk containing loc, at a
     *  height where an entity fits (see {@link #adjustToStandable}), or null if all four
     *  neighbouring chunks are frozen too. Keeps loc's yaw and pitch. */
    public static Location nearestUnfrozen(FrozenChunkManager frozen, Location loc) {
        World w = loc.getWorld();
        if (w == null) return null;
        int fcx = loc.getBlockX() >> 4, fcz = loc.getBlockZ() >> 4;
        double rx = loc.getX() - (fcx << 4); // 0..16
        double rz = loc.getZ() - (fcz << 4);
        // Faces: 0 = west (-x), 1 = east (+x), 2 = north (-z), 3 = south (+z).
        double[] dist = {rx, 16 - rx, rz, 16 - rz};
        boolean[] tried = new boolean[4];
        for (int round = 0; round < 4; round++) {
            int face = -1;
            for (int i = 0; i < 4; i++) if (!tried[i] && (face < 0 || dist[i] < dist[face])) face = i;
            tried[face] = true;
            int ncx = fcx + (face == 0 ? -1 : face == 1 ? 1 : 0);
            int ncz = fcz + (face == 2 ? -1 : face == 3 ? 1 : 0);
            if (frozen.isFrozen(w, ncx, ncz)) continue;
            double bx, bz;
            if (face <= 1) {
                bx = (ncx << 4) + (face == 0 ? 15.4 : 0.6);
                bz = clamp(loc.getZ(), (ncz << 4) + 0.4, (ncz << 4) + 15.6);
            } else {
                bz = (ncz << 4) + (face == 2 ? 15.4 : 0.6);
                bx = clamp(loc.getX(), (ncx << 4) + 0.4, (ncx << 4) + 15.6);
            }
            Location out = new Location(w, bx, loc.getY(), bz, loc.getYaw(), loc.getPitch());
            adjustToStandable(out);
            return out;
        }
        return null;
    }

    /** Nudges loc up (preferred) or down by up to four blocks until there are two passable blocks
     *  for the body. Only reads blocks that are loaded and owned by the current thread (Folia);
     *  otherwise leaves the location untouched. */
    public static void adjustToStandable(Location loc) {
        World w = loc.getWorld();
        int bx = loc.getBlockX(), bz = loc.getBlockZ();
        if (w == null || !w.isChunkLoaded(bx >> 4, bz >> 4) || !Bukkit.isOwnedByCurrentRegion(w, bx >> 4, bz >> 4)) return;
        int baseY = loc.getBlockY();
        int minY = w.getMinHeight(), maxY = w.getMaxHeight() - 2;
        for (int dy = 0; dy <= 4; dy++) {
            int y = baseY + dy;
            if (y >= minY && y <= maxY && fits(w, bx, y, bz)) {
                if (dy != 0) loc.setY(y);
                return;
            }
        }
        for (int dy = 1; dy <= 4; dy++) {
            int y = baseY - dy;
            if (y >= minY && y <= maxY && fits(w, bx, y, bz)) {
                loc.setY(y);
                return;
            }
        }
    }

    private static boolean fits(World w, int x, int y, int z) {
        return w.getBlockAt(x, y, z).isPassable() && w.getBlockAt(x, y + 1, z).isPassable();
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : Math.min(v, hi);
    }
}
