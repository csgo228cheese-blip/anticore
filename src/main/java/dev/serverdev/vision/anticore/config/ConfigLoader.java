package dev.serverdev.vision.anticore.config;

import dev.serverdev.vision.core.block.BlockClassifier;
import dev.serverdev.vision.core.prediction.PredictionSettings;
import dev.serverdev.vision.core.visibility.VisibilitySettings;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

public final class ConfigLoader {
    public static final int CURRENT_CONFIG_VERSION = 3;
    /** Visibility update defaults introduced in v3. */
    public static final int DEFAULT_UPDATE_INTERVAL_TICKS = 2;
    public static final double DEFAULT_MOVEMENT_THRESHOLD = 0.25;
    public static final boolean DEFAULT_LOOK_AHEAD_ENABLED = true;
    public static final int DEFAULT_LOOK_AHEAD_TICKS = 15;
    public static final double DEFAULT_LOOK_AHEAD_MAX_BLOCKS = 12.0;
    public static final int DEFAULT_LOOK_AHEAD_RAY_COUNT = 512;

    private static final int LEGACY_PREDICTION_DEPTH = 10;
    private static final double LEGACY_PREDICTION_EYE_RADIUS = 48.0;
    private static final int LEGACY_PREDICTION_MAX_CELLS = 12288;
    private static final int LEGACY_UPDATE_INTERVAL_TICKS = 4;
    private static final double LEGACY_MOVEMENT_THRESHOLD = 2.0;
    private static final int LEGACY_LOOK_AHEAD_TICKS = 10;
    private static final double LEGACY_LOOK_AHEAD_MAX_BLOCKS = 8.0;
    private static final int LEGACY_LOOK_AHEAD_RAY_COUNT = 128;
    private static final int LEGACY_MAX_CACHED_SECTIONS = 2048;
    private static final int DEFAULT_MAX_CACHED_SECTIONS = 8192;

    private ConfigLoader() {
    }

    public static PluginConfig load(JavaPlugin plugin, Logger logger) {
        return load(new File(plugin.getDataFolder(), "config.yml"), logger);
    }

    /**
     * Loads a config file and upgrades legacy v1/v2 default values in memory.
     * The file itself is never rewritten, so user comments and layout stay
     * intact; explicit custom values are preserved.
     */
    public static PluginConfig load(File file, Logger logger) {
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);

        int version = yaml.getInt("config-version", 2);
        if (version < 1 || version > CURRENT_CONFIG_VERSION) {
            logger.warning("Unknown config-version " + version + "; loading with v"
                    + CURRENT_CONFIG_VERSION + " semantics");
        }
        boolean legacy = version < CURRENT_CONFIG_VERSION;
        PredictionSettings predictionDefaults = PredictionSettings.DEFAULT;

        PredictionSettings prediction = new PredictionSettings(
                yaml.getBoolean("visibility.prediction.enabled", predictionDefaults.enabled()),
                clamp(migratedInt(yaml, "visibility.prediction.depth", LEGACY_PREDICTION_DEPTH,
                                predictionDefaults.depth(), legacy, logger),
                        1, 32, logger, "visibility.prediction.depth"),
                clamp(migratedDouble(yaml, "visibility.prediction.eye-radius", LEGACY_PREDICTION_EYE_RADIUS,
                                predictionDefaults.eyeRadius(), legacy, logger),
                        8.0, 128.0, logger, "visibility.prediction.eye-radius"),
                clamp(migratedInt(yaml, "visibility.prediction.max-cells", LEGACY_PREDICTION_MAX_CELLS,
                                predictionDefaults.maxCells(), legacy, logger),
                        64, 65536, logger, "visibility.prediction.max-cells")
        );

        VisibilitySettings visibility = new VisibilitySettings(
                clamp(yaml.getDouble("visibility.reveal-radius", 64.0), 8.0, 128.0, logger, "visibility.reveal-radius"),
                clamp(yaml.getDouble("visibility.near-radius", 6.0), 1.0, 32.0, logger, "visibility.near-radius"),
                clamp(yaml.getDouble("visibility.dilation-radius", 16.0), 1.0, 64.0, logger, "visibility.dilation-radius"),
                clamp(yaml.getInt("visibility.ray-count", 4096), 16, 32768, logger, "visibility.ray-count"),
                clamp(yaml.getInt("visibility.backfill-depth", 3), 0, 8, logger, "visibility.backfill-depth"),
                prediction
        );

        int workers = clamp(yaml.getInt("visibility.worker-threads", 2), 0, 8, logger, "visibility.worker-threads");
        if (workers > 0) {
            workers = Math.max(1, Math.min(workers, Math.max(1, Runtime.getRuntime().availableProcessors() / 2)));
        }

        boolean lookAheadEnabled = yaml.getBoolean("visibility.look-ahead.enabled", DEFAULT_LOOK_AHEAD_ENABLED);
        if (legacy && !lookAheadEnabled) {
            // The old look-ahead switch controlled an unused engine; enabling
            // the now functional pass is the v3 default.
            logger.info("visibility.look-ahead.enabled=false was non-functional in legacy config; enabling look-ahead");
            lookAheadEnabled = true;
        }
        PluginConfig.LookAhead lookAhead = new PluginConfig.LookAhead(
                lookAheadEnabled,
                clamp(migratedInt(yaml, "visibility.look-ahead.ticks", LEGACY_LOOK_AHEAD_TICKS,
                                DEFAULT_LOOK_AHEAD_TICKS, legacy, logger),
                        1, 40, logger, "visibility.look-ahead.ticks"),
                clamp(migratedDouble(yaml, "visibility.look-ahead.max-blocks", LEGACY_LOOK_AHEAD_MAX_BLOCKS,
                                DEFAULT_LOOK_AHEAD_MAX_BLOCKS, legacy, logger),
                        2.0, 64.0, logger, "visibility.look-ahead.max-blocks"),
                clamp(migratedInt(yaml, "visibility.look-ahead.ray-count", LEGACY_LOOK_AHEAD_RAY_COUNT,
                                DEFAULT_LOOK_AHEAD_RAY_COUNT, legacy, logger),
                        16, 4096, logger, "visibility.look-ahead.ray-count")
        );

        PluginConfig.Resend resend = new PluginConfig.Resend(
                clamp(yaml.getInt("resend.max-chunks-per-tick", 16), 1, 64, logger, "resend.max-chunks-per-tick"),
                clamp(yaml.getInt("resend.min-changed-blocks", 1), 1, 4096, logger, "resend.min-changed-blocks"),
                clamp(yaml.getInt("resend.max-chunks-per-update", 512), 1, 8192, logger, "resend.max-chunks-per-update")
        );

        PluginConfig.EntityInfo entityInfo = new PluginConfig.EntityInfo(
                yaml.getBoolean("entity-info.spoof-visible", true)
        );

        PluginConfig.SharedCache sharedCache = new PluginConfig.SharedCache(
                yaml.getBoolean("visibility.shared-cache.enabled", true),
                clamp(yaml.getInt("visibility.shared-cache.max-entries", 32), 0, 4096,
                        logger, "visibility.shared-cache.max-entries"),
                clamp(yaml.getDouble("visibility.shared-cache.cell-size", 1.0), 0.25, 16.0,
                        logger, "visibility.shared-cache.cell-size")
        );

        Map<String, Boolean> worlds = new HashMap<>();
        ConfigurationSection worldSection = yaml.getConfigurationSection("worlds");
        if (worldSection != null) {
            for (String worldName : worldSection.getKeys(false)) {
                worlds.put(worldName, worldSection.getBoolean(worldName, true));
            }
        }

        Set<String> transparentBlocks = normalizedBlockNames(yaml, "landscape.transparent-blocks", logger);
        Set<String> opaqueBlocks = normalizedBlockNames(yaml, "landscape.opaque-blocks", logger);
        for (String name : transparentBlocks) {
            if (opaqueBlocks.remove(name)) {
                logger.warning("landscape: '" + name + "' is listed in both transparent-blocks and"
                        + " opaque-blocks; transparent wins");
            }
        }
        PluginConfig.Landscape landscape = new PluginConfig.Landscape(
                transparentBlocks, opaqueBlocks,
                yaml.getBoolean("landscape.player-builds-transparent", false));

        return new PluginConfig(
                version,
                yaml.getBoolean("enabled", true),
                visibility,
                clamp(migratedInt(yaml, "visibility.update-interval-ticks", LEGACY_UPDATE_INTERVAL_TICKS,
                                DEFAULT_UPDATE_INTERVAL_TICKS, legacy, logger),
                        1, 40, logger, "visibility.update-interval-ticks"),
                clamp(migratedDouble(yaml, "visibility.movement-threshold", LEGACY_MOVEMENT_THRESHOLD,
                                DEFAULT_MOVEMENT_THRESHOLD, legacy, logger),
                        0.0, 32.0, logger, "visibility.movement-threshold"),
                clamp(yaml.getLong("visibility.max-millis-per-tick", 4L), 1L, 20L, logger, "visibility.max-millis-per-tick"),
                workers,
                clampSigned(yaml.getInt("visibility.persistence-ticks", -1), -1, 200_000, logger, "visibility.persistence-ticks"),
                clamp(migratedInt(yaml, "visibility.max-cached-sections", LEGACY_MAX_CACHED_SECTIONS,
                                DEFAULT_MAX_CACHED_SECTIONS, legacy, logger),
                        64, 65536, logger, "visibility.max-cached-sections"),
                lookAhead,
                resend,
                entityInfo,
                sharedCache,
                yaml.getBoolean("raycast.strict", true),
                Map.copyOf(worlds),
                landscape,
                yaml.getBoolean("debug", false)
        );
    }

    private static Set<String> normalizedBlockNames(YamlConfiguration yaml, String path, Logger logger) {
        List<String> raw;
        if (yaml.isList(path)) {
            raw = yaml.getStringList(path);
        } else if (yaml.isString(path)) {
            raw = List.of(yaml.getString(path, ""));
        } else {
            return new LinkedHashSet<>();
        }
        Set<String> names = new LinkedHashSet<>();
        for (String value : raw) {
            String name = BlockClassifier.normalizeName(value);
            if (name.isEmpty() || name.contains(":")) {
                logger.warning(path + ": unsupported block name '" + value + "'; ignored");
                continue;
            }
            names.add(name);
        }
        return names;
    }

    private static int migratedInt(YamlConfiguration yaml, String path, int oldDefault, int newDefault,
                                   boolean legacy, Logger logger) {
        int value = yaml.getInt(path, newDefault);
        if (legacy && value == oldDefault && oldDefault != newDefault) {
            logger.info("Upgraded legacy default " + path + "=" + oldDefault + " to " + newDefault);
            return newDefault;
        }
        return value;
    }

    private static double migratedDouble(YamlConfiguration yaml, String path, double oldDefault, double newDefault,
                                         boolean legacy, Logger logger) {
        double value = yaml.getDouble(path, newDefault);
        if (legacy && Double.compare(value, oldDefault) == 0 && Double.compare(oldDefault, newDefault) != 0) {
            logger.info("Upgraded legacy default " + path + "=" + oldDefault + " to " + newDefault);
            return newDefault;
        }
        return value;
    }

    private static int clampSigned(int value, int min, int max, Logger logger, String key) {
        if (value < min || value > max) {
            logger.warning(key + "=" + value + " is outside " + min + ".." + max + "; clamped");
        }
        return Math.max(min, Math.min(max, value));
    }

    private static int clamp(int value, int min, int max, Logger logger, String key) {
        if (value < min || value > max) {
            logger.warning(key + "=" + value + " is outside " + min + ".." + max + "; clamped");
        }
        return Math.max(min, Math.min(max, value));
    }

    private static long clamp(long value, long min, long max, Logger logger, String key) {
        if (value < min || value > max) {
            logger.warning(key + "=" + value + " is outside " + min + ".." + max + "; clamped");
        }
        return Math.max(min, Math.min(max, value));
    }

    private static double clamp(double value, double min, double max, Logger logger, String key) {
        if (value < min || value > max) {
            logger.warning(key + "=" + value + " is outside " + min + ".." + max + "; clamped");
        }
        return Math.max(min, Math.min(max, value));
    }
}
