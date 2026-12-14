package com.heonezen.chunkfreezer.redstone;

import com.heonezen.chunkfreezer.config.Lang;
import com.heonezen.chunkfreezer.config.Settings;
import com.heonezen.chunkfreezer.freeze.ChunkId;
import com.heonezen.chunkfreezer.freeze.FrozenChunkManager;
import com.heonezen.chunkfreezer.util.Broadcast;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.plugin.Plugin;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Detects infinite redstone loops: a chunk whose redstone changes exceed max-events-per-window,
 *  across at least min-distinct-blocks blocks, for required-windows windows in a row, gets
 *  frozen (and optionally muted). Only registered while redstone-protection is enabled. */
public final class RedstoneLoopProtector implements Listener {

    /** Purge expired grace entries after this many chunk loads, so the map only ever holds the
     *  chunks loaded within the last few seconds instead of one entry per loaded chunk. */
    private static final int PURGE_EVERY_LOADS = 1024;
    private static final int MAX_UNFREEZE_ATTEMPTS = 64;

    private final Plugin plugin;
    private final Settings settings;
    private final FrozenChunkManager manager;
    private final Lang lang;
    /** Only chunks that actually had redstone activity since they loaded. */
    private final Map<ChunkId, WindowCounter> states = new ConcurrentHashMap<>();
    /** Grace deadline (epoch millis) of recently loaded chunks; consumed when the chunk's counter
     *  is created, expired entries purged every {@link #PURGE_EVERY_LOADS} loads. */
    private final Map<ChunkId, Long> recentLoads = new ConcurrentHashMap<>();
    private final AtomicInteger loadsSincePurge = new AtomicInteger();

    public RedstoneLoopProtector(Plugin plugin, Settings settings, FrozenChunkManager manager, Lang lang) {
        this.plugin = plugin;
        this.settings = settings;
        this.manager = manager;
        this.lang = lang;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent e) {
        if (settings.redstoneGraceSeconds <= 0) return;
        long now = System.currentTimeMillis();
        recentLoads.put(ChunkId.of(e.getWorld(), e.getChunk().getX(), e.getChunk().getZ()), now + settings.redstoneGraceSeconds * 1000L);
        if (loadsSincePurge.incrementAndGet() >= PURGE_EVERY_LOADS) {
            loadsSincePurge.set(0);
            recentLoads.values().removeIf(until -> until <= now);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent e) {
        if (states.isEmpty() && recentLoads.isEmpty()) return;
        ChunkId id = ChunkId.of(e.getWorld(), e.getChunk().getX(), e.getChunk().getZ());
        states.remove(id);
        recentLoads.remove(id);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRedstone(BlockRedstoneEvent e) {
        if (e.getOldCurrent() == e.getNewCurrent()) return;
        Block b = e.getBlock();
        World w = b.getWorld();
        int x = b.getX(), z = b.getZ();
        int cx = x >> 4, cz = z >> 4;
        if (manager.isRedstoneMuted(w, cx, cz)) return;
        long now = System.currentTimeMillis();
        ChunkId id = new ChunkId(w.getUID(), cx, cz);
        WindowCounter st = states.get(id);
        if (st == null) {
            Long graceUntil = recentLoads.remove(id);
            WindowCounter fresh = new WindowCounter(WindowCounter.windowIndex(now, settings), graceUntil == null ? 0L : graceUntil);
            WindowCounter raced = states.putIfAbsent(id, fresh);
            st = raced != null ? raced : fresh;
        }
        int distinct = st.record(now, WindowCounter.packPos(x, b.getY(), z), settings);
        if (distinct >= 0) trigger(w, cx, cz, distinct);
    }

    private void trigger(World world, int cx, int cz, int distinct) {
        long now = System.currentTimeMillis();
        manager.lockUnfreezeUntil(world, cx, cz, now + settings.redstoneFreezeSeconds * 1000L);
        if (settings.redstoneMuteAfterFreeze) {
            long muteUntil = settings.redstoneMuteMaxSeconds <= 0 ? Long.MAX_VALUE
                    : now + (settings.redstoneFreezeSeconds + settings.redstoneMuteMaxSeconds) * 1000L;
            manager.muteRedstone(world, cx, cz, muteUntil);
        }
        Bukkit.getRegionScheduler().execute(plugin, world, cx, cz, () -> {
            if (!world.isChunkLoaded(cx, cz)) return;
            boolean newlyFrozen = manager.freezeChunk(world, cx, cz, FrozenChunkManager.FreezeCause.REDSTONE);
            if (newlyFrozen && settings.broadcast) {
                Broadcast.toNotified(plugin, lang.broadcastBase(world, cx, cz)
                        .append(lang.component("messages.broadcast-redstone-suffix", "&c (redstone=%count%)", "count", distinct)));
            }
            scheduleUnfreeze(world, cx, cz, Math.max(20L, settings.redstoneFreezeSeconds * 20L), 0);
        });
    }

    private void scheduleUnfreeze(World world, int cx, int cz, long delayTicks, int attempt) {
        Bukkit.getRegionScheduler().runDelayed(plugin, world, cx, cz, t -> attemptUnfreeze(world, cx, cz, attempt), Math.max(1L, delayTicks));
    }

    /** Releases a redstone-frozen chunk once its unfreeze lock is over. If the lock is still
     *  running (tick lag / clock jitter can make this fire a moment early, and a re-trigger
     *  extends the lock), it re-schedules itself instead of giving up - nothing else would release
     *  the chunk with entities-protection disabled or no player nearby. */
    private void attemptUnfreeze(World world, int cx, int cz, int attempt) {
        if (!world.isChunkLoaded(cx, cz) || !manager.isFrozen(world, cx, cz)) return;
        long lockLeftMs = manager.unfreezeLockRemainingMs(world, cx, cz);
        if (lockLeftMs > 0) {
            if (attempt < MAX_UNFREEZE_ATTEMPTS) scheduleUnfreeze(world, cx, cz, lockLeftMs / 50L + 1L, attempt + 1);
            return;
        }
        /* With entities-protection on, a chunk that is still overloaded stays frozen and
         * ChunkMonitor releases it once the entity count drops. With it off, the entity count is
         * irrelevant - nothing would ever release the chunk otherwise. */
        if (settings.entitiesProtectionEnabled
                && settings.countNonIgnoredEntities(world.getChunkAt(cx, cz).getEntities()) > settings.unfreezeThreshold) return;
        manager.unfreezeChunk(world, cx, cz);
    }

    /** Per-chunk measurement state. Only ever touched by the thread that owns the chunk. */
    static final class WindowCounter {

        /** Distinct positions tracked per window at most - enough for any min-distinct-blocks. */
        static final int MAX_DISTINCT = 2048;

        private long windowIdx;
        private int events;
        private int consecutiveOver;
        private long nextAllowedTriggerMs;
        private final long ignoreUntilMs;
        private final IntSet positions = new IntSet();

        WindowCounter(long windowIdx, long ignoreUntilMs) {
            this.windowIdx = windowIdx;
            this.ignoreUntilMs = ignoreUntilMs;
        }

        static long windowIndex(long nowMs, Settings s) {
            return nowMs / Math.max(50L, s.redstoneWindowTicks * 50L);
        }

        /** Block position within its chunk, packed into 18 bits (4 x, 4 z, 10 y). */
        static int packPos(int x, int y, int z) {
            return ((x & 15) << 14) | ((z & 15) << 10) | (y & 1023);
        }

        /** Records one redstone change. Returns the number of distinct blocks involved if this
         *  event completes a loop detection (the chunk must be frozen now), otherwise -1. */
        int record(long now, int packedPos, Settings s) {
            if (now < ignoreUntilMs) return -1;
            long win = windowIndex(now, s);
            if (win != windowIdx) {
                boolean lastWindowOver = events >= s.redstoneMaxEventsPerWindow && positions.size() >= s.redstoneMinDistinctBlocks;
                /* Only an immediately following window continues the streak: after a quiet gap the
                 * old count must not carry over, or two bursts minutes apart would count as
                 * "consecutive". */
                consecutiveOver = (lastWindowOver && win == windowIdx + 1) ? consecutiveOver + 1 : 0;
                windowIdx = win;
                events = 0;
                positions.clear();
            }
            events++;
            if (s.redstoneMinDistinctBlocks > 0 && positions.size() <= MAX_DISTINCT) positions.add(packedPos);
            if (events < s.redstoneMaxEventsPerWindow) return -1;
            int distinct = positions.size();
            if (distinct < s.redstoneMinDistinctBlocks) return -1;
            if (consecutiveOver + 1 < s.redstoneRequiredWindows) return -1;
            if (now < nextAllowedTriggerMs) return -1;
            nextAllowedTriggerMs = now + s.redstoneFreezeSeconds * 1000L + 3000L;
            consecutiveOver = 0;
            events = 0;
            positions.clear();
            return distinct;
        }
    }
}
