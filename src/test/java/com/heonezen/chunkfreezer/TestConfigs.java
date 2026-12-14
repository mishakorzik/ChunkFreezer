package com.heonezen.chunkfreezer;

import com.heonezen.chunkfreezer.config.Settings;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Helpers to build configs and Settings the way the plugin does at runtime. */
public final class TestConfigs {

    private TestConfigs() {}

    /** A resource bundled in the plugin jar (src/main/resources). */
    public static YamlConfiguration bundled(String name) {
        try (InputStream in = TestConfigs.class.getResourceAsStream("/" + name)) {
            if (in == null) throw new IllegalStateException("missing resource " + name);
            return YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static YamlConfiguration yaml(String text) {
        return YamlConfiguration.loadConfiguration(new StringReader(text));
    }

    /** Like JavaPlugin#getConfig(): the server's own file with the bundled config.yml as defaults. */
    public static YamlConfiguration withBundledDefaults(String ownText) {
        YamlConfiguration own = yaml(ownText);
        own.setDefaults(bundled("config.yml"));
        return own;
    }

    public static Settings settings(String ownText) {
        return new Settings(withBundledDefaults(ownText), null);
    }

    /** A logger that keeps every warning it gets. */
    public static final class CapturingLogger extends Logger {
        public final List<String> warnings = new ArrayList<>();

        public CapturingLogger() {
            super("test", null);
            setUseParentHandlers(false);
            addHandler(new Handler() {
                @Override public void publish(LogRecord r) { warnings.add(r.getMessage()); }
                @Override public void flush() {}
                @Override public void close() {}
            });
        }
    }
}
