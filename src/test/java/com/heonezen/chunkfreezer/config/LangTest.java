package com.heonezen.chunkfreezer.config;

import com.heonezen.chunkfreezer.TestConfigs;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LangTest {

    private static String plain(Component c) {
        return PlainTextComponentSerializer.plainText().serialize(c);
    }

    @Test
    void colorizeMatchesLegacyRules() {
        assertEquals("§cRed §lbold §r& no code &z", Lang.colorize("&cRed &Lbold &r& no code &z"));
        assertEquals("", Lang.colorize(null));
        assertEquals("plain", Lang.colorize("plain"));
        assertEquals("ends with &", Lang.colorize("ends with &"));
        assertEquals("§#ff8800x &#12345", Lang.colorize("&#ff8800x &#12345"));
        assertEquals("§x§f§f§0§0§0§0", Lang.colorize("&x&f&f&0&0&0&0"));
    }

    @Test
    void placeholdersAreReplacedOnceAndNotRescanned() {
        Lang lang = new Lang(TestConfigs.yaml("msg: \"%world% has %count% (%unknown%) 100%\"\n"));
        String out = lang.get("msg", "", "world", "%count%", "count", 7);
        assertEquals("%count% has 7 (%unknown%) 100%", out);
    }

    @Test
    void missingKeyFallsBack() {
        Lang lang = new Lang(TestConfigs.yaml(""));
        assertEquals("fallback 3", plain(lang.component("nope", "&7fallback %n%", "n", 3)));
    }

    @Test
    void staticMessagesAreCached() {
        Lang lang = new Lang(TestConfigs.yaml("a: \"&cHi\"\n"));
        assertSame(lang.component("a", "x"), lang.component("a", "x"));
        assertSame(lang.prefixed("a", "x"), lang.prefixed("a", "x"));
        assertEquals("Hi", plain(lang.component("a", "x")));
    }

    @Test
    void hexColorsRender() {
        Lang lang = new Lang(TestConfigs.yaml("a: \"&#ff8800orange\"\nb: \"&x&0&0&f&f&0&0green\"\n"));
        assertEquals("orange", plain(lang.component("a", "")));
        assertEquals("green", plain(lang.component("b", "")));
    }

    @Test
    void helpLinesFallBackWholeWhenNotAList() {
        Lang notList = new Lang(TestConfigs.yaml("commands:\n  help:\n    lines: \"oops\"\n"));
        assertEquals(2, notList.lines("commands.help.lines", List.of("a", "b")).size());
        Lang empty = new Lang(TestConfigs.yaml("commands:\n  help:\n    lines: []\n"));
        assertTrue(empty.lines("commands.help.lines", List.of("a", "b")).isEmpty());
    }

    /** Every message in the shipped language.yml renders, with the prefix. */
    @Test
    void bundledLanguageFileRenders() {
        YamlConfiguration yml = TestConfigs.bundled("language.yml");
        Lang lang = new Lang(yml);
        for (String key : yml.getKeys(true)) {
            if (yml.isString(key)) assertTrue(plain(lang.prefixed(key, "")).startsWith("[⚡] "), key);
        }
        assertEquals(4, lang.lines("commands.help.lines", List.of()).size());
    }
}
