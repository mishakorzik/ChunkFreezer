package com.heonezen.chunkfreezer.util;

import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Version-sensitive name resolution, run against whichever server API the build targets. */
class CompatTest {

    @Test
    void chorusTeleportIsRecognised() {
        TeleportCause chorus = TeleportCompat.parseCause("chorus_fruit");
        assertNotNull(chorus);
        assertTrue(TeleportCompat.isRandomConsumeTeleport(chorus));
        assertEquals(chorus, TeleportCompat.parseCause("CONSUMABLE_EFFECT"));
        assertFalse(TeleportCompat.isRandomConsumeTeleport(TeleportCause.ENDER_PEARL));
        assertNull(TeleportCompat.parseCause("NOT_A_CAUSE"));
    }

    @Test
    void placeableItems() {
        assertEquals(EntityType.COD, EntityTypeResolver.placedType(Material.COD_BUCKET));
        assertEquals(EntityType.AXOLOTL, EntityTypeResolver.placedType(Material.AXOLOTL_BUCKET));
        assertEquals(EntityType.OAK_BOAT, EntityTypeResolver.placedType(Material.OAK_BOAT));
        assertEquals(EntityType.CHEST_MINECART, EntityTypeResolver.placedType(Material.CHEST_MINECART));
        assertEquals(EntityType.GLOW_ITEM_FRAME, EntityTypeResolver.placedType(Material.GLOW_ITEM_FRAME));
        assertEquals(EntityType.LEASH_KNOT, EntityTypeResolver.placedType(Material.LEAD));
        assertEquals(EntityType.ZOMBIE, EntityTypeResolver.placedType(Material.ZOMBIE_SPAWN_EGG));
        assertTrue(EntityTypeResolver.isPlaceable(Material.WATER_BUCKET));
        assertNull(EntityTypeResolver.placedType(Material.LAVA_BUCKET));
        assertTrue(EntityTypeResolver.isPlaceable(Material.POWDER_SNOW_BUCKET));
    }

    @Test
    void nonPlaceableItems() {
        assertFalse(EntityTypeResolver.isPlaceable(Material.MILK_BUCKET));
        assertFalse(EntityTypeResolver.isPlaceable(Material.BUCKET));
        assertFalse(EntityTypeResolver.isPlaceable(Material.SNOWBALL));
        assertFalse(EntityTypeResolver.isPlaceable(Material.WIND_CHARGE));
        assertFalse(EntityTypeResolver.isPlaceable(Material.STONE));
        assertFalse(EntityTypeResolver.isPlaceable(null));
    }

    /** Every boat, raft, minecart, mob bucket and spawn egg this server version knows - including
     *  ones added after this code was written - is recognised and resolves to an entity. */
    @Test
    void everyVariantOfThisVersionIsCovered() {
        for (Material m : Material.values()) {
            if (m.name().startsWith("LEGACY_")) continue;
            String n = m.name();
            boolean vehicle = n.endsWith("_BOAT") || n.endsWith("_RAFT") || n.endsWith("MINECART");
            boolean mobBucket = n.endsWith("_BUCKET") && !n.equals("MILK_BUCKET") && !n.equals("WATER_BUCKET")
                    && !n.equals("LAVA_BUCKET") && !n.equals("POWDER_SNOW_BUCKET");
            boolean egg = n.endsWith("_SPAWN_EGG");
            if (!vehicle && !mobBucket && !egg) continue;
            assertTrue(EntityTypeResolver.isPlaceable(m), n);
            assertNotNull(EntityTypeResolver.placedType(m), n);
        }
    }
}
