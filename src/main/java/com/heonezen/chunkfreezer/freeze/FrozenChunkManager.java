package com.heonezen.chunkfreezer.freeze;

import com.heonezen.chunkfreezer.config.Settings;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Tameable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/** The single source of truth for which chunks are frozen (and which are redstone-muted).
 *
 *  <p>Thread-safe: on Folia it is read and written from every region thread at once. Hot-path
 *  reads ({@link #isFrozen}, {@link #isNearFrozen}, {@link #hasAnyFrozenChunks},
 *  {@link #isRedstoneMuted}) go through immutable {@link ChunkIndex} snapshots and never allocate
 *  or lock; writes update the authoritative concurrent maps and then republish the snapshot. */
public final class FrozenChunkManager {

    public enum FreezeCause { ENTITY, REDSTONE }

    public record FrozenInfo(UUID worldId, int cx, int cz, FreezeCause cause, int entityCount, long frozenSinceMs) {}

    private static final class ChunkState {
        final FreezeCause cause;
        final long frozenSinceMs = System.currentTimeMillis();
        volatile int lastEntityCount;

        ChunkState(FreezeCause cause) { this.cause = cause; }
    }

    /** Upper bound for the baseline set, so a pathologically overloaded chunk can't balloon the
     *  plugin's memory usage. */
    private static final int MAX_BASELINE_ENTITIES = 2048;
    /** {@link ChunkIndex#get} result for "not muted" - real mute deadlines are always positive. */
    private static final long NOT_MUTED = Long.MIN_VALUE;

    private final Logger logger;
    /** Swapped on /chunk reload (see {@link #updateSettings}): the manager itself outlives a
     *  reload so that chunks which are frozen right now stay frozen instead of being released the
     *  moment an admin reloads the config. */
    private volatile Settings settings;
    /** Invoked after every change to the set of frozen chunks - used to (un)register the costly
     *  per-entity move listener only while there is at least one frozen chunk. */
    private volatile Runnable frozenSetListener;

    private final Map<ChunkId, ChunkState> chunks = new ConcurrentHashMap<>();
    /** Read view of {@link #chunks}' keys, see {@link ChunkIndex}. */
    private volatile ChunkIndex frozenIndex = ChunkIndex.EMPTY;
    /** Redstone mute is intentionally tracked separately from freeze state: it is designed to
     *  outlive a chunk's frozen/unfrozen transition (see mute-after-freeze / mute-max-seconds).
     *  Value: mute deadline in epoch millis, Long.MAX_VALUE = until manually unmuted. */
    private final Map<ChunkId, Long> redstoneMuteUntil = new ConcurrentHashMap<>();
    /** Read view of {@link #redstoneMuteUntil} - consulted on every redstone update server-wide. */
    private volatile ChunkIndex muteIndex = ChunkIndex.EMPTY;
    /** Serializes index rebuilds, so the snapshot published last always reflects every mutation
     *  that was followed by a rebuild. */
    private final Object indexLock = new Object();
    /** Same reasoning as the mute for the "don't unfreeze yet" lock: it has to survive a
     *  freeze/unfreeze cycle without ever making an unfrozen chunk look frozen. */
    private final Map<ChunkId, Long> unfreezeLockUntil = new ConcurrentHashMap<>();
    /** The entities that were already inside a chunk when it froze. Anything that shows up in a
     *  frozen chunk afterwards is a new arrival and gets removed again - the last-resort net
     *  that keeps a frozen chunk empty even if a future Minecraft version changes how (or
     *  whether) entities are spawned and the usual events stop firing.
     *
     *  <p>Each set is only ever touched from the region thread that owns its chunk. */
    private final Map<ChunkId, Set<UUID>> frozenBaseline = new ConcurrentHashMap<>();
    /** Chunks that had so many entities when they froze that no baseline could be tracked. A
     *  partial baseline would produce false positives (entities that were there all along being
     *  mistaken for new arrivals), so the sweep is simply skipped for those chunks. */
    private final Set<ChunkId> frozenBaselineSkipped = ConcurrentHashMap.newKeySet();

    public FrozenChunkManager(Logger logger, Settings settings) {
        this.logger = logger;
        this.settings = settings;
    }

    public void updateSettings(Settings settings) { this.settings = settings; }

    public void setFrozenSetListener(Runnable listener) { this.frozenSetListener = listener; }

    private void fireFrozenSetChanged() {
        Runnable r = frozenSetListener;
        if (r == null) return;
        try { r.run(); }
        catch (Throwable t) { logger.log(Level.WARNING, "frozen-chunk listener failed", t); }
    }

    private void rebuildFrozenIndex() {
        synchronized (indexLock) {
            Map<ChunkId, Long> keys = new HashMap<>(Math.max(16, chunks.size() * 2));
            for (ChunkId id : chunks.keySet()) keys.put(id, null);
            frozenIndex = ChunkIndex.of(keys);
        }
    }

    private void rebuildMuteIndex() {
        synchronized (indexLock) {
            muteIndex = ChunkIndex.of(redstoneMuteUntil);
        }
    }

    // ------------------------------------------------------------------ frozen set: reads

    public boolean hasAnyFrozenChunks() { return !frozenIndex.isEmpty(); }

    public boolean isFrozen(World world, int cx, int cz) {
        return world != null && frozenIndex.contains(world.getUID(), cx, cz);
    }

    /** Whether any chunk within a square radius (in chunks, center included) is frozen. */
    public boolean isNearFrozen(World world, int cx, int cz, int radius) {
        return world != null && frozenIndex.anyWithin(world.getUID(), cx, cz, Math.max(0, radius));
    }

    public FreezeCause getFreezeCause(World world, int cx, int cz) {
        if (world == null || frozenIndex.isEmpty()) return null;
        ChunkState st = chunks.get(ChunkId.of(world, cx, cz));
        return st != null ? st.cause : null;
    }

    public List<FrozenInfo> getFrozenChunks() {
        if (chunks.isEmpty()) return List.of();
        List<FrozenInfo> out = new ArrayList<>(chunks.size());
        for (Map.Entry<ChunkId, ChunkState> e : chunks.entrySet()) {
            ChunkId id = e.getKey();
            ChunkState st = e.getValue();
            out.add(new FrozenInfo(id.worldId(), id.x(), id.z(), st.cause, st.lastEntityCount, st.frozenSinceMs));
        }
        return Collections.unmodifiableList(out);
    }

    public void updateEntityCount(World world, int cx, int cz, int count) {
        ChunkState st = chunks.get(ChunkId.of(world, cx, cz));
        if (st != null) st.lastEntityCount = count;
    }

    // ------------------------------------------------------------------ frozen set: writes

    /** Returns true only if the chunk was not frozen before this call. */
    public boolean freezeChunk(World world, int cx, int cz, FreezeCause cause) {
        if (chunks.putIfAbsent(ChunkId.of(world, cx, cz), new ChunkState(cause)) != null) return false;
        rebuildFrozenIndex();
        fireFrozenSetChanged();
        return true;
    }

    public void unfreezeChunk(World world, int cx, int cz) {
        if (!removeState(ChunkId.of(world, cx, cz))) return;
        rebuildFrozenIndex();
        fireFrozenSetChanged();
    }

    /** Drops every bit of per-freeze state of one chunk; true if it was frozen. The caller
     *  rebuilds the index. */
    private boolean removeState(ChunkId id) {
        boolean removed = chunks.remove(id) != null;
        unfreezeLockUntil.remove(id);
        frozenBaseline.remove(id);
        frozenBaselineSkipped.remove(id);
        return removed;
    }

    /** Releases every chunk frozen for the given cause - used after a reload that turned the
     *  corresponding protection off, since nothing would ever unfreeze those chunks otherwise. */
    public void releaseCause(FreezeCause cause) {
        boolean any = false;
        for (Map.Entry<ChunkId, ChunkState> e : chunks.entrySet()) {
            if (e.getValue().cause == cause && removeState(e.getKey())) any = true;
        }
        if (!any) return;
        rebuildFrozenIndex();
        fireFrozenSetChanged();
    }

    // ------------------------------------------------------------------ unfreeze lock

    public void lockUnfreezeUntil(World world, int cx, int cz, long untilMs) {
        unfreezeLockUntil.put(ChunkId.of(world, cx, cz), untilMs);
    }

    public boolean isUnfreezeLocked(World world, int cx, int cz) {
        return unfreezeLockRemainingMs(world, cx, cz) > 0;
    }

    /** Milliseconds left on this chunk's unfreeze lock, 0 if it isn't locked (any more). */
    public long unfreezeLockRemainingMs(World world, int cx, int cz) {
        if (unfreezeLockUntil.isEmpty()) return 0;
        ChunkId id = ChunkId.of(world, cx, cz);
        Long until = unfreezeLockUntil.get(id);
        if (until == null) return 0;
        long left = until - System.currentTimeMillis();
        if (left > 0) return left;
        unfreezeLockUntil.remove(id, until);
        return 0;
    }

    // ------------------------------------------------------------------ redstone mute

    public boolean hasAnyRedstoneMutes() { return !muteIndex.isEmpty(); }

    public void muteRedstone(World world, int cx, int cz, long untilMs) {
        redstoneMuteUntil.put(ChunkId.of(world, cx, cz), untilMs);
        rebuildMuteIndex();
    }

    public boolean isRedstoneMuted(World world, int cx, int cz) {
        ChunkIndex idx = muteIndex;
        if (idx.isEmpty() || world == null) return false;
        long until = idx.get(world.getUID(), cx, cz, NOT_MUTED);
        if (until == NOT_MUTED) return false;
        if (until == Long.MAX_VALUE || System.currentTimeMillis() < until) return true;
        // Expired. Conditional remove: never drop a fresh mute another thread set in the meantime.
        if (redstoneMuteUntil.remove(ChunkId.of(world, cx, cz), until)) rebuildMuteIndex();
        return false;
    }

    public void unmuteRedstone(World world, int cx, int cz) {
        if (redstoneMuteUntil.remove(ChunkId.of(world, cx, cz)) != null) rebuildMuteIndex();
    }

    public void clearRedstoneMutes() {
        redstoneMuteUntil.clear();
        rebuildMuteIndex();
    }

    // ------------------------------------------------------------------ new-arrival sweep

    /** Removes entities that appeared inside a frozen chunk after it froze, and returns how many
     *  were removed. The entities that were already there when the chunk froze (the ones that
     *  caused it) are never touched, and neither are players, ignored entity types, types
     *  explicitly listed under instant-despawn.ignore-entity-types / frozen-chunk.ignore-entity-types,
     *  tamed pets, named entities (unless instant-despawn.named-entity allows it) and anything
     *  carrying a player.
     *
     *  <p>The first call for a chunk records the baseline (which entities it contained when it
     *  froze) and removes nothing; every later call removes whatever turned up since.
     *
     *  <p>Dropped items and projectiles are deliberately left alone: items are moved out of the
     *  chunk (and returned to their owner) by the item handling instead of being deleted, and a
     *  projectile that merely flies through is supposed to survive - only one that gets stuck is
     *  removed. Must be called from the region thread that owns the chunk. */
    public int removeNewArrivals(World world, int cx, int cz, Entity[] entities) {
        ChunkId id = ChunkId.of(world, cx, cz);
        Set<UUID> baseline = frozenBaseline.get(id);
        if (baseline == null) {
            if (frozenBaselineSkipped.contains(id)) return 0;
            if (entities.length > MAX_BASELINE_ENTITIES) {
                frozenBaselineSkipped.add(id);
                return 0;
            }
            baseline = new HashSet<>(Math.max(16, entities.length * 2));
            for (Entity e : entities) {
                if (e == null || e instanceof Player || !e.isValid()) continue;
                baseline.add(e.getUniqueId());
            }
            frozenBaseline.put(id, baseline);
            return 0;
        }
        Settings s = settings;
        int removed = 0;
        for (Entity e : entities) {
            if (e == null || e instanceof Player || e instanceof Item || e instanceof Projectile) continue;
            if (!e.isValid() || baseline.contains(e.getUniqueId())) continue;
            EntityType type = e.getType();
            if (s.isIgnored(type) || s.isFrozenChunkIgnored(type) || s.isInstantDespawnIgnored(type)) continue;
            if (isShieldedFromSweep(e, s)) continue;
            e.remove();
            removed++;
        }
        return removed;
    }

    /** Entities that must never be deleted silently just for entering a frozen chunk: a player's
     *  tamed pet that followed them, a named mob, or a vehicle/mount a player is sitting on. */
    private static boolean isShieldedFromSweep(Entity e, Settings s) {
        if (e instanceof Tameable t && t.isTamed()) return true;
        if (!s.instantDespawnNamedEntity && e.customName() != null) return true;
        return carriesPlayer(e);
    }

    /** Whether a player rides this entity. */
    public static boolean carriesPlayer(Entity e) {
        for (Entity passenger : e.getPassengers()) if (passenger instanceof Player) return true;
        return false;
    }

    public void shutdown() {
        frozenSetListener = null;
        chunks.clear();
        redstoneMuteUntil.clear();
        unfreezeLockUntil.clear();
        frozenBaseline.clear();
        frozenBaselineSkipped.clear();
        synchronized (indexLock) {
            frozenIndex = ChunkIndex.EMPTY;
            muteIndex = ChunkIndex.EMPTY;
        }
    }
}
