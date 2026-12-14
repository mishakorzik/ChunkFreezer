package com.heonezen.chunkfreezer.util;

import org.bukkit.Material;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Vehicle;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SpawnEggMeta;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Version-agnostic "does using this item put an entity (or liquid) into the world" classifier for
 *  boats/rafts, minecarts, buckets, spawn eggs and a handful of decorations - kept in exactly one
 *  place.
 *
 *  <p>Resolution is by name plus Bukkit's own class hierarchy rather than a hardcoded item list:
 *  Minecraft keeps Material and EntityType names in lockstep for every boat, raft, minecart and
 *  hanging decoration it has ever added (OAK_BOAT/OAK_BOAT, POPLAR_BOAT/POPLAR_BOAT on 26.x, ...),
 *  mob buckets are named {@code <MOB>_BUCKET} (COD_BUCKET, SULFUR_CUBE_BUCKET, ...) and spawn eggs
 *  {@code <MOB>_SPAWN_EGG}. So a new wood type, minecart, bucketable mob or hanging decoration in a
 *  future Minecraft version is recognised with no plugin update.
 *
 *  <p>The answer for a Material never changes at runtime, so it is computed once per Material and
 *  cached - the check runs on every right click while any chunk is frozen. */
public final class EntityTypeResolver {

    private EntityTypeResolver() {}

    /** Per-material classification. {@code type} is the entity the item creates, as far as the
     *  material alone tells (null for liquids and unknown mobs). */
    private record Info(boolean placeable, boolean spawnEgg, EntityType type) {}

    private static final Info NOT_PLACEABLE = new Info(false, false, null);
    private static final String BUCKET_SUFFIX = "_BUCKET";
    private static final String SPAWN_EGG_SUFFIX = "_SPAWN_EGG";
    /** Buckets whose contents are a liquid/powder the player empties into the world. */
    private static final Set<String> LIQUID_BUCKET_BASES = Set.of("WATER", "LAVA", "POWDER_SNOW");
    /** The milk bucket is drunk, never placed - blocking it would stop players drinking milk next
     *  to a frozen chunk. */
    private static final String MILK_BUCKET = "MILK_BUCKET";
    /** Materials no naming convention or shared entity interface covers: the one true name
     *  mismatch (LEAD item -> LEASH_KNOT entity) plus single-purpose entities that implement
     *  neither Vehicle nor Hanging. */
    private static final Map<Material, EntityType> DECORATIONS = Map.of(
            Material.ARMOR_STAND,     EntityType.ARMOR_STAND,
            Material.END_CRYSTAL,     EntityType.END_CRYSTAL,
            Material.LEAD,            EntityType.LEASH_KNOT,
            Material.FIREWORK_ROCKET, EntityType.FIREWORK_ROCKET
    );
    /** EntityType by enum name without exceptions (valueOf would throw for almost every name). */
    private static final Map<String, EntityType> TYPES_BY_NAME = buildTypeIndex();
    private static final Map<Material, Info> CACHE = new ConcurrentHashMap<>();

    private static Map<String, EntityType> buildTypeIndex() {
        Map<String, EntityType> m = new HashMap<>();
        for (EntityType t : EntityType.values()) m.put(t.name(), t);
        return Map.copyOf(m);
    }

    private static Info info(Material m) {
        return CACHE.computeIfAbsent(m, EntityTypeResolver::classify);
    }

    private static Info classify(Material m) {
        String n = m.name();
        if (n.endsWith(SPAWN_EGG_SUFFIX)) {
            return new Info(true, true, TYPES_BY_NAME.get(n.substring(0, n.length() - SPAWN_EGG_SUFFIX.length())));
        }
        EntityType direct = TYPES_BY_NAME.get(n);
        if (direct != null && (isKind(direct, Vehicle.class) || isKind(direct, Hanging.class))) {
            return new Info(true, false, direct);
        }
        if (n.endsWith(BUCKET_SUFFIX) && !n.equals(MILK_BUCKET)) {
            String base = n.substring(0, n.length() - BUCKET_SUFFIX.length());
            // A mob bucket whose mob this API doesn't know yet still counts as placing something.
            return new Info(true, false, LIQUID_BUCKET_BASES.contains(base) ? null : TYPES_BY_NAME.get(base));
        }
        EntityType deco = DECORATIONS.get(m);
        return deco != null ? new Info(true, false, deco) : NOT_PLACEABLE;
    }

    /** Whether the entity class behind this type is (a subtype of) marker. False for types with no
     *  entity class (e.g. UNKNOWN). */
    private static boolean isKind(EntityType t, Class<?> marker) {
        Class<? extends Entity> clazz = t.getEntityClass();
        return clazz != null && marker.isAssignableFrom(clazz);
    }

    /** Whether using this material places/spawns something: spawn eggs, boats/rafts, minecarts,
     *  item frames/paintings, armor stands, end crystals, leads, firework rockets, and every
     *  {@code *_BUCKET} except milk (mob buckets as well as water/lava/powder snow). */
    public static boolean isPlaceable(Material m) {
        return m != null && info(m).placeable;
    }

    /** The entity this material creates, judged by the material alone (COD_BUCKET -> COD,
     *  OAK_BOAT -> OAK_BOAT, ...). Null for liquid buckets and anything not placeable. */
    public static EntityType placedType(Material m) {
        return m == null ? null : info(m).type;
    }

    /** Best-effort guess at which EntityType this item would create if used right now. For a spawn
     *  egg carrying custom entity data (e.g. from /give with components) that data wins over the
     *  material. Reads item meta, so only call it once really needed. */
    public static EntityType resolveWithMeta(ItemStack stack) {
        Info info = info(stack.getType());
        if (info.spawnEgg && stack.hasItemMeta() && stack.getItemMeta() instanceof SpawnEggMeta meta) {
            try {
                EntityType custom = meta.getCustomSpawnedType();
                if (custom != null) return custom;
            } catch (RuntimeException ignored) {
                // implementation quirk on some versions - fall back to the material name
            }
        }
        return info.type;
    }
}
