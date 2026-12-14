package com.heonezen.chunkfreezer.listener;

import com.heonezen.chunkfreezer.config.Lang;
import com.heonezen.chunkfreezer.config.Settings;
import com.heonezen.chunkfreezer.freeze.ChunkId;
import com.heonezen.chunkfreezer.freeze.FrozenChunkManager;
import com.heonezen.chunkfreezer.util.EntityTypeResolver;
import com.heonezen.chunkfreezer.util.SafeSpots;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Firework;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.block.BlockSpreadEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.ExplosionPrimeEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Everything that is refused or redirected inside a frozen chunk: spawns, drops, explosions,
 *  fire, redstone, buckets, beds, respawns. Every handler first asks the (allocation-free)
 *  "is anything frozen at all" question, so with no frozen chunk they cost next to nothing. */
public final class ProtectionListener implements Listener {

    private static final int   BFS_LIMIT = 256;
    private static final int[] DIR_X     = {1, -1, 0, 0};
    private static final int[] DIR_Z     = {0, 0, 1, -1};

    private final Plugin plugin;
    private final Settings settings;
    private final FrozenChunkManager manager;
    private final Lang lang;

    public ProtectionListener(Plugin plugin, Settings settings, FrozenChunkManager manager, Lang lang) {
        this.plugin = plugin;
        this.settings = settings;
        this.manager = manager;
        this.lang = lang;
    }

    private boolean frozen(Location l) {
        return l != null && manager.isFrozen(l.getWorld(), l.getBlockX() >> 4, l.getBlockZ() >> 4);
    }

    private boolean frozen(Block b) {
        return b != null && manager.isFrozen(b.getWorld(), b.getX() >> 4, b.getZ() >> 4);
    }

    // ------------------------------------------------------------------ exit search

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : Math.min(v, hi);
    }

    /** Point one block inside chunk (tx, tz), on the face it shares with chunk (fx, fz), as close
     *  to o as that face allows. */
    private static DropPoint borderPt(Location o, int fx, int fz, int tx, int tz) {
        int minX = tx << 4, minZ = tz << 4;
        if (tx == fx + 1) return new DropPoint(minX + 1.0, clamp(o.getZ(), minZ + 1.0, minZ + 15.0));
        if (tx == fx - 1) return new DropPoint(minX + 15.0, clamp(o.getZ(), minZ + 1.0, minZ + 15.0));
        if (tz == fz + 1) return new DropPoint(clamp(o.getX(), minX + 1.0, minX + 15.0), minZ + 1.0);
        return new DropPoint(clamp(o.getX(), minX + 1.0, minX + 15.0), minZ + 15.0);
    }

    /** First non-solid block at or above (preferred) or below startY. Must run on the thread that
     *  owns (bx, bz). */
    private static double safeY(World w, int bx, int bz, double startY) {
        int top = w.getMaxHeight() - 1, bottom = w.getMinHeight() + 1;
        int y = Math.max(bottom, Math.min(top, (int) startY));
        for (int d = 0; d <= 16 && y + d <= top; d++) {
            if (!w.getBlockAt(bx, y + d, bz).getType().isSolid()) return y + d + 0.05;
        }
        for (int d = 1; d <= 16 && y - d >= bottom; d++) {
            if (!w.getBlockAt(bx, y - d, bz).getType().isSolid()) return y - d + 0.05;
        }
        return y + 0.05;
    }

    /** Nearest unfrozen chunk reachable from the frozen chunk (sx, sz) through frozen chunks
     *  (breadth-first, so it works for whole clusters of frozen chunks), or null. */
    private Exit findExit(World w, int sx, int sz, Location origin) {
        if (w == null || !manager.isFrozen(w, sx, sz)) return null;
        ArrayDeque<Node> q = new ArrayDeque<>();
        Set<Long> visited = new HashSet<>();
        q.add(new Node(sx, sz, 0));
        visited.add(ChunkId.pack(sx, sz));
        Exit best = null;
        int bestDist = Integer.MAX_VALUE;
        double bestSq = Double.MAX_VALUE;
        int iters = 0;
        while (!q.isEmpty() && iters++ < BFS_LIMIT) {
            Node cur = q.poll();
            if (cur.dist() > bestDist) break;
            for (int i = 0; i < 4; i++) {
                int nx = cur.x() + DIR_X[i], nz = cur.z() + DIR_Z[i];
                if (!manager.isFrozen(w, nx, nz)) {
                    int d = cur.dist() + 1;
                    if (d > bestDist) continue;
                    DropPoint p = borderPt(origin, cur.x(), cur.z(), nx, nz);
                    double ddx = p.x() - origin.getX(), ddz = p.z() - origin.getZ();
                    double sq = ddx * ddx + ddz * ddz;
                    if (d < bestDist || sq < bestSq) {
                        bestDist = d;
                        bestSq = sq;
                        best = new Exit(cur.x(), cur.z(), nx, nz);
                    }
                } else if (cur.dist() + 1 < bestDist && visited.add(ChunkId.pack(nx, nz))) {
                    q.add(new Node(nx, nz, cur.dist() + 1));
                }
            }
        }
        return best;
    }

    private static int blockOf(double coord) { return (int) Math.floor(coord); }

    // ------------------------------------------------------------------ entities

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent e) {
        if (!manager.hasAnyFrozenChunks()) return;
        Entity c = e.getRightClicked();
        if (c instanceof Player || settings.isIgnored(c.getType())) return;
        if (frozen(c.getLocation())) e.setCancelled(true);
    }

    /** Mob drops and XP are moved out of the frozen chunk instead of piling up inside it. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDeath(EntityDeathEvent e) {
        if (!manager.hasAnyFrozenChunks() || e.getEntity() instanceof Player) return;
        Location loc = e.getEntity().getLocation();
        if (!frozen(loc)) return;
        World w = loc.getWorld();
        Exit exit = findExit(w, loc.getBlockX() >> 4, loc.getBlockZ() >> 4, loc);
        if (exit == null) return;
        List<ItemStack> drops = new ArrayList<>(e.getDrops());
        final int exp = Math.max(0, e.getDroppedExp());
        if (drops.isEmpty() && exp == 0) return;
        e.getDrops().clear();
        e.setDroppedExp(0);
        DropPoint pt = borderPt(loc, exit.fx(), exit.fz(), exit.tx(), exit.tz());
        Bukkit.getRegionScheduler().execute(plugin, w, exit.tx(), exit.tz(), () -> {
            Location dl = new Location(w, pt.x(), safeY(w, blockOf(pt.x()), blockOf(pt.z()), loc.getY()), pt.z());
            for (ItemStack is : drops) if (is != null && !is.getType().isAir()) w.dropItem(dl, is);
            if (exp > 0) w.spawn(dl, ExperienceOrb.class, orb -> orb.setExperience(exp));
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntitySpawn(EntitySpawnEvent e) {
        if (!manager.hasAnyFrozenChunks()) return;
        Entity ent = e.getEntity();
        if (ent instanceof Player || ent instanceof Item) return;
        EntityType type = ent.getType();
        if (settings.isIgnored(type) || settings.isFrozenChunkIgnored(type)) return;
        if (!frozen(e.getLocation())) return;
        /* Firework implements Bukkit's Projectile interface (it can be shot from a crossbow), but
         * watch-projectiles is about arrows/tridents/snowballs getting stuck and cleaned up later -
         * whether a firework may be launched inside a frozen chunk at all is a different question,
         * and the answer is no unless FIREWORK_ROCKET is whitelisted. */
        if (settings.watchProjectilesEnabled && ent instanceof Projectile && !(ent instanceof Firework)) return;
        e.setCancelled(true);
    }

    /** Blocks emptying a bucket into a frozen chunk. Second line of defence behind the pre-emptive
     *  PlayerInteractEvent block in BarrierListener - and the only one that works on versions where
     *  no interact event is fired for a bucket use. Since 1.21.9 mob buckets are emptied exactly
     *  like water buckets (the mob is released only once the water was placed), so cancelling this
     *  event stops both.
     *
     *  <p>A liquid bucket has no entity type and is always blocked. A mob bucket resolves to the mob
     *  it releases (COD_BUCKET -> COD) and honours frozen-chunk.ignore-entity-types exactly like
     *  onEntitySpawn does. chunkfreezer.bypass exempts the movement barrier, not this. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent e) {
        if (!manager.hasAnyFrozenChunks()) return;
        // Null when the event was built with the deprecated constructor that passes no block.
        Block target = e.getBlock();
        if (!frozen(target)) return;
        EntityType resulting = EntityTypeResolver.placedType(e.getBucket());
        if (resulting != null && (settings.isIgnored(resulting) || settings.isFrozenChunkIgnored(resulting))) return;
        e.setCancelled(true);
    }

    /** A player may not fall asleep inside a frozen chunk: a sleeping player counts as "somebody is
     *  around", so camping a frozen chunk in bed would keep instant-despawn from ever cleaning it
     *  up, and the player would end up standing inside it afterwards. The server moves the player
     *  into the bed without a teleport event, so the bed entry itself has to be refused. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBedEnter(PlayerBedEnterEvent e) {
        if (!manager.hasAnyFrozenChunks() || !frozen(e.getBed())) return;
        Player p = e.getPlayer();
        if (p.hasPermission("chunkfreezer.bypass")) return;
        e.setCancelled(true);
        p.sendMessage(lang.prefixed("messages.frozen-bed", "&cYou can't sleep in a frozen chunk."));
    }

    /** A player must not respawn inside a frozen chunk (their bed may have been set before it
     *  froze, and the respawn itself fires no teleport event). The respawn point moves to the
     *  closest spot outside the frozen area - at a height where the player fits, when the blocks
     *  there can be read from this thread - or to the world spawn if there is no such spot. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onRespawn(PlayerRespawnEvent e) {
        if (!manager.hasAnyFrozenChunks()) return;
        Location respawn = e.getRespawnLocation();
        if (!frozen(respawn)) return;
        World w = respawn.getWorld();
        Exit exit = findExit(w, respawn.getBlockX() >> 4, respawn.getBlockZ() >> 4, respawn);
        if (exit == null) {
            e.setRespawnLocation(w.getSpawnLocation());
            return;
        }
        DropPoint pt = borderPt(respawn, exit.fx(), exit.fz(), exit.tx(), exit.tz());
        Location out = new Location(w, pt.x(), respawn.getY(), pt.z(), respawn.getYaw(), respawn.getPitch());
        SafeSpots.adjustToStandable(out);
        e.setRespawnLocation(out);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent e) {
        if (!settings.itemRedirect || !manager.hasAnyFrozenChunks()) return;
        Location loc = e.getLocation();
        if (!frozen(loc)) return;
        World w = loc.getWorld();
        Exit exit = findExit(w, loc.getBlockX() >> 4, loc.getBlockZ() >> 4, loc);
        if (exit == null) return;
        ItemStack stack = e.getEntity().getItemStack();
        if (stack.getType().isAir()) return;
        DropPoint pt = borderPt(loc, exit.fx(), exit.fz(), exit.tx(), exit.tz());
        ItemStack toDrop = stack.clone();
        e.setCancelled(true);
        Bukkit.getRegionScheduler().execute(plugin, w, exit.tx(), exit.tz(),
                () -> w.dropItem(new Location(w, pt.x(), safeY(w, blockOf(pt.x()), blockOf(pt.z()), loc.getY()), pt.z()), toDrop));
    }

    // ------------------------------------------------------------------ redstone

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onRedstone(BlockRedstoneEvent e) {
        boolean anyFrozen = manager.hasAnyFrozenChunks();
        boolean anyMuted = settings.redstoneProtectionEnabled && manager.hasAnyRedstoneMutes();
        if (!anyFrozen && !anyMuted) return;
        Block b = e.getBlock();
        World w = b.getWorld();
        int cx = b.getX() >> 4, cz = b.getZ() >> 4;
        boolean isFrozen = anyFrozen && manager.isFrozen(w, cx, cz);
        boolean muted = anyMuted && manager.isRedstoneMuted(w, cx, cz);
        if (!isFrozen && muted && settings.redstoneUnmuteOnBorderPower && isBorder(b.getX(), b.getZ())
                && e.getOldCurrent() == 0 && e.getNewCurrent() > 0 && isSignal(b.getType())) {
            manager.unmuteRedstone(w, cx, cz);
            return;
        }
        if (isFrozen || muted) e.setNewCurrent(0);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerInteractUnmute(PlayerInteractEvent e) {
        if (!settings.redstoneProtectionEnabled || !settings.redstoneUnmuteOnPlayerInteract || !manager.hasAnyRedstoneMutes()) return;
        Block b = e.getClickedBlock();
        if (b == null || !isTrigger(b.getType())) return;
        World w = b.getWorld();
        int cx = b.getX() >> 4, cz = b.getZ() >> 4;
        if (manager.isRedstoneMuted(w, cx, cz)) manager.unmuteRedstone(w, cx, cz);
    }

    private static boolean isTrigger(Material m) {
        return m == Material.LEVER || Tag.BUTTONS.isTagged(m) || Tag.PRESSURE_PLATES.isTagged(m);
    }

    private static boolean isSignal(Material m) {
        return m == Material.REDSTONE_WIRE || m == Material.REPEATER || m == Material.COMPARATOR
                || m == Material.REDSTONE_TORCH || m == Material.REDSTONE_WALL_TORCH;
    }

    private static boolean isBorder(int x, int z) {
        int rx = x & 15, rz = z & 15;
        return rx == 0 || rx == 15 || rz == 0 || rz == 15;
    }

    // ------------------------------------------------------------------ explosions / fire

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onExplosionPrime(ExplosionPrimeEvent e) {
        if (!manager.hasAnyFrozenChunks()) return;
        if (settings.allowCreeperExplosions && e.getEntity() instanceof Creeper) return;
        if (frozen(e.getEntity().getLocation())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        if (!manager.hasAnyFrozenChunks()) return;
        if (settings.allowCreeperExplosions && e.getEntity() instanceof Creeper) return;
        if (frozen(e.getLocation())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        if (manager.hasAnyFrozenChunks() && frozen(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onIgnite(BlockIgniteEvent e) {
        if (!manager.hasAnyFrozenChunks() || settings.isFrozenChunkBlockIgnored(Material.FIRE)) return;
        if (frozen(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent e) {
        if (!manager.hasAnyFrozenChunks() || settings.isFrozenChunkBlockIgnored(Material.FIRE)) return;
        if (frozen(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSpread(BlockSpreadEvent e) {
        if (!manager.hasAnyFrozenChunks()) return;
        Block source = e.getSource();
        if (!frozen(e.getBlock()) && !frozen(source)) return;
        if (source != null && settings.isFrozenChunkBlockIgnored(source.getType())) return;
        e.setCancelled(true);
    }

    private record Node(int x, int z, int dist) {}
    private record Exit(int fx, int fz, int tx, int tz) {}
    private record DropPoint(double x, double z) {}
}
