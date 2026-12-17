package uz.sentinel.ae;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 3.0.0 layout: Folia flag, /sae, sentinel.ae.* permissions with the old names as parents, config header. */
class PluginYmlTest {
    private static YamlConfiguration load(String file, char separator) {
        YamlConfiguration y = new YamlConfiguration();
        y.options().pathSeparator(separator);
        try (var in = new InputStreamReader(Objects.requireNonNull(PluginYmlTest.class.getResourceAsStream("/" + file)), StandardCharsets.UTF_8)) {
            y.load(in);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        return y;
    }

    @Test
    void foliaCommandAndPermissions() {
        YamlConfiguration y = load("plugin.yml", '/');
        assertTrue(y.getBoolean("folia-supported"));
        assertTrue(y.isConfigurationSection("commands/sae"));
        for (String a : new String[] {"help", "version", "reload", "status", "check", "bypass"}) {
            assertTrue(y.isConfigurationSection("permissions/sentinel.ae." + a), a);
            assertTrue(y.getBoolean("permissions/sentinel.ae.admin/children/sentinel.ae." + a)
                    || "false".equals(String.valueOf(y.get("permissions/sentinel.ae." + a + "/default"))), a);
        }
        assertTrue(y.getBoolean("permissions/sentinelae.admin/children/sentinel.ae.admin"), "sentinelae.admin");
        assertTrue(y.getBoolean("permissions/sentinelae.bypass/children/sentinel.ae.bypass"), "sentinelae.bypass");
        assertEquals("false", String.valueOf(y.get("permissions/sentinel.ae.bypass/default")));
    }

    @Test
    void configHeader() {
        YamlConfiguration c = load("config.yml", '.');
        assertEquals(3, c.getInt("config-version"));
        assertTrue(c.contains("debug"));
        assertTrue(c.getString("messages.prefix").contains("SentinelAE"));
        assertTrue(c.contains("messages.no-permission"));
    }
}
