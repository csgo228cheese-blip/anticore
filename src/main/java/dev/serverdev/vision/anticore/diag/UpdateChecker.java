package dev.serverdev.vision.anticore.diag;

import org.bukkit.plugin.java.JavaPlugin;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One asynchronous GitHub release check per plugin enable. Never blocks the server
 * and never fails startup: network errors are logged at FINE only.
 */
public final class UpdateChecker {
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private static final Pattern TAG = Pattern.compile("\"tag_name\"\\s*:\\s*\"([^\"]+)\"");

    private UpdateChecker() {
    }

    public static void check(JavaPlugin plugin, String repository) {
        if (!plugin.getConfig().getBoolean("update-check", true)) {
            return;
        }
        String current = plugin.getDescription().getVersion();
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                HttpRequest request = HttpRequest.newBuilder(
                                URI.create("https://api.github.com/repos/" + repository + "/releases/latest"))
                        .timeout(Duration.ofSeconds(5))
                        .header("User-Agent", "ServerDev-" + plugin.getName())
                        .header("Accept", "application/vnd.github+json")
                        .GET()
                        .build();
                HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    return;
                }
                Matcher matcher = TAG.matcher(response.body());
                if (!matcher.find()) {
                    return;
                }
                String latest = matcher.group(1).replaceFirst("^v", "");
                if (compare(latest, current) > 0) {
                    plugin.getLogger().warning("Update available: " + latest
                            + " (running " + current + ", repository " + repository + ")");
                }
            } catch (Exception error) {
                plugin.getLogger().log(java.util.logging.Level.FINE, "Update check failed", error);
            }
        });
    }

    private static int compare(String left, String right) {
        String[] a = left.split("[.\\-+]");
        String[] b = right.split("[.\\-+]");
        int length = Math.max(a.length, b.length);
        for (int i = 0; i < length; i++) {
            int x = i < a.length ? parse(a[i]) : 0;
            int y = i < b.length ? parse(b[i]) : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    private static int parse(String part) {
        try {
            return Integer.parseInt(part);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }
}