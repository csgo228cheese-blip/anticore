package dev.serverdev.vision.anticore.command;

import dev.serverdev.vision.anticore.AntiCorePlugin;
import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import org.bukkit.command.CommandSender;

import java.util.Collection;
import java.util.List;
import java.util.Map;

public final class AntiCoreCommand implements BasicCommand {
    private final AntiCorePlugin plugin;

    public AntiCoreCommand(AntiCorePlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void execute(CommandSourceStack source, String[] args) {
        CommandSender sender = source.getSender();
        if (args.length == 0) {
            if (allowed(sender, "anticore.command.help")) {
                help(sender);
            }
            return;
        }
        switch (args[0].toLowerCase()) {
            case "help" -> {
                if (allowed(sender, "anticore.command.help")) help(sender);
            }
            case "reload" -> {
                if (!allowed(sender, "anticore.command.reload")) return;
                long start = System.nanoTime();
                plugin.reloadPlugin();
                long millis = (System.nanoTime() - start) / 1_000_000L;
                plugin.messages().send(sender, "command.reloaded", Map.of("time", Long.toString(millis)));
            }
            case "status" -> {
                if (allowed(sender, "anticore.command.status")) status(sender);
            }
            case "stats" -> {
                if (allowed(sender, "anticore.command.stats")) status(sender);
            }
            case "check" -> {
                if (allowed(sender, "anticore.command.check")) check(sender, args);
            }
            case "debug" -> {
                if (!allowed(sender, "anticore.command.debug")) return;
                boolean now = plugin.toggleDebug();
                plugin.messages().send(sender, now ? "command.debug-on" : "command.debug-off", Map.of());
            }
            default -> plugin.messages().send(sender, "command.unknown", Map.of());
        }
    }

    private void help(CommandSender sender) {
        plugin.messages().sendList(sender, "command.help", Map.of());
    }

    private void status(CommandSender sender) {
        plugin.messages().send(sender, "command.status.header", Map.of());
        line(sender, "enabled", Boolean.toString(plugin.config().enabled()));
        line(sender, "worlds", Integer.toString(plugin.worlds().worldCount()));
        line(sender, "layers", Integer.toString(plugin.layers().size()));
        line(sender, "cached chunks", Integer.toString(plugin.worlds().cachedChunks())
                + "/" + plugin.worlds().maxChunksPerWorld() + " per world"
                + " evicted=" + plugin.worlds().evictedChunks());
        line(sender, "tracked players", Integer.toString(plugin.visibility().trackedPlayers()));
        line(sender, "computes", Long.toString(plugin.visibility().computeCount()));
        line(sender, "avg compute ms", String.format("%.3f", plugin.visibility().averageComputeMillis()));
        line(sender, "worker threads", Integer.toString(plugin.visibility().workerThreads()));
        line(sender, "last compute", plugin.visibility().engine().lastTiming());
        line(sender, "chunks seen", Long.toString(plugin.chunkListener().seen()));
        line(sender, "chunks masked", Long.toString(plugin.chunkListener().changed()));
        line(sender, "chunk mask avg ms", String.format("%.3f", plugin.chunkListener().averageMaskMillis()));
        line(sender, "resends", Long.toString(plugin.visibility().resendCount())
                + " avg " + String.format("%.3f", plugin.visibility().averageResendMillis()) + "ms"
                + " skipped-missing=" + plugin.visibility().resendSkippedMissingColumn()
                + " initial=" + plugin.visibility().initialSendCount());
        line(sender, "reasons", plugin.visibility().computeReasons());
        line(sender, "look-ahead", plugin.visibility().lookAheadStats());
        var cache = plugin.visibility().sharedCacheStats();
        line(sender, "shared visibility cache", cache.enabled()
                ? "entries=" + cache.entries() + "/" + cache.maxEntries()
                + " bytes=" + cache.estimatedBytes()
                + " hits=" + cache.hits() + " misses=" + cache.misses()
                + " stores=" + cache.stores() + " evictions=" + cache.evictions()
                + " stateSaves=" + plugin.visibility().sharedCachedStateSaves()
                : "disabled");
        line(sender, "jvm", dev.serverdev.vision.anticore.diag.JvmInfo.describe());
        line(sender, "debug", Boolean.toString(plugin.debug()));
    }

    private void check(CommandSender sender, String[] args) {
        if (args.length != 5) {
            plugin.messages().send(sender, "command.unknown", Map.of());
            return;
        }
        org.bukkit.entity.Player target = org.bukkit.Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            plugin.messages().send(sender, "command.unknown", Map.of());
            return;
        }
        int x;
        int y;
        int z;
        try {
            x = Integer.parseInt(args[2]);
            y = Integer.parseInt(args[3]);
            z = Integer.parseInt(args[4]);
        } catch (NumberFormatException ex) {
            plugin.messages().send(sender, "command.unknown", Map.of());
            return;
        }
        line(sender, "player", target.getName());
        line(sender, "position", x + "," + y + "," + z);
        line(sender, "surface", Integer.toString(plugin.anticore().surfaceY(target.getWorld(), x, z)));
        line(sender, "grass", Integer.toString(plugin.anticore().grassSurfaceY(target.getWorld(), x, z)));
        line(sender, "flags", Integer.toString(plugin.anticore().flags(target.getWorld(), x, y, z)));
        line(sender, "visible", Boolean.toString(plugin.anticore().isVisible(target, x, y, z)));
        line(sender, "hidden(5)", Boolean.toString(plugin.anticore().isHidden(target, x, y, z, 5)));
    }

    private boolean allowed(CommandSender sender, String node) {
        if (sender.hasPermission(node)) return true;
        plugin.messages().send(sender, "command.no-permission", Map.of());
        return false;
    }

    private void line(CommandSender sender, String key, String value) {
        plugin.messages().send(sender, "command.status.line", Map.of("key", key, "value", value));
    }

    @Override
    public Collection<String> suggest(CommandSourceStack source, String[] args) {
        if (args.length > 1) return List.of();
        String prefix = args.length == 0 ? "" : args[0].toLowerCase();
        return List.of("help", "status", "stats", "reload", "check", "debug").stream()
                .filter(s -> s.startsWith(prefix))
                .filter(s -> source.getSender().hasPermission("anticore.command." + s))
                .toList();
    }

    @Override
    public String permission() {
        return null;
    }
}