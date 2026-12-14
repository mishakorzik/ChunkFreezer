package com.heonezen.chunkfreezer.command;

import com.heonezen.chunkfreezer.ChunkFreezerPlugin;
import com.heonezen.chunkfreezer.config.Lang;
import com.heonezen.chunkfreezer.freeze.FrozenChunkManager;
import com.heonezen.chunkfreezer.listener.BarrierListener;
import com.heonezen.chunkfreezer.monitor.ChunkMonitor;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** /chunk list|go|despawn|reload. The executor and tab completer are only registered once the
 *  plugin is fully enabled, and a reload swaps the components below in place, so they are never
 *  null while a command runs. */
public final class ChunkCommand implements TabExecutor {

    private static final String ADMIN_PERMISSION = "chunkfreezer.admin";
    private static final List<String> SUBCOMMANDS = List.of("list", "reload", "go", "despawn");
    private static final List<String> HELP_LINES_FALLBACK = List.of(
            "&e /chunk list&7 - Show frozen chunks",
            "&e /chunk go <world> <x> <z>&7 - Teleport to a chunk",
            "&e /chunk despawn <world> <x> <z>&7 - Instantly despawn entities in that chunk (skips instant-despawn.ignore-entity-types)",
            "&e /chunk reload&7 - Reload configuration");

    private final ChunkFreezerPlugin plugin;
    private volatile FrozenChunkManager manager;
    private volatile BarrierListener barrierListener;
    private volatile ChunkMonitor chunkMonitor;
    private volatile Lang lang;

    public ChunkCommand(ChunkFreezerPlugin plugin) {
        this.plugin = plugin;
    }

    /** Called on enable and after every /chunk reload. */
    public void update(FrozenChunkManager manager, Lang lang, ChunkMonitor chunkMonitor, BarrierListener barrierListener) {
        this.manager = manager;
        this.lang = lang;
        this.chunkMonitor = chunkMonitor;
        this.barrierListener = barrierListener;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            sender.sendMessage(lang.prefixed("commands.no-permission", "&cYou do not have permission to use this command."));
            return true;
        }
        if (args.length == 0) {
            sendHelp(sender);
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "list" -> handleList(sender);
            case "reload" -> handleReload(sender);
            case "go" -> handleGo(sender, args);
            case "despawn" -> handleDespawn(sender, args);
            default -> sendHelp(sender);
        }
        return true;
    }

    private void handleList(CommandSender sender) {
        Lang l = lang;
        List<FrozenChunkManager.FrozenInfo> chunks = manager.getFrozenChunks();
        if (chunks.isEmpty()) {
            sender.sendMessage(l.prefixed("commands.list.empty", "&aNo frozen chunks."));
            return;
        }
        sender.sendMessage(l.prefixed("commands.list.header", "&6&lFrozen Chunks (%count%):", "count", chunks.size()));
        Component hover = l.component("commands.list.entry-hover", "&7Click to teleport");
        for (FrozenChunkManager.FrozenInfo info : chunks) {
            World world = Bukkit.getWorld(info.worldId());
            String wName = world != null ? world.getName() : info.worldId().toString();
            int bx = (info.cx() << 4) + 8, bz = (info.cz() << 4) + 8;
            String causeStr = info.cause() == FrozenChunkManager.FreezeCause.REDSTONE
                    ? l.get("commands.list.cause-redstone", "redstone loop")
                    : l.get("commands.list.cause-entity", "entity=%count%", "count", info.entityCount());
            sender.sendMessage(l.component("commands.list.entry", "&8 В» &f%world% &exyz(%x%, ~, %z%)&c (%cause%)",
                            "world", wName, "x", bx, "z", bz, "cause", causeStr)
                    .clickEvent(ClickEvent.runCommand("/chunk go " + wName + " " + bx + " " + bz))
                    .hoverEvent(HoverEvent.showText(hover)));
        }
    }

    private void handleReload(CommandSender sender) {
        plugin.reloadPlugin();
        sender.sendMessage(lang.prefixed("commands.reload.success", "&aChunkFreezer configuration reloaded."));
    }

    private void handleGo(CommandSender sender, String[] args) {
        Lang l = lang;
        if (!(sender instanceof Player p)) {
            sender.sendMessage(l.prefixed("commands.go.players-only", "&cOnly players can use this command."));
            return;
        }
        World world = parseWorld(sender, "go", args);
        if (world == null) return;
        int[] xz = parseXZ(sender, "go", args);
        if (xz == null) return;
        final int fx = xz[0], fz = xz[1];
        final int cx = fx >> 4, cz = fz >> 4;
        final float yaw = p.getLocation().getYaw();
        /* Load the chunk, compute a safe Y on the thread that owns the target chunk (on Folia only
         * that thread may read its blocks), then teleport from the player's own thread. */
        world.getChunkAtAsync(cx, cz).whenComplete((chunk, err) -> {
            if (err != null || chunk == null) {
                p.sendMessage(l.prefixed("commands.go.failed", "&cCould not load that chunk."));
                return;
            }
            Bukkit.getRegionScheduler().execute(plugin, world, cx, cz, () -> {
                Location dest = new Location(world, fx + 0.5, safeTeleportY(world, fx, fz), fz + 0.5, yaw, 0f);
                p.getScheduler().execute(plugin, () -> {
                    BarrierListener bl = barrierListener;
                    bl.allowNextTeleport(p.getUniqueId());
                    p.teleportAsync(dest).whenComplete((ok, tpErr) -> bl.revokeTeleportExemption(p.getUniqueId()));
                }, null, 1L);
            });
        });
    }

    /** Standing height at (x, z). In worlds with a ceiling (the Nether) the highest block is the
     *  bedrock roof, so there the column is searched top-down for a floor with two free blocks
     *  above it instead of putting the admin on the roof. */
    private static double safeTeleportY(World world, int x, int z) {
        if (world.hasCeiling()) {
            int top = Math.min(world.getMaxHeight() - 2, world.getLogicalHeight() + world.getMinHeight() - 2);
            for (int y = top; y > world.getMinHeight(); y--) {
                if (world.getBlockAt(x, y - 1, z).getType().isSolid()
                        && world.getBlockAt(x, y, z).isPassable()
                        && world.getBlockAt(x, y + 1, z).isPassable()) return y;
            }
        }
        return world.getHighestBlockYAt(x, z) + 1.0;
    }

    private void handleDespawn(CommandSender sender, String[] args) {
        Lang l = lang;
        World world = parseWorld(sender, "despawn", args);
        if (world == null) return;
        int[] xz = parseXZ(sender, "despawn", args);
        if (xz == null) return;
        final int cx = xz[0] >> 4, cz = xz[1] >> 4;
        final ChunkMonitor cm = chunkMonitor;
        Component notLoaded = l.prefixed("commands.despawn.chunk-not-loaded", "&cChunk %x%, %z% in %world% isn't loaded.",
                "x", cx, "z", cz, "world", world.getName());
        /* Checked up front: on Folia a region task for an unloaded chunk may not run until (or
         * unless) the chunk is loaded again, so the command would otherwise never answer. */
        if (!world.isChunkLoaded(cx, cz)) {
            sender.sendMessage(notLoaded);
            return;
        }
        Runnable despawn = () -> {
            if (!world.isChunkLoaded(cx, cz)) {
                sender.sendMessage(notLoaded);
                return;
            }
            int removed = cm.instantDespawnChunk(world, cx, cz);
            String entityWord = removed == 1
                    ? l.get("commands.despawn.entity-singular", "entity")
                    : l.get("commands.despawn.entity-plural", "entities");
            sender.sendMessage(l.prefixed("commands.despawn.success",
                    "&aInstantly despawned %removed% %entity% in chunk %x%, %z% (%world%), skipping anything listed under instant-despawn.ignore-entity-types.",
                    "removed", removed, "entity", entityWord, "x", cx, "z", cz, "world", world.getName()));
        };
        /* Run right away when this thread may touch the chunk (always on Paper): the reply then
         * reaches senders that only collect output while the command runs, such as RCON. On Folia
         * the chunk's own region thread does it. */
        if (Bukkit.isOwnedByCurrentRegion(world, cx, cz)) despawn.run();
        else Bukkit.getRegionScheduler().execute(plugin, world, cx, cz, despawn);
    }

    /** cmdKey is "go" or "despawn" - picks which commands.<cmdKey> section of language.yml
     *  supplies the usage/world-not-found text. */
    private World parseWorld(CommandSender sender, String cmdKey, String[] args) {
        if (args.length < 4) {
            sender.sendMessage(lang.prefixed("commands." + cmdKey + ".usage", "&cUsage: /chunk " + cmdKey + " <world> <x> <z>"));
            return null;
        }
        World world = Bukkit.getWorld(args[1]);
        if (world == null) {
            sender.sendMessage(lang.prefixed("commands." + cmdKey + ".world-not-found", "&cWorld '%world%' not found.", "world", args[1]));
        }
        return world;
    }

    private int[] parseXZ(CommandSender sender, String cmdKey, String[] args) {
        try {
            return new int[]{Integer.parseInt(args[2]), Integer.parseInt(args[3])};
        } catch (NumberFormatException ex) {
            sender.sendMessage(lang.prefixed("commands." + cmdKey + ".invalid-coordinates", "&cInvalid coordinates."));
            return null;
        }
    }

    private void sendHelp(CommandSender sender) {
        Lang l = lang;
        sender.sendMessage(l.prefixed("commands.help.header", "&6&lChunkFreezer Commands:"));
        for (Component line : l.lines("commands.help.lines", HELP_LINES_FALLBACK)) sender.sendMessage(line);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION) || args.length == 0) return Collections.emptyList();
        if (args.length == 1) return filterStartsWith(SUBCOMMANDS, args[0]);
        if (!args[0].equalsIgnoreCase("go") && !args[0].equalsIgnoreCase("despawn")) return Collections.emptyList();
        if (args.length == 2) {
            List<String> worlds = new ArrayList<>();
            for (World w : Bukkit.getWorlds()) worlds.add(w.getName());
            return filterStartsWith(worlds, args[1]);
        }
        if (args.length > 4) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (FrozenChunkManager.FrozenInfo info : manager.getFrozenChunks()) {
            World w = Bukkit.getWorld(info.worldId());
            if (w == null || !w.getName().equalsIgnoreCase(args[1])) continue;
            String x = String.valueOf((info.cx() << 4) + 8);
            if (args.length == 3) out.add(x);
            else if (x.equals(args[2])) out.add(String.valueOf((info.cz() << 4) + 8));
        }
        return filterStartsWith(out, args[args.length - 1]);
    }

    private static List<String> filterStartsWith(List<String> options, String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        for (String o : options) if (o.toLowerCase(Locale.ROOT).startsWith(lower)) result.add(o);
        return result;
    }
}
