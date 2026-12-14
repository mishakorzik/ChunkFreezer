package com.heonezen.chunkfreezer.util;

import io.papermc.paper.entity.TeleportFlag;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Teleport-related API that differs between the supported server versions (1.21.x and 26.x),
 *  resolved once by name so the plugin never links against a constant that a given server no
 *  longer (or not yet) has:
 *  <ul>
 *    <li>chorus fruit is reported as {@code CHORUS_FRUIT} up to 1.21.1 and as
 *        {@code CONSUMABLE_EFFECT} since 1.21.2; on 26.x {@code CHORUS_FRUIT} is only a deprecated
 *        alias field, no longer an enum constant, so {@code valueOf("CHORUS_FRUIT")} fails;</li>
 *    <li>{@code TeleportFlag.EntityState.RETAIN_PASSENGERS} is needed to move a vehicle with its
 *        riders before 1.21.10, is the default behaviour since then and is marked for removal.</li>
 *  </ul> */
public final class TeleportCompat {

    private TeleportCompat() {}

    /** Causes that mean "random teleport from eating something" (chorus fruit and friends). */
    private static final Set<TeleportCause> RANDOM_CONSUME_CAUSES = causes("CONSUMABLE_EFFECT", "CHORUS_FRUIT");

    /** Flags that keep a vehicle's passengers on board during a plugin teleport - empty on
     *  servers where that is already the default (or the flag is gone). */
    private static final TeleportFlag[] KEEP_PASSENGERS = resolveKeepPassengers();

    private static Set<TeleportCause> causes(String... names) {
        EnumSet<TeleportCause> set = EnumSet.noneOf(TeleportCause.class);
        for (String n : names) {
            TeleportCause c = byExactName(n);
            if (c != null) set.add(c);
        }
        return Collections.unmodifiableSet(set);
    }

    private static TeleportCause byExactName(String name) {
        try {
            return TeleportCause.valueOf(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static TeleportFlag[] resolveKeepPassengers() {
        try {
            Class<?> c = Class.forName("io.papermc.paper.entity.TeleportFlag$EntityState");
            Object[] constants = c.getEnumConstants();
            if (constants != null) {
                for (Object o : constants) {
                    if (o instanceof TeleportFlag f && "RETAIN_PASSENGERS".equals(((Enum<?>) o).name())) return new TeleportFlag[]{f};
                }
            }
        } catch (Throwable ignored) {
            // removed from the API - keeping passengers is the default there
        }
        return new TeleportFlag[0];
    }

    /** Whether this teleport is a chorus-fruit style random teleport. */
    public static boolean isRandomConsumeTeleport(TeleportCause cause) {
        return RANDOM_CONSUME_CAUSES.contains(cause);
    }

    /** Resolves a cause name from config.yml, accepting the old and new chorus fruit names on
     *  every version. Null if this server has no such cause. */
    public static TeleportCause parseCause(String raw) {
        String name = raw.trim().toUpperCase(Locale.ROOT);
        TeleportCause c = byExactName(name);
        if (c != null) return c;
        if ((name.equals("CHORUS_FRUIT") || name.equals("CONSUMABLE_EFFECT")) && !RANDOM_CONSUME_CAUSES.isEmpty()) {
            return RANDOM_CONSUME_CAUSES.iterator().next();
        }
        return null;
    }

    /** Plugin-cause teleport that also moves an entity carrying passengers (a plain teleport
     *  refuses that on servers before 1.21.10, which left ridden minecarts/boats stuck). */
    public static CompletableFuture<Boolean> teleportKeepingPassengers(Entity entity, Location to) {
        return entity.teleportAsync(to, TeleportCause.PLUGIN, KEEP_PASSENGERS);
    }
}
