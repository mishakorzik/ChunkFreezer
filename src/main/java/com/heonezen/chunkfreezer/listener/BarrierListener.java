package com.heonezen.chunkfreezer.listener;

import com.heonezen.chunkfreezer.config.Lang;
import com.heonezen.chunkfreezer.config.Settings;
import com.heonezen.chunkfreezer.freeze.ChunkId;
import com.heonezen.chunkfreezer.freeze.FrozenChunkManager;
import com.heonezen.chunkfreezer.util.EntityTypeResolver;
import com.heonezen.chunkfreezer.util.ParticleWalls;
import com.heonezen.chunkfreezer.util.PlayerTasks;
import com.heonezen.chunkfreezer.util.SafeSpots;
import com.heonezen.chunkfreezer.util.TeleportCompat;
import io.papermc.paper.event.entity.EntityMoveEvent;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.ThrownExpBottle;
import org.bukkit.entity.ThrownPotion;
import org.bukkit.entity.Trident;
import org.bukkit.entity.Vehicle;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

public final class BarrierListener implements Listener {

    private static final long NOTIFY_COOLDOWN_MS = 1000L;
    /** Blocks/tick squared; a faster attempted move is an external force (piston, knockback) -
     *  no bounce is applied against it. */
    private static final double MAX_NATURAL_SPEED_SQ = 1.0;
    /** Blocks/tick; guarantees a clearly felt pushback even from a near-standstill approach. */
    private static final double MIN_BOUNCE_SPEED = 0.35;
    /** Dropped items are only watched if they appear this close (in chunks) to a frozen chunk -
     *  starting a repeating task for every item spawned anywhere would be very expensive. */
    private static final int ITEM_WATCH_RADIUS_CHUNKS = 2;
    private static final long ITEM_WATCH_PERIOD_TICKS = 3L;
    /** Consecutive watch checks an item has to lie still before watching stops (~5 seconds). A
     *  resting item can't roll into a frozen chunk on its own any more; anything that later pushes
     *  it in is still caught by ChunkMonitor's periodic frozen-chunk sweep. */
    private static final int ITEM_STILL_CHECKS_TO_STOP = 34;
    private static final Particle.DustOptions BORDER_DUST = new Particle.DustOptions(Color.fromRGB(220, 30, 30), 0.85f);

    private final Plugin plugin;
    private final Settings settings;
    private final FrozenChunkManager frozen;
    private final Lang lang;
    private final NamespacedKey ownerKey;
    private final Map<UUID, WatchState> watch               = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean>    playerInFrozenCache = new ConcurrentHashMap<>();
    private final Map<UUID, ChunkId>    lastCheckedChunk    = new ConcurrentHashMap<>();
    private final Map<UUID, Long>       lastNotifyMs        = new ConcurrentHashMap<>();
    /** One-shot "let the next teleport through" flags for players (admin /chunk go and the
     *  barrier's own corrections) and for non-player entities (vehicle corrections). */
    private final Set<UUID> playerTeleportExempt = ConcurrentHashMap.newKeySet();
    private final Set<UUID> entityTeleportExempt = ConcurrentHashMap.newKeySet();
    private final Set<UUID> teleportInFlight     = ConcurrentHashMap.newKeySet();
    private final PlayerTasks playerTasks;

    /** EntityMoveEvent is the single most expensive event a plugin can listen to: once anyone
     *  listens, Paper builds an event (plus two Locations) for every living entity that moves,
     *  every tick. It is only needed while at least one chunk is frozen, so this listener is
     *  registered only for exactly that time (see {@link #syncLivingMoveListener()}). */
    private final LivingMoveHandler livingMoveHandler = new LivingMoveHandler();
    private final Object livingMoveLock = new Object();
    private boolean livingMoveRegistered;
    private volatile boolean active = true;
    private final AtomicBoolean tickErrorLogged = new AtomicBoolean(false);

    public BarrierListener(Plugin plugin, Settings settings, FrozenChunkManager frozen, Lang lang) {
        this.plugin = plugin;
        this.settings = settings;
        this.frozen = frozen;
        this.lang = lang;
        this.ownerKey = new NamespacedKey(plugin, "dropOwner");
        this.playerTasks = new PlayerTasks(plugin, this::needsPlayerTask, 5L, 6L, this::tickPlayer);
    }

    public void startParticleTasks() {
        if (!needsPlayerTask()) return;
        for (Player p : Bukkit.getOnlinePlayers()) playerTasks.start(p);
    }

    public void shutdown() {
        active = false;
        syncLivingMoveListener();
        playerTasks.close();
        for (WatchState st : watch.values()) {
            ScheduledTask t = st.task;
            if (t != null) cancelQuietly(t);
        }
        watch.clear();
        playerInFrozenCache.clear();
        lastCheckedChunk.clear();
        lastNotifyMs.clear();
        playerTeleportExempt.clear();
        entityTeleportExempt.clear();
        teleportInFlight.clear();
    }

    /** (Un)registers the EntityMoveEvent handler so that it is registered exactly while it can do
     *  something: barrier + watch-entities on and at least one chunk frozen. Called after every
     *  change to the set of frozen chunks; serialized, so the last call always wins with the
     *  then-current state. */
    public void syncLivingMoveListener() {
        synchronized (livingMoveLock) {
            boolean want = active && plugin.isEnabled() && settings.barrierEnabled && settings.watchEntitiesEnabled
                    && frozen.hasAnyFrozenChunks();
            if (want == livingMoveRegistered) return;
            if (want) Bukkit.getPluginManager().registerEvents(livingMoveHandler, plugin);
            else HandlerList.unregisterAll(livingMoveHandler);
            livingMoveRegistered = want;
        }
    }

    /** Whether this player (or the vehicle they're riding) was inside a frozen chunk as of the
     *  last barrier tick (a few times a second, not a live per-call lookup) - backs the public
     *  API's ChunkFreezerAPI#isPlayerInFrozenChunk(). */
    public boolean isPlayerInFrozenChunk(UUID playerId) {
        return Boolean.TRUE.equals(playerInFrozenCache.get(playerId));
    }

    // ------------------------------------------------------------------ geometry helpers

    private static int cx(Location l) { return l.getBlockX() >> 4; }
    private static int cz(Location l) { return l.getBlockZ() >> 4; }
    private static int chunkOf(double coord) { return ((int) Math.floor(coord)) >> 4; }

    private static boolean isExempt(Player p) {
        GameMode gm = p.getGameMode();
        return gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR || p.hasPermission("chunkfreezer.bypass");
    }

    private boolean frozenAt(Location loc) {
        World w = loc.getWorld();
        return w != null && frozen.isFrozen(w, cx(loc), cz(loc));
    }

    private boolean frozenBlock(Block b) {
        return frozen.isFrozen(b.getWorld(), b.getX() >> 4, b.getZ() >> 4);
    }

    /** Whether an entity moving from {@code from} to {@code to} newly touches a frozen chunk - one
     *  its bounding box (horizontal footprint) wasn't already touching at {@code from}. Standing
     *  in a chunk that froze around you is not "entering" it. Allocation-free. */
    private boolean entersNewFrozenChunk(Entity ent, Location from, Location to) {
        World w = to.getWorld();
        if (w == null) return false;
        double half = Math.max(ent.getWidth() / 2.0, 0.05);
        double tx = to.getX(), tz = to.getZ();
        double rx = tx - Math.floor(tx / 16.0) * 16.0, rz = tz - Math.floor(tz / 16.0) * 16.0;
        double margin = half + 0.05;
        boolean nearBoundary = !(rx > margin && rx < 16 - margin && rz > margin && rz < 16 - margin);
        // Fast path: the box is deep inside one chunk, which isn't frozen.
        if (!nearBoundary && !frozen.isFrozen(w, chunkOf(tx), chunkOf(tz))) return false;
        double fx = from.getX(), fz = from.getZ();
        return touchesNewFrozenCell(w, tx - half, tx + half, tz - half, tz + half,
                chunkOf(fx - half), chunkOf(fx + half), chunkOf(fz - half), chunkOf(fz + half));
    }

    /** Whether the box [minX..maxX] x [minZ..maxZ] touches a frozen chunk outside the already
     *  permitted chunk rectangle [pMinCx..pMaxCx] x [pMinCz..pMaxCz]. */
    private boolean touchesNewFrozenCell(World w, double minX, double maxX, double minZ, double maxZ,
                                         int pMinCx, int pMaxCx, int pMinCz, int pMaxCz) {
        int maxCx = chunkOf(maxX), minCz = chunkOf(minZ), maxCz = chunkOf(maxZ);
        for (int ix = chunkOf(minX); ix <= maxCx; ix++) {
            boolean xPermitted = ix >= pMinCx && ix <= pMaxCx;
            for (int iz = minCz; iz <= maxCz; iz++) {
                if (xPermitted && iz >= pMinCz && iz <= pMaxCz) continue;
                if (frozen.isFrozen(w, ix, iz)) return true;
            }
        }
        return false;
    }

    /** The furthest point along from -> to (binary search, horizontal only) at which the entity
     *  still doesn't touch a frozen chunk it wasn't already touching at from. */
    private Location clampAlongPath(Entity ent, Location from, Location to) {
        World w = to.getWorld();
        double dx = to.getX() - from.getX();
        double dz = to.getZ() - from.getZ();
        if (w == null || (Math.abs(dx) < 1e-9 && Math.abs(dz) < 1e-9)) return from.clone();
        double half = Math.max(ent.getWidth() / 2.0, 0.05);
        double fx = from.getX(), fz = from.getZ();
        int pMinCx = chunkOf(fx - half), pMaxCx = chunkOf(fx + half);
        int pMinCz = chunkOf(fz - half), pMaxCz = chunkOf(fz + half);
        double lo = 0.0, hi = 1.0;
        for (int i = 0; i < 10; i++) {
            double mid = (lo + hi) * 0.5;
            double mx = fx + dx * mid, mz = fz + dz * mid;
            if (touchesNewFrozenCell(w, mx - half, mx + half, mz - half, mz + half, pMinCx, pMaxCx, pMinCz, pMaxCz)) hi = mid;
            else lo = mid;
        }
        Location safe = to.clone();
        safe.setX(fx + dx * lo);
        safe.setZ(fz + dz * lo);
        return safe;
    }

    /** Reverse-and-scale the attempted horizontal movement into a bounce-back velocity. Returns
     *  a zero vector for a move far beyond normal entity speed (a piston push, knockback, ...)
     *  instead of fighting that external force. */
    private static Vector computeBounce(Location from, Location to, double multiplier) {
        double dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
        double lenSq = dx * dx + dz * dz;
        if (lenSq > MAX_NATURAL_SPEED_SQ || lenSq < 1e-9) return new Vector();
        double len = Math.sqrt(lenSq);
        double speed = Math.max(len, MIN_BOUNCE_SPEED) * multiplier;
        return new Vector(-dx / len * speed, 0, -dz / len * speed);
    }

    // ------------------------------------------------------------------ messages / exemptions

    private boolean needsPlayerTask() {
        return active && settings.barrierEnabled && settings.watchPlayersEnabled;
    }

    private Component frozenChatMessage() {
        return lang.prefixed("messages.frozen-chat", "&cThis chunk is frozen!");
    }

    private void sendFrozen(Player p) {
        p.getScheduler().execute(plugin, () -> p.sendMessage(frozenChatMessage()), null, 1L);
    }

    /** Tells a player their entry attempt was blocked (at most once per second) and applies
     *  damage-on-entry if configured. damage-on-entry: 0 only disables the damage - the chat
     *  warning is still sent, so the player knows why they were bounced back. */
    private void notifyBlocked(Player p) {
        long now = System.currentTimeMillis();
        UUID id = p.getUniqueId();
        Long last = lastNotifyMs.get(id);
        if (last != null && now - last < NOTIFY_COOLDOWN_MS) return;
        lastNotifyMs.put(id, now);
        final double damage = settings.watchPlayersEnabled ? settings.damageOnEntry : 0.0;
        p.getScheduler().execute(plugin, () -> {
            if (damage > 0 && p.isValid()) p.damage(damage);
            p.sendMessage(frozenChatMessage());
        }, null, 1L);
    }

    /** Called by /chunk go right before teleporting the executing admin, so the very next
     *  teleport (even into a frozen chunk) is allowed through unconditionally - an explicit admin
     *  command should always succeed. Consumed by onPlayerTeleportCleanup. */
    public void allowNextTeleport(UUID playerId) { playerTeleportExempt.add(playerId); }

    /** Drops a pending one-shot exemption, e.g. once the teleport it was granted for completed or
     *  failed before it ever fired a teleport event. */
    public void revokeTeleportExemption(UUID playerId) { playerTeleportExempt.remove(playerId); }

    /** Marks this entity's very next teleport event as exempt from the barrier's own "is the
     *  destination frozen" check - otherwise a correction that lands next to a frozen chunk could
     *  be cancelled by this very listener. Always paired with {@link #clearOwnCorrection} once
     *  the teleport completed: plugin teleports of non-player entities don't necessarily fire an
     *  EntityTeleportEvent, and an exemption left behind would leak (and let the entity's next
     *  natural teleport through). */
    private void exemptOwnCorrection(Entity ent) {
        if (ent instanceof Player pl) playerTeleportExempt.add(pl.getUniqueId());
        else entityTeleportExempt.add(ent.getUniqueId());
    }

    private void clearOwnCorrection(Entity ent) {
        if (ent instanceof Player pl) playerTeleportExempt.remove(pl.getUniqueId());
        else entityTeleportExempt.remove(ent.getUniqueId());
    }

    private void returnItemToPlayer(Player p, ItemStack item, Location fallback) {
        boolean scheduled = p.getScheduler().execute(plugin, () -> {
            p.getInventory().addItem(item).values().forEach(rem -> p.getWorld().dropItemNaturally(p.getLocation(), rem));
            p.updateInventory();
        }, () -> dropAt(fallback, item), 1L);
        if (!scheduled) dropAt(fallback, item);
    }

    private void dropAt(Location loc, ItemStack item) {
        if (loc == null) return;
        World w = loc.getWorld();
        if (w == null) return;
        Bukkit.getRegionScheduler().execute(plugin, w, cx(loc), cz(loc), () -> w.dropItemNaturally(loc, item));
    }

    // ------------------------------------------------------------------ projectiles

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onProjectileHitInFrozen(ProjectileHitEvent e) {
        if (!settings.barrierEnabled || !settings.watchProjectilesEnabled || !frozen.hasAnyFrozenChunks()) return;
        Entity ent = e.getEntity();
        if (ent instanceof EnderPearl) return;
        Entity hitEntity = e.getHitEntity();
        boolean isSplash = ent instanceof ThrownPotion || ent instanceof ThrownExpBottle;
        if (hitEntity != null && !isSplash) return; // arrows/tridents hitting a living entity: let damage apply normally
        Block hitBlock = e.getHitBlock();
        Location loc = hitEntity != null ? hitEntity.getLocation()
                : hitBlock != null ? hitBlock.getLocation().add(0.5, 0.5, 0.5)
                : ent.getLocation();
        if (!frozenAt(loc)) return;
        if (ent instanceof Trident trident && trident.getShooter() instanceof Player shooter && !isExempt(shooter)) {
            e.setCancelled(true);
            ItemStack item = trident.getItemStack().clone();
            trident.remove();
            returnItemToPlayer(shooter, item, loc);
            return;
        }
        if (ent instanceof ThrownPotion potion && potion.getShooter() instanceof Player thrower && !isExempt(thrower)) {
            e.setCancelled(true);
            ItemStack item = potion.getItem().clone();
            potion.remove();
            returnItemToPlayer(thrower, item, loc);
            return;
        }
        if (ent instanceof ThrownExpBottle bottle && bottle.getShooter() instanceof Player thrower && !isExempt(thrower)) {
            e.setCancelled(true);
            bottle.remove();
            returnItemToPlayer(thrower, new ItemStack(Material.EXPERIENCE_BOTTLE, 1), loc);
            return;
        }
        if (!ent.isValid()) return;
        final Vector vel = ent.getVelocity();
        e.setCancelled(true);
        if (vel.lengthSquared() > 1e-6) {
            ent.getScheduler().execute(plugin, () -> {
                if (ent.isValid()) ent.setVelocity(vel);
            }, null, 1L);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEnderPearlHit(ProjectileHitEvent e) {
        if (!settings.barrierEnabled || !settings.watchPlayersEnabled || !frozen.hasAnyFrozenChunks()) return;
        if (!(e.getEntity() instanceof EnderPearl pearl)) return;
        if (!(pearl.getShooter() instanceof Player p) || isExempt(p)) return;
        Location loc = pearl.getLocation();
        if (!frozenAt(loc)) return;
        e.setCancelled(true);
        pearl.remove();
        returnItemToPlayer(p, new ItemStack(Material.ENDER_PEARL, 1), loc);
        notifyBlocked(p);
    }

    // ------------------------------------------------------------------ players

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent e) {
        if (!settings.barrierEnabled || !settings.watchPlayersEnabled || !frozen.hasAnyFrozenChunks()) return;
        Player p = e.getPlayer();
        if (p.getVehicle() != null || isExempt(p)) return;
        Location from = e.getFrom(), to = e.getTo();
        if (!entersNewFrozenChunk(p, from, to)) return;
        e.setCancelled(true);
        p.setVelocity(new Vector());
        notifyBlocked(p);
        UUID id = p.getUniqueId();
        if (!teleportInFlight.add(id)) return; // a correction is already resolving; don't stack another
        Location safe = clampAlongPath(p, from, to);
        Vector bounce = computeBounce(from, to, settings.playerBounceMultiplier);
        exemptOwnCorrection(p);
        p.teleportAsync(safe).whenComplete((ok, err) -> {
            teleportInFlight.remove(id);
            clearOwnCorrection(p);
            if (Boolean.TRUE.equals(ok)) p.getScheduler().execute(plugin, () -> p.setVelocity(bounce), null, 1L);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent e) {
        Player p = e.getPlayer();
        /* Peek, don't consume: onPlayerTeleportWithMount is a second HIGHEST handler for this same
         * event and needs to see the same exemption. onPlayerTeleportCleanup (MONITOR) removes it
         * once, after both ran. */
        if (playerTeleportExempt.contains(p.getUniqueId())) return;
        if (!settings.barrierEnabled || !frozen.hasAnyFrozenChunks() || isExempt(p)) return;
        Location to = e.getTo();
        /* Getting out of bed teleports the player onto the bed - if that bed sits in a frozen
         * chunk, they would be left standing inside it. Handled regardless of watch-players. */
        if (e.getCause() == PlayerTeleportEvent.TeleportCause.EXIT_BED && frozenAt(to)) {
            Location safe = SafeSpots.nearestUnfrozen(frozen, to);
            if (safe != null) e.setTo(safe);
            else e.setCancelled(true);
            return;
        }
        if (!settings.watchPlayersEnabled) return;
        if (TeleportCompat.isRandomConsumeTeleport(e.getCause()) && frozenAt(to)) {
            Location reroll = rerollChorusDestination(to);
            if (reroll != null) {
                e.setTo(reroll);
                return;
            }
            e.setCancelled(true);
            sendFrozen(p);
            return;
        }
        if (settings.blockedTeleportCauses.contains(e.getCause()) && frozenAt(to)) e.setCancelled(true);
    }

    private Location rerollChorusDestination(Location vanillaTo) {
        World w = vanillaTo.getWorld();
        if (w == null) return null;
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        for (int i = 0; i < 20; i++) {
            double x = vanillaTo.getX() + (rng.nextDouble() - 0.5) * 16.0;
            double z = vanillaTo.getZ() + (rng.nextDouble() - 0.5) * 16.0;
            int bcx = chunkOf(x), bcz = chunkOf(z);
            if (frozen.isFrozen(w, bcx, bcz)) continue;
            // Only read blocks this thread is allowed to touch (Folia) and that are already loaded.
            if (!w.isChunkLoaded(bcx, bcz) || !Bukkit.isOwnedByCurrentRegion(w, bcx, bcz)) continue;
            int y = w.getHighestBlockYAt((int) Math.floor(x), (int) Math.floor(z)) + 1;
            return new Location(w, x, y, z, vanillaTo.getYaw(), vanillaTo.getPitch());
        }
        return null;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerTeleportWithMount(PlayerTeleportEvent e) {
        Player p = e.getPlayer();
        if (playerTeleportExempt.contains(p.getUniqueId())) return;
        if (!settings.barrierEnabled || !settings.watchPlayersEnabled || !frozen.hasAnyFrozenChunks()) return;
        Entity veh = p.getVehicle();
        if (veh == null || entityTeleportExempt.contains(veh.getUniqueId()) || isExempt(p)) return;
        if (frozenAt(e.getTo())) e.setCancelled(true);
    }

    /** Runs after every other listener has had a chance to see the exemption, then clears the
     *  one-shot flag so it can't leak into a later, unrelated teleport. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerTeleportCleanup(PlayerTeleportEvent e) {
        playerTeleportExempt.remove(e.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------------ mobs and vehicles

    /** Registered only while at least one chunk is frozen - see {@link #syncLivingMoveListener()}. */
    public final class LivingMoveHandler implements Listener {
        @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
        public void onLivingMove(EntityMoveEvent e) {
            handleLivingMove(e);
        }
    }

    private void handleLivingMove(EntityMoveEvent e) {
        if (!active || !frozen.hasAnyFrozenChunks()) return;
        if (!e.hasChangedBlock() && !e.hasChangedPosition()) return;
        LivingEntity le = e.getEntity();
        if (le instanceof Player || settings.isIgnored(le.getType())) return;
        Location from = e.getFrom(), to = e.getTo();
        if (!entersNewFrozenChunk(le, from, to) || ridersAllExempt(le)) return;
        e.setCancelled(true);
        le.setVelocity(computeBounce(from, to, settings.entityBounceMultiplier));
        notifyRiders(le);
        if (le instanceof Mob mob) mob.setTarget(null);
    }

    /** True if the entity carries at least one player and every player on it is exempt. */
    private static boolean ridersAllExempt(Entity vehicle) {
        boolean anyPlayer = false;
        for (Entity pass : vehicle.getPassengers()) {
            if (!(pass instanceof Player player)) continue;
            if (!isExempt(player)) return false;
            anyPlayer = true;
        }
        return anyPlayer;
    }

    private void notifyRiders(Entity vehicle) {
        for (Entity pass : vehicle.getPassengers()) {
            if (pass instanceof Player player && !isExempt(player)) notifyBlocked(player);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityTeleport(EntityTeleportEvent e) {
        Entity ent = e.getEntity();
        if (entityTeleportExempt.contains(ent.getUniqueId())) return;
        if (!settings.barrierEnabled || !settings.watchEntitiesEnabled || !frozen.hasAnyFrozenChunks()) return;
        if (ent instanceof Player || settings.isIgnored(ent.getType())) return;
        Location to = e.getTo();
        if (to != null && entersNewFrozenChunk(ent, e.getFrom(), to)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityTeleportCleanup(EntityTeleportEvent e) {
        entityTeleportExempt.remove(e.getEntity().getUniqueId());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onVehicleMove(VehicleMoveEvent e) {
        if (!settings.barrierEnabled || !settings.watchEntitiesEnabled || !frozen.hasAnyFrozenChunks()) return;
        Vehicle v = e.getVehicle();
        Location from = e.getFrom(), to = e.getTo();
        if (!entersNewFrozenChunk(v, from, to) || ridersAllExempt(v)) return;
        if (!teleportInFlight.add(v.getUniqueId())) return; // a correction is already resolving; don't stack another
        notifyRiders(v);
        correctVehicle(v, clampAlongPath(v, from, to), computeBounce(from, to, settings.entityBounceMultiplier), 0);
    }

    /** Teleports a vehicle back out of a frozen chunk it already physically entered -
     *  VehicleMoveEvent can't be cancelled, so this after-the-fact correction is the only tool
     *  the API gives us. Retries a few times if the teleport itself fails. */
    private void correctVehicle(Vehicle v, Location safe, Vector bounce, int attempt) {
        UUID id = v.getUniqueId();
        if (!active || !v.isValid()) {
            teleportInFlight.remove(id);
            return;
        }
        exemptOwnCorrection(v);
        TeleportCompat.teleportKeepingPassengers(v, safe).whenComplete((ok, err) -> {
            clearOwnCorrection(v);
            if (Boolean.TRUE.equals(ok)) {
                teleportInFlight.remove(id);
                v.getScheduler().execute(plugin, () -> {
                    if (!v.isValid()) return;
                    v.setVelocity(bounce);
                    if (v instanceof Mob mob) mob.setTarget(null);
                }, null, 1L);
                return;
            }
            boolean retried = attempt < 3 && v.getScheduler().execute(plugin,
                    () -> correctVehicle(v, safe, bounce, attempt + 1), () -> teleportInFlight.remove(id), 1L);
            if (!retried) teleportInFlight.remove(id);
        });
    }

    // ------------------------------------------------------------------ items / blocks

    /** Pre-emptive block for every item that puts something into the world: mob buckets,
     *  water/lava/powder-snow buckets, boats, minecarts, spawn eggs, armor stands, item frames,
     *  leads, ... Right clicks only - holding such an item must not stop a player from breaking
     *  blocks.
     *
     *  <p><b>Deliberately does NOT skip already-cancelled events:</b> since Minecraft 1.21.9 a
     *  bucket is used through {@code Item#use}, reached via the "use item in air" path for which
     *  Paper pre-cancels the PlayerInteractEvent - with ignoreCancelled the handler would never
     *  see bucket uses. Both interaction results are denied explicitly for the same reason. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntitySpawnItemUse(PlayerInteractEvent e) {
        if (!settings.barrierEnabled || !frozen.hasAnyFrozenChunks() || !e.getAction().isRightClick()) return;
        ItemStack item = e.getItem();
        if (item == null) return;
        Material type = item.getType();
        if (!EntityTypeResolver.isPlaceable(type) && !settings.extraEntityPlacingItems.contains(type)) return;
        Player p = e.getPlayer();
        // Cheap lookups first; only read the item's meta once the target really is frozen.
        if (!targetsFrozenChunk(e, p)) return;
        EntityType resulting = EntityTypeResolver.resolveWithMeta(item);
        if (resulting != null && settings.isFrozenChunkIgnored(resulting)) return;
        e.setUseInteractedBlock(Event.Result.DENY);
        e.setUseItemInHand(Event.Result.DENY);
        e.setCancelled(true);
        p.getScheduler().execute(plugin, p::updateInventory, null, 1L);
    }

    /** Whether this interaction would put something into a frozen chunk: the clicked block, the
     *  block on the clicked face (where a bucket empties / a mob appears - matters at chunk
     *  borders), or the player's own position when clicking air. */
    private boolean targetsFrozenChunk(PlayerInteractEvent e, Player p) {
        Block clicked = e.getClickedBlock();
        if (clicked == null) return frozenAt(p.getLocation());
        if (frozenBlock(clicked)) return true;
        BlockFace face = e.getBlockFace();
        return face != BlockFace.SELF && frozenBlock(clicked.getRelative(face));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLiquidFlow(BlockFromToEvent e) {
        if (!settings.barrierEnabled || !settings.watchLiquids || !frozen.hasAnyFrozenChunks()) return;
        Block from = e.getBlock(), to = e.getToBlock();
        int tcx = to.getX() >> 4, tcz = to.getZ() >> 4;
        if ((from.getX() >> 4) == tcx && (from.getZ() >> 4) == tcz) return;
        Material type = from.getType();
        if (type != Material.WATER && type != Material.LAVA) return;
        if (frozen.isFrozen(from.getWorld(), tcx, tcz)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent e) {
        if (!settings.itemRedirect || !frozen.hasAnyFrozenChunks()) return;
        Location l = e.getLocation();
        if (!frozen.isNearFrozen(l.getWorld(), cx(l), cz(l), ITEM_WATCH_RADIUS_CHUNKS)) return;
        startWatching(e.getEntity());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerDrop(PlayerDropItemEvent e) {
        if (!settings.itemRedirect || !frozen.hasAnyFrozenChunks()) return;
        Player p = e.getPlayer();
        if (frozenAt(p.getLocation())) {
            e.setCancelled(true);
            p.getScheduler().execute(plugin, p::updateInventory, null, 1L);
            return;
        }
        e.getItemDrop().getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, p.getUniqueId().toString());
    }

    // ------------------------------------------------------------------ per-player safety net

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        if (needsPlayerTask()) playerTasks.start(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent e) {
        if (!needsPlayerTask()) return;
        UUID id = e.getPlayer().getUniqueId();
        playerInFrozenCache.remove(id);
        lastCheckedChunk.remove(id);
        playerTasks.restart(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        playerTasks.stop(id);
        playerInFrozenCache.remove(id);
        lastCheckedChunk.remove(id);
        lastNotifyMs.remove(id);
        playerTeleportExempt.remove(id);
        teleportInFlight.remove(id);
    }

    private void tickPlayer(Player p, ScheduledTask st) {
        try {
            tickPlayer0(p, st);
        } catch (Throwable t) {
            /* Safety-net check: log the first failure, keep retrying on later ticks (unlike the
             * purely cosmetic region border, this must not silently stop protecting the player). */
            if (tickErrorLogged.compareAndSet(false, true)) {
                plugin.getLogger().log(Level.WARNING, "barrier: unexpected error in the frozen-chunk safety-net check", t);
            }
        }
    }

    private void tickPlayer0(Player p, ScheduledTask st) {
        if (!p.isOnline()) {
            playerTasks.finish(p.getUniqueId(), st);
            return;
        }
        if (!p.isValid()) return;
        UUID id = p.getUniqueId();
        if (!frozen.hasAnyFrozenChunks()) {
            playerInFrozenCache.put(id, Boolean.FALSE);
            lastCheckedChunk.remove(id);
            return;
        }
        Entity vehicle = p.getVehicle();
        Entity ref = vehicle != null ? vehicle : p;
        Location loc = ref.getLocation();
        World w = loc.getWorld();
        if (w == null) return;
        int hx = cx(loc), hz = cz(loc);
        UUID worldId = w.getUID();
        ChunkId last = lastCheckedChunk.get(id);
        boolean sameChunk = last != null && last.is(worldId, hx, hz);
        if (!sameChunk) lastCheckedChunk.put(id, new ChunkId(worldId, hx, hz));
        boolean nowInFrozen = frozen.isFrozen(w, hx, hz);
        playerInFrozenCache.put(id, nowInFrozen);
        boolean exempt = isExempt(p);
        if (nowInFrozen && last != null && !sameChunk && !exempt) {
            /* In a frozen chunk now, but the last known chunk was a different one - the border was
             * crossed by some means the real-time move-blocking didn't catch (piston push, water
             * current, ...). Correct it. If last == here they were already standing in this chunk
             * when it froze, which is deliberately left alone. */
            correctBackOut(p, vehicle, ref, loc);
            notifyBlocked(p);
            return;
        }
        if (settings.notifyWhenInFrozen && nowInFrozen && !exempt) {
            p.sendActionBar(lang.component("messages.frozen-actionbar", "&cThis chunk is frozen!"));
        }
        if (settings.particlesOnEntry > 0) spawnBorderParticles(p, vehicle == null ? loc : p.getLocation());
    }

    private void correctBackOut(Player p, Entity vehicle, Entity ref, Location loc) {
        UUID refId = ref.getUniqueId();
        if (teleportInFlight.contains(refId)) return;
        Location safe = SafeSpots.nearestUnfrozen(frozen, loc);
        if (safe == null) return;
        double awayX = safe.getX() - loc.getX(), awayZ = safe.getZ() - loc.getZ();
        if (awayX * awayX + awayZ * awayZ > 1e-6) {
            safe.setDirection(new Vector(awayX, 0, awayZ));
            safe.setPitch(loc.getPitch());
        } else {
            safe.setDirection(loc.getDirection());
        }
        teleportInFlight.add(refId);
        exemptOwnCorrection(ref);
        TeleportCompat.teleportKeepingPassengers(ref, safe).whenComplete((ok, err) -> {
            teleportInFlight.remove(refId);
            clearOwnCorrection(ref);
            if (!Boolean.TRUE.equals(ok)) return;
            p.getScheduler().execute(plugin, () -> p.setVelocity(new Vector()), null, 1L);
            if (vehicle != null) vehicle.getScheduler().execute(plugin, () -> vehicle.setVelocity(new Vector()), null, 1L);
        });
    }

    /** Red wall on every face of a frozen chunk within particles-on-entry blocks of the player.
     *  pLoc is the player's own location. */
    private void spawnBorderParticles(Player p, Location pLoc) {
        World w = pLoc.getWorld();
        if (w == null) return;
        int pcx = cx(pLoc), pcz = cz(pLoc);
        double px = pLoc.getX(), pz = pLoc.getZ(), py = pLoc.getY();
        double d = settings.particlesOnEntry;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int fx = pcx + dx, fz = pcz + dz;
                if (!frozen.isFrozen(w, fx, fz)) continue;
                double x0 = fx << 4, z0 = fz << 4;
                boolean eastFrozen = frozen.isFrozen(w, fx + 1, fz);
                boolean westFrozen = frozen.isFrozen(w, fx - 1, fz);
                boolean southFrozen = frozen.isFrozen(w, fx, fz + 1);
                boolean northFrozen = frozen.isFrozen(w, fx, fz - 1);
                // East face: outer border always visible; a shared internal border (east neighbour also
                // frozen) only shows to a player standing inside this chunk or that neighbour.
                boolean eastInsider = (pcx == fx && pcz == fz) || (pcx == fx + 1 && pcz == fz);
                if ((!eastFrozen || eastInsider) && Math.abs(px - (x0 + 16.0)) <= d && !(pz < z0 && northFrozen) && !(pz > z0 + 16 && southFrozen))
                    ParticleWalls.wallAtX(p, x0 + 16.0, z0, z0 + 16.0, pz, py, d, BORDER_DUST);
                // West face: the west neighbour (if also frozen) already owns this line via its east face.
                if (!westFrozen && Math.abs(px - x0) <= d && !(pz < z0 && northFrozen) && !(pz > z0 + 16 && southFrozen))
                    ParticleWalls.wallAtX(p, x0, z0, z0 + 16.0, pz, py, d, BORDER_DUST);
                // South face: same insider rule as east.
                boolean southInsider = (pcx == fx && pcz == fz) || (pcx == fx && pcz == fz + 1);
                if ((!southFrozen || southInsider) && Math.abs(pz - (z0 + 16.0)) <= d)
                    ParticleWalls.wallAtZ(p, z0 + 16.0, x0, x0 + 16.0, px, py, d, BORDER_DUST);
                // North face: owned by the north neighbour's south face when both are frozen.
                if (!northFrozen && Math.abs(pz - z0) <= d)
                    ParticleWalls.wallAtZ(p, z0, x0, x0 + 16.0, px, py, d, BORDER_DUST);
            }
        }
    }

    // ------------------------------------------------------------------ item watching

    private void startWatching(Item item) {
        if (!active || !item.isValid()) return;
        UUID id = item.getUniqueId();
        WatchState st = new WatchState(item.getLocation());
        if (watch.putIfAbsent(id, st) != null) return;
        ScheduledTask task = item.getScheduler().runAtFixedRate(plugin, scheduled -> tickWatch(item, st, scheduled),
                () -> watch.remove(id, st), ITEM_WATCH_PERIOD_TICKS, ITEM_WATCH_PERIOD_TICKS);
        if (task == null) watch.remove(id, st);
        else st.task = task;
    }

    private void stopWatching(Item item, WatchState st, ScheduledTask task) {
        cancelQuietly(task);
        watch.remove(item.getUniqueId(), st);
    }

    private void tickWatch(Item item, WatchState st, ScheduledTask task) {
        if (!active || !item.isValid()) {
            stopWatching(item, st, task);
            return;
        }
        Location now = item.getLocation();
        World w = now.getWorld();
        if (w == null) return;
        int icx = cx(now), icz = cz(now);
        if (!frozen.isFrozen(w, icx, icz)) {
            st.lastSafe = now;
            // Nothing frozen nearby any more, or the item has come to rest: no point in watching it.
            if (!frozen.isNearFrozen(w, icx, icz, ITEM_WATCH_RADIUS_CHUNKS)) {
                stopWatching(item, st, task);
                return;
            }
            if (item.isOnGround() && item.getVelocity().lengthSquared() < 1e-4) {
                if (++st.stillChecks >= ITEM_STILL_CHECKS_TO_STOP) stopWatching(item, st, task);
            } else {
                st.stillChecks = 0;
            }
            return;
        }
        if (item.getPickupDelay() == Integer.MAX_VALUE) { // display item of a shop/hologram plugin
            stopWatching(item, st, task);
            return;
        }
        Player owner = resolveOwner(item);
        Location exit = st.lastSafe;
        if (exit == null || exit.getWorld() == null || frozenAt(exit)) exit = SafeSpots.nearestUnfrozen(frozen, now);
        if (owner == null && exit == null) return; // no safe destination yet; keep watching, retry next tick
        item.setPickupDelay(Integer.MAX_VALUE);
        ItemStack stack = item.getItemStack().clone();
        item.remove();
        stopWatching(item, st, task);
        if (owner != null) returnItemToPlayer(owner, stack, exit != null ? exit : now);
        else dropAt(exit.clone(), stack);
    }

    private Player resolveOwner(Item item) {
        String ownerStr = item.getPersistentDataContainer().get(ownerKey, PersistentDataType.STRING);
        if (ownerStr == null) return null;
        try {
            Player candidate = Bukkit.getPlayer(UUID.fromString(ownerStr));
            return candidate != null && candidate.isOnline() ? candidate : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static void cancelQuietly(ScheduledTask t) {
        try { t.cancel(); } catch (Throwable ignored) {}
    }

    private static final class WatchState {
        volatile Location lastSafe;
        volatile ScheduledTask task;
        int stillChecks; // only touched from the item's own scheduler

        WatchState(Location lastSafe) { this.lastSafe = lastSafe; }
    }
}
