package com.heonezen.chunkfreezer.config;

import com.heonezen.chunkfreezer.TestConfigs;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsTest {

    /** The shipped config.yml must parse without a single "unknown name" warning on the API this
     *  test runs against - run with -P paper-26.4 / -P folia-26.3 this guards every entity type,
     *  material and teleport cause name in it against renames in newer Minecraft versions. */
    @Test
    void bundledConfigHasOnlyKnownNames() {
        TestConfigs.CapturingLogger log = new TestConfigs.CapturingLogger();
        Settings s = new Settings(TestConfigs.bundled("config.yml"), log);
        assertTrue(log.warnings.isEmpty(), "warnings: " + log.warnings);
        assertTrue(s.isIgnored(EntityType.WARDEN));
        assertTrue(s.isInstantDespawnIgnored(EntityType.VILLAGER));
        assertTrue(s.shouldPurgeProjectileType(EntityType.ARROW));
        assertTrue(s.extraEntityPlacingItems.contains(Material.ARMOR_STAND));
        assertTrue(s.blockedTeleportCauses.contains(TeleportCause.ENDER_PEARL));
        assertTrue(s.blockedTeleportCauses.contains(TeleportCause.NETHER_PORTAL));
    }

    @Test
    void chorusFruitNameWorksOnEveryVersion() {
        TestConfigs.CapturingLogger log = new TestConfigs.CapturingLogger();
        Settings s = new Settings(TestConfigs.yaml("advanced:\n  blocked-teleport-causes: [chorus_fruit, CONSUMABLE_EFFECT]\n"), log);
        assertTrue(log.warnings.isEmpty(), "warnings: " + log.warnings);
        assertEquals(1, s.blockedTeleportCauses.size());
    }

    @Test
    void unknownNamesAreReportedOncePerList() {
        TestConfigs.CapturingLogger log = new TestConfigs.CapturingLogger();
        Settings s = new Settings(TestConfigs.yaml("overload-purge:\n  entity-types: [ARROW, NOT_A_MOB, ' snowball ', '']\n"), log);
        assertEquals(1, log.warnings.size());
        assertTrue(log.warnings.get(0).contains("NOT_A_MOB"));
        assertTrue(s.shouldPurgeProjectileType(EntityType.ARROW));
        assertTrue(s.shouldPurgeProjectileType(EntityType.SNOWBALL));
    }

    /** advanced.* lists come from the server's own file only - trimming or removing them must not
     *  bring the bundled defaults back. */
    @Test
    void advancedListsIgnoreBundledDefaults() {
        Settings removed = TestConfigs.settings("broadcast: true\n");
        assertTrue(removed.extraEntityPlacingItems.isEmpty());
        assertTrue(removed.blockedTeleportCauses.isEmpty());

        Settings trimmed = TestConfigs.settings("advanced:\n  extra-entity-placing-items: [PAINTING]\n  blocked-teleport-causes: []\n");
        assertEquals(1, trimmed.extraEntityPlacingItems.size());
        assertTrue(trimmed.extraEntityPlacingItems.contains(Material.PAINTING));
        assertTrue(trimmed.blockedTeleportCauses.isEmpty());

        Settings notAList = TestConfigs.settings("advanced:\n  extra-entity-placing-items: PAINTING\n");
        assertTrue(notAList.extraEntityPlacingItems.isEmpty());
    }

    @Test
    void thresholdsAndRangesAreSanitised() {
        Settings s = TestConfigs.settings("""
                entities-protection:
                  freeze-threshold: 10
                  unfreeze-threshold: 50
                  check-period-ticks: 100000
                  grace-seconds: -5
                barrier:
                  watch-players:
                    particles-on-entry: 1
                    damage-on-entry: 500
                redstone-protection:
                  window-ticks: 0
                """);
        assertEquals(50, s.unfreezeThreshold);
        assertEquals(51, s.freezeThreshold);
        assertEquals(100L, s.checkPeriodTicks);
        assertEquals(0, s.entitiesGraceSeconds);
        assertEquals(2, s.particlesOnEntry);
        assertEquals(20.0, s.damageOnEntry);
        assertEquals(1, s.redstoneWindowTicks);
        assertTrue(s.itemRedirect);
    }

    @Test
    void itemRedirectNeedsAllThreeSwitches() {
        assertFalse(TestConfigs.settings("barrier:\n  enabled: false\n").itemRedirect);
        assertFalse(TestConfigs.settings("barrier:\n  watch-items:\n    enabled: false\n").itemRedirect);
        assertFalse(TestConfigs.settings("barrier:\n  watch-items:\n    return-player-dropped-item: false\n").itemRedirect);
    }

    @Test
    void legacyTopLevelIgnoreListIsStillRead() {
        Settings s = new Settings(TestConfigs.yaml("ignore-entity-types: [ALLAY]\n"), null);
        assertTrue(s.isIgnored(EntityType.ALLAY));
    }
}
