package com.heonezen.chunkfreezer.config;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Wraps language.yml - every player/console-facing message the plugin sends, including the
 *  /chunk help menu, so an admin can fully translate or restyle the plugin without touching any
 *  code. Each call site supplies its own English default, used only if a key is missing from the
 *  admin's file (e.g. right after an update adds a new message).
 *
 *  <p>Immutable (a new instance is built on every /chunk reload), so messages without
 *  placeholders are rendered once and cached - some of them (the frozen-chunk action bar) are sent
 *  several times a second per player. */
public final class Lang {

    private static final char SECTION = LegacyComponentSerializer.SECTION_CHAR;
    /** Understands classic codes plus both hex styles: {@code &x&r&r&g&g&b&b} and {@code &#rrggbb}. */
    private static final LegacyComponentSerializer SERIALIZER = LegacyComponentSerializer.builder()
            .character(SECTION)
            .hexColors()
            .useUnusualXRepeatedCharacterHexFormat()
            .build();
    private static final String CODES = "0123456789AaBbCcDdEeFfKkLlMmNnOoRrXx";

    private final ConfigurationSection cfg;
    private final Component prefix;
    private final Map<String, Component> plainCache = new ConcurrentHashMap<>();
    private final Map<String, Component> prefixedCache = new ConcurrentHashMap<>();

    public Lang(ConfigurationSection cfg) {
        this.cfg = cfg;
        this.prefix = SERIALIZER.deserialize(colorize(cfg.getString("prefix", "&8[&e⚡&8] ")));
    }

    /** Translates {@code &}-codes (and {@code &#rrggbb}) into section-sign codes. Same rules as
     *  the deprecated ChatColor#translateAlternateColorCodes, which this replaces. */
    static String colorize(String s) {
        if (s == null || s.isEmpty()) return "";
        if (s.indexOf('&') < 0) return s;
        char[] b = s.toCharArray();
        for (int i = 0; i < b.length - 1; i++) {
            if (b[i] != '&') continue;
            char c = b[i + 1];
            if (CODES.indexOf(c) >= 0) {
                b[i] = SECTION;
                b[i + 1] = Character.toLowerCase(c);
            } else if (c == '#' && isHex(b, i + 2)) {
                b[i] = SECTION;
            }
        }
        return new String(b);
    }

    private static boolean isHex(char[] b, int from) {
        if (from + 6 > b.length) return false;
        for (int i = from; i < from + 6; i++) if (Character.digit(b[i], 16) < 0) return false;
        return true;
    }

    private String raw(String path, String fallback) { return colorize(cfg.getString(path, fallback)); }

    /** A colorized string list at path, falling back whole (not merged line-by-line) if the key is
     *  absent OR isn't actually a YAML list (e.g. an admin accidentally turned a multi-line list
     *  into a single string) - so a malformed edit degrades to the English default instead of
     *  silently showing zero lines. An admin who intentionally empties the list ("[]") still gets
     *  an empty list. */
    public List<Component> lines(String path, List<String> fallback) {
        List<String> src = cfg.isList(path) ? cfg.getStringList(path) : fallback;
        List<Component> out = new ArrayList<>(src.size());
        for (String s : src) out.add(SERIALIZER.deserialize(colorize(s)));
        return out;
    }

    /** Colorized string at path with every %key% placeholder replaced. kv is alternating
     *  key/value pairs, e.g. get("commands.go.world-not-found", "...", "world", "spawn"). A
     *  single left-to-right scan, matched only against placeholders that exist in kv - so a
     *  substituted value (e.g. a world name) is never itself re-scanned for %..% patterns. */
    public String get(String path, String fallback, Object... kv) {
        String s = raw(path, fallback);
        if (kv.length < 2 || s.indexOf('%') < 0) return s;
        StringBuilder out = new StringBuilder(s.length() + 16);
        int i = 0;
        while (i < s.length()) {
            char ch = s.charAt(i);
            int end = ch == '%' ? s.indexOf('%', i + 1) : -1;
            String replacement = end < 0 ? null : findPlaceholder(s, i + 1, end, kv);
            if (replacement != null) {
                out.append(replacement);
                i = end + 1;
            } else {
                out.append(ch);
                i++;
            }
        }
        return out.toString();
    }

    private static String findPlaceholder(String s, int keyStart, int keyEnd, Object[] kv) {
        int len = keyEnd - keyStart;
        for (int i = 0; i + 1 < kv.length; i += 2) {
            String key = (String) kv[i];
            if (key.length() == len && s.regionMatches(keyStart, key, 0, len)) return String.valueOf(kv[i + 1]);
        }
        return null;
    }

    public Component component(String path, String fallback, Object... kv) {
        if (kv.length == 0) return plainCache.computeIfAbsent(path, p -> SERIALIZER.deserialize(raw(p, fallback)));
        return SERIALIZER.deserialize(get(path, fallback, kv));
    }

    /** Same as component(), with the configured prefix prepended - for standalone status/error
     *  messages only, never for list bullets or help sub-lines shown under their own header. */
    public Component prefixed(String path, String fallback, Object... kv) {
        if (kv.length == 0) return prefixedCache.computeIfAbsent(path, p -> prefix.append(component(p, fallback)));
        return prefix.append(component(path, fallback, kv));
    }

    /** The shared first half of both broadcast lines (entity overload and redstone loop) - see
     *  messages.broadcast-base in language.yml. %x%/%z% are the chunk's world-space center. */
    public Component broadcastBase(World world, int cx, int cz) {
        return prefixed("messages.broadcast-base", "&7Chunk overloaded &e%world% &7xyz(&f%x%&7, &f~&7, &f%z%&7)",
                "world", world.getName(), "x", (cx << 4) + 8, "z", (cz << 4) + 8);
    }
}
