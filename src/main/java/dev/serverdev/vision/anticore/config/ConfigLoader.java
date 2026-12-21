package dev.serverdev.vision.anticore.config;

import dev.serverdev.vision.core.prediction.PredictionSettings;
import dev.serverdev.vision.core.visibility.VisibilitySettings;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Logger;

public final class ConfigLoader {
    private ConfigLoader() {
    }

    public static PluginConfig load(JavaPlugin plugin, Logger logger) {
        File file = new File(plugin.getDataFolder(), "config.yml");
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);

        int version = yaml.getInt("config-version", 2);
        if (version < 1 || version > 2) {
            logger.warning("Unknown config-version " + version + "; loading with v2 semantics");
        }

        PredictionSettings prediction = new PredictionSettings(
                yaml.getBoolean("visibility.prediction.enabled", PredictionSettings.DEFAULT.enabled()),
                clamp(yaml.getInt("visibility.prediction.depth", PredictionSettings.DEFAULT.depth()),
                        1, 32, logger, "visibility.prediction.depth"),
                clamp(yaml.getDouble("visibility.prediction.eye-radius", PredictionSettings.DEFAULT.eyeRadius()),
                        8.0, 128.0, logger, "visibility.prediction.eye-radius"),
                clamp(yaml.getInt("visibility.prediction.max-cells", PredictionSettings.DEFAULT.maxCells()),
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

        PluginConfig.LookAhead lookAhead = new PluginConfig.LookAhead(
                yaml.getBoolean("visibility.look-ahead.enabled", false),
                clamp(yaml.getInt("visibility.look-ahead.ticks", 10), 1, 40, logger, "visibility.look-ahead.ticks"),
                clamp(yaml.getDouble("visibility.look-ahead.max-blocks", 16.0), 2.0, 64.0, logger, "visibility.look-ahead.max-blocks"),
                clamp(yaml.getInt("visibility.look-ahead.ray-count", 128), 16, 2048, logger, "visibility.look-ahead.ray-count")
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

        return new PluginConfig(
                version,
                yaml.getBoolean("enabled", true),
                visibility,
                clamp(yaml.getInt("visibility.update-interval-ticks", 4), 1, 40, logger, "visibility.update-interval-ticks"),
                clamp(yaml.getDouble("visibility.movement-threshold", 2.0), 0.0, 32.0, logger, "visibility.movement-threshold"),
                clamp(yaml.getLong("visibility.max-millis-per-tick", 4L), 1L, 20L, logger, "visibility.max-millis-per-tick"),
                workers,
                clampSigned(yaml.getInt("visibility.persistence-ticks", -1), -1, 200_000, logger, "visibility.persistence-ticks"),
                clamp(yaml.getInt("visibility.max-cached-sections", 2048), 64, 65536, logger, "visibility.max-cached-sections"),
                lookAhead,
                resend,
                entityInfo,
                sharedCache,
                Map.copyOf(worlds),
                yaml.getBoolean("debug", false)
        );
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