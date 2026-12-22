package dev.serverdev.vision.anticore.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigLoaderTest {
    private static final Logger QUIET = Logger.getAnonymousLogger();

    static {
        QUIET.setLevel(Level.OFF);
    }

    @TempDir
    Path tempDir;

    @Test
    void legacyDefaultsAreUpgradedInMemory() throws IOException {
        PluginConfig config = load("""
                config-version: 2
                visibility:
                  update-interval-ticks: 2
                  movement-threshold: 2.0
                  max-cached-sections: 2048
                  look-ahead:
                    enabled: false
                    ticks: 10
                    max-blocks: 8
                """);
        assertEquals(2, config.updateIntervalTicks(), "official v2 interval is already the new default");
        assertEquals(ConfigLoader.DEFAULT_MOVEMENT_THRESHOLD, config.movementThreshold());
        assertEquals(20, config.visibility().prediction().depth());
        assertEquals(64.0, config.visibility().prediction().eyeRadius());
        assertEquals(24576, config.visibility().prediction().maxCells());
        assertTrue(config.lookAhead().enabled(), "the old disabled look-ahead switch was non-functional");
        assertEquals(15, config.lookAhead().ticks());
        assertEquals(12.0, config.lookAhead().maxBlocks());
        assertEquals(512, config.lookAhead().rayCount());
        assertEquals(8192, config.maxCachedSections());
    }

    @Test
    void legacyCustomValuesArePreserved() throws IOException {
        PluginConfig config = load("""
                config-version: 2
                visibility:
                  update-interval-ticks: 5
                  movement-threshold: 1.5
                  max-cached-sections: 4096
                  prediction:
                    depth: 14
                    eye-radius: 70.0
                    max-cells: 20000
                  look-ahead:
                    ticks: 20
                    max-blocks: 20.0
                    ray-count: 256
                """);
        assertEquals(5, config.updateIntervalTicks());
        assertEquals(1.5, config.movementThreshold());
        assertEquals(4096, config.maxCachedSections());
        assertEquals(14, config.visibility().prediction().depth());
        assertEquals(70.0, config.visibility().prediction().eyeRadius());
        assertEquals(20000, config.visibility().prediction().maxCells());
        assertEquals(20, config.lookAhead().ticks());
        assertEquals(20.0, config.lookAhead().maxBlocks());
        assertEquals(256, config.lookAhead().rayCount());
    }

    @Test
    void currentVersionValuesAreUsedAsWritten() throws IOException {
        PluginConfig config = load("""
                config-version: 3
                visibility:
                  update-interval-ticks: 4
                  movement-threshold: 2.0
                  max-cached-sections: 2048
                  prediction:
                    depth: 10
                    eye-radius: 48.0
                    max-cells: 12288
                  look-ahead:
                    enabled: false
                    ticks: 10
                    max-blocks: 8.0
                    ray-count: 128
                """);
        assertEquals(4, config.updateIntervalTicks());
        assertEquals(2.0, config.movementThreshold());
        assertEquals(2048, config.maxCachedSections());
        assertEquals(10, config.visibility().prediction().depth());
        assertEquals(48.0, config.visibility().prediction().eyeRadius());
        assertEquals(12288, config.visibility().prediction().maxCells());
        assertFalse(config.lookAhead().enabled());
        assertEquals(10, config.lookAhead().ticks());
        assertEquals(8.0, config.lookAhead().maxBlocks());
        assertEquals(128, config.lookAhead().rayCount());
    }

    @Test
    void landscapeBlockOverridesAndPlayerBuildsAreParsed() throws IOException {
        PluginConfig config = load("""
                config-version: 3
                landscape:
                  transparent-blocks:
                    - minecraft:Oak_Planks
                    - GLASS
                  opaque-blocks:
                    - glass
                    - leaves
                  player-builds-transparent: true
                """);
        assertEquals(java.util.Set.of("oak_planks", "glass"), config.landscape().transparentBlocks());
        assertEquals(java.util.Set.of("leaves"), config.landscape().opaqueBlocks(),
                "transparent-blocks wins over a conflicting opaque-blocks entry");
        assertTrue(config.landscape().playerBuildsTransparent());
    }

    @Test
    void landscapeDefaultsToNoOverridesAndOpaquePlayerBuilds() throws IOException {
        PluginConfig config = load("""
                config-version: 3
                """);
        assertTrue(config.landscape().transparentBlocks().isEmpty());
        assertTrue(config.landscape().opaqueBlocks().isEmpty());
        assertFalse(config.landscape().playerBuildsTransparent());
    }

    @Test
    void landscapeSingleStringBlockNameIsAccepted() throws IOException {
        PluginConfig config = load("""
                config-version: 3
                landscape:
                  transparent-blocks: minecraft:oak_planks
                """);
        assertEquals(java.util.Set.of("oak_planks"), config.landscape().transparentBlocks());
    }

    private PluginConfig load(String yaml) throws IOException {
        Path file = tempDir.resolve("config-" + Math.random() + ".yml");
        Files.writeString(file, yaml);
        return ConfigLoader.load(file.toFile(), QUIET);
    }
}