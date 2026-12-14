package com.heonezen.chunkfreezer.monitor;

import com.heonezen.chunkfreezer.config.Lang;
import com.heonezen.chunkfreezer.config.Settings;
import com.heonezen.chunkfreezer.freeze.ChunkId;
import com.heonezen.chunkfreezer.freeze.FrozenChunkManager;
import com.heonezen.chunkfreezer.util.Broadcast;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Firework;
import org.bukkit.entity.FishHook;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/** Periodically counts the entities of every loaded chunk within simulation distance (+1) of a
 *  player, freezes a chunk that reaches freeze-threshold, releases it at unfreeze-threshold, and
 *  does the upkeep inside frozen chunks (items out, stuck projectiles and new arrivals removed,
 *  instant despawn when abandoned). Every chunk is checked on its own region thread. */
public final class ChunkMonitor implements Listener {

    private static final long REFRESH_COOLDOWN_MS = 200L;
    /** How long a projectile must stay genuinely stuck - or an XP orb must sit - in a frozen
     *  chunk before it's cleaned up. */
    private static final long PROJECTILE_STUCK_REMOVE_MS = 3000L;
    /** Velocity (blocks/tick, squared) below which a non-arrow projectile counts as motionless. */
    private static final double STUCK_VELOCITY_SQ = 1.0E-4;
    /** Stale-entry sweep of the (global) stuck-projectile map runs at most this often. */
    private static final long STUCK_MAP_SWEEP_INTERVAL_MS = 10_000L;
    private static final long STUCK_ENTRY_MAX_AGE_MS = 60_000L;
    private static final long BROADCAST_COOLDOWN_MS = 1000L;
    /** Purge expired grace entries after this many chunk loads (see {@link #freezeGraceUntilMs}). */
    private static final int PURGE_EVERY_LOADS = 1024;
    private static final int[] EXIT_DX = {0, 0, 1, -1};
    private static final int[] EXIT_DZ = {1, -1, 0, 0};

    private final Plugin plugin;
    private final Settings settings;
    private final FrozenChunkManager manager;
    private final Lang lang;
    private final NamespacedKey dropOwnerKey;
    /** Chunks are only monitored when something can freeze them or something has to be done
     *  inside a frozen one (redstone-frozen chunks need the item/projectile/new-arrival upkeep
     *  too, even with entities-protection off). */
    private final boolean monitoringEnabled;

    /** Square of chunks a player keeps monitored. Stored as geometry instead of a set of chunk
     *  keys: a refresh then only touches the chunks that entered or left the square. */
    private record Coverage(UUID worldId, int cx, int cz, int r) {
        boolean contains(UUID w, int x, int z) {
            return Math.abs(x - cx) <= r && Math.abs(z - cz) <= r && worldId.equals(w);
        }
    }

    private final Map<ChunkId, ScheduledTask> monitors               = new ConcurrentHashMap<>();
    private final Map<ChunkId, Long>          lastBroadcastMs        = new ConcurrentHashMap<>();
    private final Map<UUID, Coverage>         coverage               = new ConcurrentHashMap<>();
    /** How many players' coverage includes each chunk. A chunk is monitored while this is > 0. */
    private final Map<ChunkId, Integer>       interest               = new ConcurrentHashMap<>();
    private final Map<UUID, Long>             refreshedAt            = new ConcurrentHashMap<>();
    private final Set<UUID>                   refreshPending         = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long>             projectileStuckSinceMs = new ConcurrentHashMap<>();
    private final Set<ChunkId>                fastCheckScheduled     = ConcurrentHashMap.newKeySet();
    /** Freeze grace deadline of recently loaded chunks. Expired entries are useless, so they are
     *  purged every {@link #PURGE_EVERY_LOADS} loads instead of piling up for every loaded chunk. */
    private final Map<ChunkId, Long>          freezeGraceUntilMs     = new ConcurrentHashMap<>();
    private final AtomicInteger               loadsSincePurge        = new AtomicInteger();
    private final AtomicLong                  lastStuckSweepMs       = new AtomicLong();
    private final AtomicBoolean               doTickErrorLogged      = new AtomicBoolean(false);
    private volatile boolean active = true;

    public ChunkMonitor(Plugin plugin, Settings settings, FrozenChunkManager manager, Lang lang) {
        this.plugin = plugin;
        this.settings = settings;
        this.manager = manager;
        this.lang = lang;
        this.dropOwnerKey = new NamespacedKey(plugin, "dropOwner");
        this.monitoringEnabled = settings.entitiesProtectionEnabled || settings.redstoneProtectionEnabled;
    }

    public void runStartupScan() {
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, t -> {
            if (!active) return;
            for (Player p : Bukkit.getOnlinePlayers()) {
                p.getScheduler().execute(plugin, () -> refreshCoverage(p), null, 1L);
            }
            sweepAbandonedFrozenChunks(null);
        }, 20L);
    }

    /** Runs the instant-despawn check on every loaded frozen chunk (optionally of one world), each
     *  on its own region thread. Iterates the (small) frozen set rather than World#getLoadedChunks(),
     *  which is both far larger and not safe to call off the owning thread on Folia. */
    private void sweepAbandonedFrozenChunks(UUID onlyWorld) {
        if (!active || !settings.instantDespawnEnabled) return;
        for (FrozenChunkManager.FrozenInfo info : manager.getFrozenChunks()) {
            if (onlyWorld != null && !onlyWorld.equals(info.worldId())) continue;
            World w = Bukkit.getWorld(info.worldId());
            int cx = info.cx(), cz = info.cz();
            if (w == null || !w.isChunkLoaded(cx, cz)) continue;
            Bukkit.getRegionScheduler().execute(plugin, w, cx, cz, () -> {
                if (active && w.isChunkLoaded(cx, cz) && manager.isFrozen(w, cx, cz))
                    despawnIfAbandoned(w, cx, cz, w.getChunkAt(cx, cz).getEntities());
            });
        }
    }

    // ------------------------------------------------------------------ player coverage

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        p.getScheduler().execute(plugin, () -> refreshCoverage(p), null, 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        UUID worldId = p.getWorld().getUID();
        removeCoverage(p.getUniqueId());
        if (!settings.instantDespawnEnabled || !manager.hasAnyFrozenChunks()) return;
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, t -> sweepAbandonedFrozenChunks(worldId), 10L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent e) {
        Player p = e.getPlayer();
        removeCoverage(p.getUniqueId());
        p.getScheduler().execute(plugin, () -> refreshCoverage(p), null, 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        Player p = e.getPlayer();
        p.getScheduler().execute(plugin, () -> refreshCoverage(p), null, 2L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (!monitoringEnabled) return;
        Location from = e.getFrom(), to = e.getTo();
        if ((from.getBlockX() >> 4) == (to.getBlockX() >> 4) && (from.getBlockZ() >> 4) == (to.getBlockZ() >> 4)
                && from.getWorld() == to.getWorld()) return;
        refreshCoverage(e.getPlayer());
    }

    /** Recomputes which chunks this player keeps monitored. Rate-limited, but never lossy: a
     *  refresh that lands inside the cooldown schedules one trailing refresh for when it ends.
     *  Must run on the player's own thread. */
    private void refreshCoverage(Player p) {
        if (!active || !monitoringEnabled || p == null || !p.isOnline()) return;
        UUID pid = p.getUniqueId();
        long now = System.currentTimeMillis();
        Long last = refreshedAt.get(pid);
        if (last != null && now - last < REFRESH_COOLDOWN_MS) {
            if (refreshPending.add(pid)) {
                long delayTicks = Math.max(1L, (REFRESH_COOLDOWN_MS - (now - last)) / 50L + 1L);
                boolean scheduled = p.getScheduler().execute(plugin, () -> {
                    refreshPending.remove(pid);
                    refreshCoverage(p);
                }, () -> refreshPending.remove(pid), delayTicks);
                if (!scheduled) refreshPending.remove(pid);
            }
            return;
        }
        refreshedAt.put(pid, now);
        World w = p.getWorld();
        Location pLoc = p.getLocation();
        int r = Math.max(2, Math.min(32, w.getSimulationDistance() + 1));
        Coverage next = new Coverage(w.getUID(), pLoc.getBlockX() >> 4, pLoc.getBlockZ() >> 4, r);
        Coverage prev = coverage.put(pid, next);
        if (next.equals(prev)) return;
        if (prev != null) release(prev, next);
        for (int x = next.cx - r; x <= next.cx + r; x++) {
            for (int z = next.cz - r; z <= next.cz + r; z++) {
                if (prev != null && prev.contains(next.worldId, x, z)) continue;
                ChunkId k = new ChunkId(next.worldId, x, z);
                if (interest.merge(k, 1, Integer::sum) == 1 && w.isChunkLoaded(x, z)) ensureMonitored(w, k);
            }
        }
    }

    /** Drops this player's interest in every chunk of {@code old} that isn't also in {@code keep}. */
    private void release(Coverage old, Coverage keep) {
        for (int x = old.cx - old.r; x <= old.cx + old.r; x++) {
            for (int z = old.cz - old.r; z <= old.cz + old.r; z++) {
                if (keep != null && keep.contains(old.worldId, x, z)) continue;
                decrementInterest(new ChunkId(old.worldId, x, z));
            }
        }
    }

    private void removeCoverage(UUID pid) {
        refreshedAt.remove(pid);
        Coverage prev = coverage.remove(pid);
        if (prev != null) release(prev, null);
    }

    private void decrementInterest(ChunkId k) {
        interest.compute(k, (key, cur) -> {
            if (cur == null || cur <= 1) {
                ScheduledTask t = monitors.remove(key);
                if (t != null) cancelQuietly(t);
                return null;
            }
            return cur - 1;
        });
    }

    private boolean hasInterest(ChunkId k) {
        Integer n = interest.get(k);
        return n != null && n > 0;
    }

    // ------------------------------------------------------------------ chunk lifecycle

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent e) {
        if (!monitoringEnabled) return;
        Chunk c = e.getChunk();
        ChunkId k = ChunkId.of(e.getWorld(), c.getX(), c.getZ());
        startGrace(k);
        if (hasInterest(k)) ensureMonitored(e.getWorld(), k);
    }

    private void startGrace(ChunkId k) {
        if (!settings.entitiesProtectionEnabled || settings.entitiesGraceSeconds <= 0) return;
        long now = System.currentTimeMillis();
        freezeGraceUntilMs.put(k, now + settings.entitiesGraceSeconds * 1000L);
        if (loadsSincePurge.incrementAndGet() >= PURGE_EVERY_LOADS) {
            loadsSincePurge.set(0);
            freezeGraceUntilMs.values().removeIf(until -> until <= now);
        }
    }

    /** Entities are loaded separately from (and usually after) the chunk itself on Paper/Folia,
     *  so destroy-threshold has to look at them here - at ChunkLoadEvent time the chunk usually
     *  doesn't have its entities yet. Fires on the thread that owns the chunk. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(EntitiesLoadEvent e) {
        if (!settings.entitiesProtectionEnabled) return;
        Chunk chunk = e.getChunk();
        startGrace(ChunkId.of(e.getWorld(), chunk.getX(), chunk.getZ()));
        if (settings.destroyThreshold <= 0) return;
        List<Entity> loaded = e.getEntities();
        if (loaded.size() <= settings.destroyThreshold) return; // can't exceed it, skip the count
        if (settings.countNonIgnoredEntities(loaded) <= settings.destroyThreshold) return;
        int removed = 0;
        for (Entity ent : loaded) {
            if (ent instanceof Player || !ent.isValid() || settings.isIgnored(ent.getType())) continue;
            ent.remove();
            removed++;
        }
        if (removed > 0) {
            plugin.getLogger().info("destroy-threshold: removed " + removed + " entities from chunk "
                    + chunk.getX() + ", " + chunk.getZ() + " in " + e.getWorld().getName() + " on load.");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent e) {
        World w = e.getWorld();
        int cx = e.getChunk().getX(), cz = e.getChunk().getZ();
        ChunkId k = ChunkId.of(w, cx, cz);
        ScheduledTask t = monitors.remove(k);
        if (t != null) cancelQuietly(t);
        lastBroadcastMs.remove(k);
        freezeGraceUntilMs.remove(k);
        if (manager.isFrozen(w, cx, cz)) manager.unfreezeChunk(w, cx, cz);
    }

    private void ensureMonitored(World world, ChunkId k) {
        if (!active || !monitoringEnabled || !hasInterest(k)) return;
        // computeIfAbsent: two threads racing here can never schedule two tasks for one chunk.
        monitors.computeIfAbsent(k, key -> Bukkit.getRegionScheduler().runAtFixedRate(
                plugin, world, key.x(), key.z(), st -> tick(world, key, st), 1L, settings.checkPeriodTicks));
    }

    private void tick(World world, ChunkId k, ScheduledTask st) {
        if (!active || !hasInterest(k) || !world.isChunkLoaded(k.x(), k.z())) {
            st.cancel();
            monitors.remove(k, st); // only ever our own entry, never a newer task for the same chunk
            return;
        }
        doTick(world, k);
    }

    // ------------------------------------------------------------------ the check itself

    private void doTick(World world, ChunkId k) {
        if (!active) return;
        try {
            doTick0(world, k);
        } catch (Throwable t) {
            /* Core freeze/unfreeze loop: log the first failure so admins can report it, keep
             * retrying silently on later ticks (monitoring of the chunk is not stopped). */
            if (doTickErrorLogged.compareAndSet(false, true)) {
                plugin.getLogger().log(Level.WARNING, "entities-protection: unexpected error while checking a chunk", t);
            }
        }
    }

    private void doTick0(World world, ChunkId k) {
        int cx = k.x(), cz = k.z();
        if (!world.isChunkLoaded(cx, cz)) return;
        boolean frozenNow = manager.isFrozen(world, cx, cz);
        if (!frozenNow && !settings.entitiesProtectionEnabled) return; // nothing could freeze it, nothing to maintain
        Entity[] entities = world.getChunkAt(cx, cz).getEntities();
        // Fast path for the overwhelming majority of chunks: fewer entities than the threshold in
        // total can't reach it, whatever they are.
        if (!frozenNow && entities.length < settings.freezeThreshold) return;
        int count = settings.countNonIgnoredEntities(entities);
        boolean justFroze = false;
        if (settings.entitiesProtectionEnabled) {
            /* overload-purge only ever runs right at the moment a chunk is about to freeze (past
             * its grace period) - never merely because a frozen chunk is still busy, which would
             * purge every matching entity (e.g. an arrow flying through) on every single check. */
            if (!frozenNow && count >= settings.freezeThreshold) {
                Long graceUntil = freezeGraceUntilMs.get(k);
                if (graceUntil != null && System.currentTimeMillis() < graceUntil) return;
                if (graceUntil != null) freezeGraceUntilMs.remove(k, graceUntil);
                if (settings.overloadPurgeEnabled && !settings.overloadPurgeEntityTypes.isEmpty()) {
                    purgeOverload(entities);
                    count = settings.countNonIgnoredEntities(entities);
                }
                if (count < settings.freezeThreshold) return;
                justFroze = manager.freezeChunk(world, cx, cz, FrozenChunkManager.FreezeCause.ENTITY);
                frozenNow = true;
            } else if (frozenNow && count <= settings.unfreezeThreshold && !manager.isUnfreezeLocked(world, cx, cz)) {
                manager.unfreezeChunk(world, cx, cz);
                return;
            }
        }
        if (!frozenNow) return;
        manager.updateEntityCount(world, cx, cz, count);
        if (settings.itemRedirect) redirectFrozenItems(world, cx, cz, entities);
        if (settings.barrierEnabled && settings.watchProjectilesEnabled) checkProjectileStuck(entities);
        if (settings.instantDespawnEnabled) despawnIfAbandoned(world, cx, cz, entities);
        if (settings.frozenChunkRemoveNewArrivals) manager.removeNewArrivals(world, cx, cz, entities);
        if (justFroze) maybeBroadcast(world, k, count);
    }

    /** Removes a projectile only once it's genuinely stuck, never one merely passing through - an
     *  arrow/trident counts as stuck solely via {@link AbstractArrow#isInBlock()}; every other
     *  projectile only once its velocity is essentially zero. Fishing bobbers and fireworks are
     *  skipped entirely (a bobber legitimately sits still, an elytra firework moves with its
     *  rider). XP orbs in a frozen chunk count as stuck by mere presence. */
    private void checkProjectileStuck(Entity[] entities) {
        long now = System.currentTimeMillis();
        for (Entity e : entities) {
            boolean stuck;
            if (e instanceof AbstractArrow arrow) stuck = arrow.isInBlock();
            else if (e instanceof ExperienceOrb) stuck = true;
            else if (e instanceof FishHook || e instanceof Firework) continue;
            else if (e instanceof Projectile) stuck = e.getVelocity().lengthSquared() < STUCK_VELOCITY_SQ;
            else continue;
            UUID id = e.getUniqueId();
            if (!stuck || !e.isValid()) {
                projectileStuckSinceMs.remove(id);
                continue;
            }
            long since = projectileStuckSinceMs.computeIfAbsent(id, x -> now);
            if (now - since >= PROJECTILE_STUCK_REMOVE_MS) {
                e.remove();
                projectileStuckSinceMs.remove(id);
            }
        }
        long lastSweep = lastStuckSweepMs.get();
        if (now - lastSweep >= STUCK_MAP_SWEEP_INTERVAL_MS && lastStuckSweepMs.compareAndSet(lastSweep, now)) {
            projectileStuckSinceMs.values().removeIf(since -> now - since > STUCK_ENTRY_MAX_AGE_MS);
        }
    }

    /** First loaded, unfrozen chunk directly next to (cx, cz), packed with ChunkId.pack - or
     *  {@link Long#MIN_VALUE} if there is none. */
    private long findExitCell(World world, int cx, int cz) {
        for (int i = 0; i < 4; i++) {
            int ncx = cx + EXIT_DX[i], ncz = cz + EXIT_DZ[i];
            if (!manager.isFrozen(world, ncx, ncz) && world.isChunkLoaded(ncx, ncz)) return ChunkId.pack(ncx, ncz);
        }
        return Long.MIN_VALUE;
    }

    /** Drops the stack in the middle of chunk (dcx, dcz) at height y, on that chunk's thread. */
    private void dropInChunk(World world, int dcx, int dcz, double y, ItemStack stack) {
        Location at = new Location(world, (dcx << 4) + 8.0, y, (dcz << 4) + 8.0);
        Bukkit.getRegionScheduler().execute(plugin, world, dcx, dcz, () -> world.dropItemNaturally(at, stack));
    }

    /** Last-resort drop used only if returning an item to its owner's inventory fails (e.g. they
     *  disconnected in the same instant). Never silently discards the item. */
    private void dropAtNearestExit(World world, int cx, int cz, double y, ItemStack stack) {
        long cell = findExitCell(world, cx, cz);
        if (cell == Long.MIN_VALUE) dropInChunk(world, cx, cz, y, stack);
        else dropInChunk(world, (int) (cell >> 32), (int) cell, y, stack);
    }

    private void redirectFrozenItems(World world, int cx, int cz, Entity[] entities) {
        for (Entity e : entities) {
            if (!(e instanceof Item item) || !item.isValid()) continue;
            if (item.getPickupDelay() == Integer.MAX_VALUE) continue; // display item of a shop/hologram plugin
            Player owner = ownerOf(item);
            long exitCell = Long.MIN_VALUE;
            if (owner == null) {
                exitCell = findExitCell(world, cx, cz);
                if (exitCell == Long.MIN_VALUE) continue; // no safe destination yet; retry next check
            }
            item.setPickupDelay(Integer.MAX_VALUE);
            ItemStack stack = item.getItemStack().clone();
            final double itemY = item.getLocation().getY(); // captured before remove()
            item.remove();
            if (owner == null) {
                dropInChunk(world, (int) (exitCell >> 32), (int) exitCell, itemY, stack);
                continue;
            }
            final Player finalOwner = owner;
            boolean scheduled = owner.getScheduler().execute(plugin, () -> {
                finalOwner.getInventory().addItem(stack).values()
                        .forEach(rem -> finalOwner.getWorld().dropItemNaturally(finalOwner.getLocation(), rem));
                finalOwner.updateInventory();
            }, () -> dropAtNearestExit(world, cx, cz, itemY, stack), 1L);
            if (!scheduled) dropAtNearestExit(world, cx, cz, itemY, stack);
        }
    }

    private Player ownerOf(Item item) {
        String ownerStr = item.getPersistentDataContainer().get(dropOwnerKey, PersistentDataType.STRING);
        if (ownerStr == null) return null;
        try {
            Player candidate = Bukkit.getPlayer(UUID.fromString(ownerStr));
            return candidate != null && candidate.isOnline() ? candidate : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** A burst of spawns in a monitored chunk gets an extra check two ticks later instead of
     *  waiting for the next periodic one - a spawner/egg machine is caught within a tenth of a
     *  second. At most one such check is pending per chunk. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntitySpawnAdaptive(EntitySpawnEvent e) {
        if (!active || !settings.entitiesProtectionEnabled) return;
        Entity ent = e.getEntity();
        if (ent instanceof Player || ent instanceof Item || settings.isIgnored(ent.getType())) return;
        Location eLoc = e.getLocation();
        World w = eLoc.getWorld();
        if (w == null) return;
        ChunkId k = new ChunkId(w.getUID(), eLoc.getBlockX() >> 4, eLoc.getBlockZ() >> 4);
        if (!hasInterest(k) || !fastCheckScheduled.add(k)) return;
        Bukkit.getRegionScheduler().runDelayed(plugin, w, k.x(), k.z(), t -> {
            fastCheckScheduled.remove(k);
            doTick(w, k);
        }, 2L);
    }

    /** Instant-despawns eligible entities of a frozen chunk if no (living) player is within
     *  instant-despawn.radius of its center. Must run on the chunk's own region thread. */
    private void despawnIfAbandoned(World world, int cx, int cz, Entity[] entities) {
        double r = settings.instantDespawnRadius;
        double rSq = r * r;
        double ccx = (cx << 4) + 8.0, ccz = (cz << 4) + 8.0;
        for (Player p : world.getPlayers()) {
            if (p.isDead()) continue;
            Location pLoc = p.getLocation();
            double dx = pLoc.getX() - ccx, dz = pLoc.getZ() - ccz;
            if (dx * dx + dz * dz <= rSq) return;
        }
        for (Entity e : entities) {
            if (e.isValid() && isEligibleForInstantDespawn(e)) e.remove();
        }
    }

    /** Shared "may this entity be instant-despawned" rule, used both by the automatic
     *  frozen-chunk clean-up and by /chunk despawn. */
    private boolean isEligibleForInstantDespawn(Entity e) {
        if (e instanceof Player || e instanceof Projectile) return false;
        if (settings.isIgnored(e.getType()) || settings.isInstantDespawnIgnored(e.getType())) return false;
        if (!settings.instantDespawnNamedEntity && e.customName() != null) return false;
        return !FrozenChunkManager.carriesPlayer(e);
    }

    /** Manually, instantly despawns every eligible entity in a single chunk right now - used by
     *  /chunk despawn. Must be called from the region thread that owns (world, cx, cz). */
    public int instantDespawnChunk(World world, int cx, int cz) {
        if (!world.isChunkLoaded(cx, cz)) return 0;
        int removed = 0;
        for (Entity e : world.getChunkAt(cx, cz).getEntities()) {
            if (!e.isValid() || !isEligibleForInstantDespawn(e)) continue;
            e.remove();
            removed++;
        }
        return removed;
    }

    private void purgeOverload(Entity[] entities) {
        for (Entity e : entities) {
            if (e instanceof Player) continue;
            if (settings.shouldPurgeProjectileType(e.getType()) && !settings.isIgnored(e.getType())) e.remove();
        }
    }

    private void maybeBroadcast(World world, ChunkId k, int count) {
        if (!settings.broadcast) return;
        long now = System.currentTimeMillis();
        Long last = lastBroadcastMs.put(k, now);
        if (last != null && now - last < BROADCAST_COOLDOWN_MS) return; // freeze/unfreeze flapping
        Broadcast.toNotified(plugin, lang.broadcastBase(world, k.x(), k.z())
                .append(lang.component("messages.broadcast-entity-suffix", "&c (entity=%count%)", "count", count)));
    }

    private static void cancelQuietly(ScheduledTask t) {
        try { t.cancel(); } catch (Throwable ignored) {}
    }

    public void shutdown() {
        active = false;
        monitors.values().forEach(ChunkMonitor::cancelQuietly);
        monitors.clear();
        lastBroadcastMs.clear();
        coverage.clear();
        interest.clear();
        refreshedAt.clear();
        refreshPending.clear();
        projectileStuckSinceMs.clear();
        fastCheckScheduled.clear();
        freezeGraceUntilMs.clear();
    }
}
