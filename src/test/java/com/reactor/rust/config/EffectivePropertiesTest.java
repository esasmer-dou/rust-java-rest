package com.reactor.rust.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class EffectivePropertiesTest {
    @Test void explicitValueCheckExcludesDefaultsAndProfilesAndReadsFreshOverrides() {
        String key = "test.explicit.origin.workers";
        String previous = System.getProperty(key);
        try {
            System.clearProperty(key);
            assertFalse(PropertiesLoader.hasExplicitValue(key));
            PropertiesLoader.setDefault(key, "1");
            assertFalse(PropertiesLoader.hasExplicitValue(key));
            PropertiesLoader.setProfileValue(key, "2");
            assertFalse(PropertiesLoader.hasExplicitValue(key));
            System.setProperty(key, "4");
            assertTrue(PropertiesLoader.hasExplicitValue(key));
            assertEquals("system-property", PropertiesLoader.effective(Set.of(key), Set.of(key)).getFirst().source());
            System.clearProperty(key);
            assertFalse(PropertiesLoader.hasExplicitValue(key));
        } finally {
            if (previous == null) System.clearProperty(key); else System.setProperty(key, previous);
        }
    }

    @Test void explicitValueCheckIncludesApplicationOverlay(@TempDir Path directory) throws Exception {
        String key = "test.explicit.overlay.workers";
        String previous = System.getProperty("reactor.config.file");
        Path config = directory.resolve("user.properties");
        Files.writeString(config, key + "=3\n");
        try {
            System.setProperty("reactor.config.file", config.toString());
            PropertiesLoader.load();
            assertTrue(PropertiesLoader.hasExplicitValue(key));
            assertEquals("application-config", PropertiesLoader.effective(Set.of(key), Set.of(key)).getFirst().source());
            PropertiesLoader.setProfileValue(key, "9");
            assertEquals("3", PropertiesLoader.get(key));
        } finally {
            if (previous == null) System.clearProperty("reactor.config.file"); else System.setProperty("reactor.config.file", previous);
            PropertiesLoader.load();
        }
    }

    @Test void explicitValueCheckIncludesEnvironmentWithoutBuildingDiagnostics() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("PATH") != null && System.getProperty("path") == null);
        assertTrue(PropertiesLoader.hasExplicitValue("path"));
        assertEquals("environment", PropertiesLoader.effective(Set.of("path"), Set.of("path")).getFirst().source());
    }

    @Test void explicitOverrideWinsAndSecretsCannotBeUnmasked() {
        String key = "test.report.workers";
        String secret = "test.report.password";
        try {
            PropertiesLoader.setProfileValue(key, "2");
            assertEquals("runtime-profile", PropertiesLoader.effective(Set.of(key), Set.of(key)).getFirst().source());
            System.setProperty(key, "4");
            System.setProperty(secret, "sensitive");
            var rows = PropertiesLoader.effective(Set.of(key, secret), Set.of(key, secret));
            assertEquals("<redacted>", rows.getFirst().value());
            assertEquals("4", rows.getLast().value());
            assertEquals("system-property", rows.getLast().source());
            assertEquals("<redacted>", PropertiesLoader.effective(Set.of(key), Set.of()).getFirst().value());
        } finally { System.clearProperty(key); System.clearProperty(secret); }
    }
}
