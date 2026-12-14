package com.heonezen.chunkfreezer.util;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** Chunk-frozen alerts: console plus every player with chunkfreezer.notify. */
public final class Broadcast {

    public static final String NOTIFY_PERMISSION = "chunkfreezer.notify";

    private Broadcast() {}

    /** Safe to call from any thread: the sending itself happens on the global region thread. */
    public static void toNotified(Plugin plugin, Component msg) {
        Bukkit.getGlobalRegionScheduler().execute(plugin, () -> {
            Bukkit.getConsoleSender().sendMessage(msg);
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.hasPermission(NOTIFY_PERMISSION)) p.sendMessage(msg);
            }
        });
    }
}
