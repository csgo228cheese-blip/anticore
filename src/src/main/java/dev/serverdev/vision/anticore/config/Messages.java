package dev.serverdev.vision.anticore.config;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.Map;

public final class Messages {
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private final YamlConfiguration yaml;
    private final String prefix;

    private Messages(YamlConfiguration yaml) {
        this.yaml = yaml;
        this.prefix = yaml.getString("prefix", "");
    }

    public static Messages load(JavaPlugin plugin) {
        return new Messages(YamlConfiguration.loadConfiguration(new File(plugin.getDataFolder(), "messages.yml")));
    }

    public void send(CommandSender sender, String key, Map<String, String> placeholders) {
        String raw = yaml.getString(key);
        Component body = raw == null ? Component.text(key) : miniMessage.deserialize(raw, resolvers(placeholders));
        Component head = prefix.isEmpty() ? Component.empty() : miniMessage.deserialize(prefix);
        sender.sendMessage(head.append(body));
    }

    private static TagResolver[] resolvers(Map<String, String> placeholders) {
        if (placeholders == null || placeholders.isEmpty()) {
            return new TagResolver[0];
        }
        TagResolver[] resolvers = new TagResolver[placeholders.size()];
        int i = 0;
        for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            resolvers[i++] = Placeholder.unparsed(entry.getKey(), entry.getValue());
        }
        return resolvers;
    }
}