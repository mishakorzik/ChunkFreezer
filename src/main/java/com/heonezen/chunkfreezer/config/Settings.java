package com.heonezen.chunkfreezer.config;

import com.heonezen.chunkfreezer.util.TeleportCompat;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

/** Immutable snapshot of config.yml. A new instance is built on every /chunk reload. */
public final class Settings {

    public final boolean entitiesProtectionEnabled;
    public final long checkPeriodTicks;
    public final int freezeThreshold;
    public final int unfreezeThreshold;
    public final int entitiesGraceSeconds;
    public final boolean broadcast;
    public final Set<EntityType> ignoredEntityTypes;

    public final boolean barrierEnabled;
    public final boolean watchProjectilesEnabled;
    public final boolean watchItemsEnabled;
    public final boolean returnPlayerDroppedItem;
    /** barrier.enabled && watch-items.enabled && return-player-dropped-item, precomputed. */
    public final boolean itemRedirect;
    public final boolean notifyWhenInFrozen;
    public final boolean watchLiquids;
    public final boolean watchPlayersEnabled;
    public final double  playerBounceMultiplier;
    public final double  damageOnEntry;
    public final int     particlesOnEntry;
    public final boolean watchEntitiesEnabled;
    public final double  entityBounceMultiplier;

    public final boolean overloadPurgeEnabled;
    public final Set<EntityType> overloadPurgeEntityTypes;

    public final boolean redstoneProtectionEnabled;
    public final int redstoneWindowTicks;
    public final int redstoneMaxEventsPerWindow;
    public final int redstoneRequiredWindows;
    public final int redstoneMinDistinctBlocks;
    public final int redstoneGraceSeconds;
    public final int redstoneFreezeSeconds;
    public final boolean redstoneMuteAfterFreeze;
    public final int redstoneMuteMaxSeconds;
    public final boolean redstoneUnmuteOnPlayerInteract;
    public final boolean redstoneUnmuteOnBorderPower;

    public final int destroyThreshold;
    public final boolean allowCreeperExplosions;

    public final boolean instantDespawnEnabled;
    public final int instantDespawnRadius;
    public final boolean instantDespawnNamedEntity;
    public final Set<EntityType> instantDespawnIgnoreTypes;

    public final Set<EntityType> frozenChunkIgnoredEntityTypes;
    public final Set<Material> frozenChunkIgnoredBlockTypes;
    public final boolean frozenChunkRemoveNewArrivals;

    // Advanced zone: see the "advanced" section in config.yml for warnings before touching these.
    public final Set<Material> extraEntityPlacingItems;
    public final Set<PlayerTeleportEvent.TeleportCause> blockedTeleportCauses;

    public final boolean regionBorderParticlesEnabled;
    public final double  regionBorderParticleDistance;
    public final boolean regionBorderRequirePermission;

    /** @param logger receives one warning per list that contains names this server doesn't know;
     *                may be null (tests). */
    public Settings(ConfigurationSection cfg, Logger logger) {
        this.entitiesProtectionEnabled = cfg.getBoolean("entities-protection.enabled", true);
        this.checkPeriodTicks = Math.max(1L, Math.min(100L, cfg.getLong("entities-protection.check-period-ticks", 40L)));

        int unfreeze = Math.max(0, cfg.getInt("entities-protection.unfreeze-threshold", 50));
        int freeze   = Math.max(1, cfg.getInt("entities-protection.freeze-threshold", 100));
        if (freeze <= unfreeze) freeze = unfreeze + 1;
        this.unfreezeThreshold = unfreeze;
        this.freezeThreshold = freeze;
        this.entitiesGraceSeconds = clampInt(cfg.getInt("entities-protection.grace-seconds", 3), 0, 60);
        this.destroyThreshold = Math.max(0, cfg.getInt("entities-protection.destroy-threshold", 300));
        this.allowCreeperExplosions = cfg.getBoolean("entities-protection.allow-creeper-explosions", true);
        this.broadcast = cfg.getBoolean("broadcast", true);

        List<String> ignoredRaw = cfg.getStringList("entities-protection.ignore-entity-types");
        if (ignoredRaw.isEmpty()) ignoredRaw = cfg.getStringList("ignore-entity-types"); // pre-1.0 location
        this.ignoredEntityTypes = parseEnums(EntityType.class, ignoredRaw, "entity type", logger);

        this.barrierEnabled                 = cfg.getBoolean("barrier.enabled", true);
        this.watchProjectilesEnabled        = cfg.getBoolean("barrier.watch-projectiles.enabled", true);
        this.watchItemsEnabled              = cfg.getBoolean("barrier.watch-items.enabled", true);
        this.returnPlayerDroppedItem        = cfg.getBoolean("barrier.watch-items.return-player-dropped-item", true);
        this.itemRedirect                   = barrierEnabled && watchItemsEnabled && returnPlayerDroppedItem;
        this.notifyWhenInFrozen             = cfg.getBoolean("barrier.watch-players.notify-when-in-frozen", true);
        this.watchLiquids                   = cfg.getBoolean("barrier.watch-liquids.enabled", true);
        this.watchPlayersEnabled            = cfg.getBoolean("barrier.watch-players.enabled", false);
        this.playerBounceMultiplier         = clamp(cfg.getDouble("barrier.watch-players.bounce-multiplier", 0.75), 0.05, 1.25);
        this.damageOnEntry                  = clamp(cfg.getDouble("barrier.watch-players.damage-on-entry", 1.0), 0.0, 20.0);
        int rawParticles                    = cfg.getInt("barrier.watch-players.particles-on-entry", 4);
        this.particlesOnEntry               = rawParticles <= 0 ? 0 : clampInt(rawParticles, 2, 16);
        this.watchEntitiesEnabled           = cfg.getBoolean("barrier.watch-entities.enabled", true);
        this.entityBounceMultiplier         = clamp(cfg.getDouble("barrier.watch-entities.bounce-multiplier", 0.75), 0.05, 1.25);

        this.overloadPurgeEnabled           = cfg.getBoolean("overload-purge.enabled", true);
        this.overloadPurgeEntityTypes       = parseEnums(EntityType.class, cfg.getStringList("overload-purge.entity-types"), "entity type", logger);

        this.redstoneProtectionEnabled      = cfg.getBoolean("redstone-protection.enabled", true);
        this.redstoneWindowTicks            = clampInt(cfg.getInt("redstone-protection.window-ticks", 20), 1, 200);
        this.redstoneMaxEventsPerWindow     = Math.max(1, cfg.getInt("redstone-protection.max-events-per-window", 350));
        this.redstoneRequiredWindows        = clampInt(cfg.getInt("redstone-protection.required-windows", 4), 1, 60);
        this.redstoneMinDistinctBlocks      = clampInt(cfg.getInt("redstone-protection.min-distinct-blocks", 20), 0, 1000);
        this.redstoneGraceSeconds           = clampInt(cfg.getInt("redstone-protection.grace-seconds", 1), 0, 60);
        this.redstoneFreezeSeconds          = clampInt(cfg.getInt("redstone-protection.freeze-seconds", 10), 1, 60);
        this.redstoneMuteAfterFreeze        = cfg.getBoolean("redstone-protection.mute-after-freeze", true);
        this.redstoneMuteMaxSeconds         = clampInt(cfg.getInt("redstone-protection.mute-max-seconds", 0), 0, 86400);
        this.redstoneUnmuteOnPlayerInteract = cfg.getBoolean("redstone-protection.unmute-on-player-interact", true);
        this.redstoneUnmuteOnBorderPower    = cfg.getBoolean("redstone-protection.unmute-on-border-power", true);

        this.instantDespawnEnabled          = cfg.getBoolean("instant-despawn.enabled", true);
        this.instantDespawnRadius           = Math.max(1, cfg.getInt("instant-despawn.radius", 48));
        this.instantDespawnNamedEntity      = cfg.getBoolean("instant-despawn.named-entity", false);
        this.instantDespawnIgnoreTypes      = parseEnums(EntityType.class, cfg.getStringList("instant-despawn.ignore-entity-types"), "entity type", logger);

        this.frozenChunkIgnoredEntityTypes  = parseEnums(EntityType.class, cfg.getStringList("frozen-chunk.ignore-entity-types"), "entity type", logger);
        this.frozenChunkIgnoredBlockTypes   = parseEnums(Material.class, cfg.getStringList("frozen-chunk.ignore-blockstate-types"), "material", logger);
        this.frozenChunkRemoveNewArrivals   = cfg.getBoolean("frozen-chunk.remove-new-arrivals", true);

        /* Only what the server's own file lists, never the jar's bundled defaults: JavaPlugin#getConfig()
         * attaches the bundled config.yml as a fallback layer, so a list trimmed or removed by the
         * admin would otherwise silently come back. */
        this.extraEntityPlacingItems = parseEnums(Material.class, ownList(cfg, "advanced.extra-entity-placing-items"), "material", logger);
        this.blockedTeleportCauses   = parseCauses(ownList(cfg, "advanced.blocked-teleport-causes"), logger);

        this.regionBorderParticlesEnabled  = cfg.getBoolean("region-border-particles.enabled", true);
        this.regionBorderParticleDistance  = clamp(cfg.getDouble("region-border-particles.distance", 4.0), 2.0, 16.0);
        this.regionBorderRequirePermission = cfg.getBoolean("region-border-particles.only-with-permission", true);
    }

    /** The list at path as written in the config itself - empty if it isn't set there (the
     *  defaults layer is ignored) or isn't a list. */
    private static List<String> ownList(ConfigurationSection cfg, String path) {
        return cfg.contains(path, true) && cfg.isList(path) ? cfg.getStringList(path) : List.of();
    }

    public boolean isIgnored(EntityType t) { return ignoredEntityTypes.contains(t); }
    public boolean shouldPurgeProjectileType(EntityType t) { return overloadPurgeEntityTypes.contains(t); }
    public boolean isInstantDespawnIgnored(EntityType t) { return instantDespawnIgnoreTypes.contains(t); }
    /** Whether this entity type is on the frozen-chunk.ignore-entity-types whitelist - if so, it's
     *  allowed to spawn/be placed inside a frozen chunk despite the barrier normally blocking new
     *  entities there (directly, or via a placing item such as COD_BUCKET -> COD). */
    public boolean isFrozenChunkIgnored(EntityType t) { return frozenChunkIgnoredEntityTypes.contains(t); }
    /** Whether this block type is on the frozen-chunk.ignore-blockstate-types whitelist - if so,
     *  the fire-related protections in ProtectionListener (ignite/burn/spread) skip it. */
    public boolean isFrozenChunkBlockIgnored(Material m) { return frozenChunkIgnoredBlockTypes.contains(m); }

    /** Counts live, non-player, non-ignored entities. Skips anything already removed (e.g. a
     *  moment earlier in the same tick by overload-purge): remove() doesn't shrink an array that
     *  was fetched before, it only flips the entity's own validity. */
    public int countNonIgnoredEntities(Entity[] entities) {
        int c = 0;
        for (Entity e : entities) if (countsTowardsLimit(e)) c++;
        return c;
    }

    public int countNonIgnoredEntities(Collection<? extends Entity> entities) {
        int c = 0;
        for (Entity e : entities) if (countsTowardsLimit(e)) c++;
        return c;
    }

    private boolean countsTowardsLimit(Entity e) {
        return e != null && !(e instanceof Player) && e.isValid() && !isIgnored(e.getType());
    }

    /** Parses enum constant names, reporting anything this server doesn't know instead of
     *  dropping it silently: a typo in a whitelist would otherwise leave a quiet hole in the
     *  protection with nothing in the console to explain it. */
    private static <E extends Enum<E>> Set<E> parseEnums(Class<E> type, List<String> raw, String kind, Logger logger) {
        return parse(type, raw, kind, logger, name -> {
            try {
                return Enum.valueOf(type, name.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return null;
            }
        });
    }

    private static Set<PlayerTeleportEvent.TeleportCause> parseCauses(List<String> raw, Logger logger) {
        return parse(PlayerTeleportEvent.TeleportCause.class, raw, "teleport cause", logger, TeleportCompat::parseCause);
    }

    private static <E extends Enum<E>> Set<E> parse(Class<E> type, List<String> raw, String kind, Logger logger, Function<String, E> lookup) {
        if (raw == null || raw.isEmpty()) return Collections.emptySet();
        EnumSet<E> set = EnumSet.noneOf(type);
        List<String> unknown = null;
        for (String s : raw) {
            if (s == null || s.isBlank()) continue;
            String name = s.trim();
            E value = lookup.apply(name);
            if (value != null) {
                set.add(value);
            } else {
                if (unknown == null) unknown = new ArrayList<>();
                unknown.add(name);
            }
        }
        if (unknown != null && logger != null) {
            logger.warning("Ignoring unknown " + kind + " name(s) in config.yml: " + String.join(", ", unknown)
                    + " - check for typos, an unknown name silently disables that entry.");
        }
        return Collections.unmodifiableSet(set);
    }

    private static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }
    private static int clampInt(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
}
