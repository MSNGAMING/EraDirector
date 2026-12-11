package com.nexusdev.eradirector.integrations;

import com.nexusdev.eradirector.config.ConfigManager;
import com.nexusdev.eradirector.model.EraDefinition;
import com.nexusdev.eradirector.model.EraTransitionListener;
import com.nexusdev.eradirector.model.MilestoneGoal;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;

public final class DiscordWebhookClient implements EraTransitionListener {

    private static final int COLOR_UNLOCK = 0xF5B041;
    private static final int COLOR_ADMIN = 0xAF7AC5;
    private static final int COLOR_MILESTONE = 0x3498DB;

    private final Plugin plugin;
    private final ConfigManager configManager;
    private final Logger logger;
    private final HttpClient httpClient;

    public DiscordWebhookClient(Plugin plugin, ConfigManager configManager) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.logger = plugin.getSLF4JLogger();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .build();
    }

    @Override
    public void onEraUnlocked(EraDefinition previousEra, EraDefinition newEra, boolean adminOverride) {
        if (!configManager.isDiscordEnabled()) {
            return;
        }
        if (adminOverride && !configManager.isDiscordNotifyOnAdminOverride()) {
            return;
        }
        if (!adminOverride && !configManager.isDiscordNotifyOnUnlock()) {
            return;
        }

        String title = adminOverride
                ? "Admin Era Override: " + newEra.displayName()
                : "New Era Unlocked: " + newEra.displayName();
        String description = newEra.description().isBlank()
                ? "The server has transitioned from " + previousEra.displayName() + " to " + newEra.displayName() + "."
                : newEra.description();
        int color = adminOverride ? COLOR_ADMIN : COLOR_UNLOCK;

        String payload = buildEmbedJson(
                configManager.getDiscordUsername(),
                title,
                description,
                color,
                "Previous Era", previousEra.displayName(),
                "New Era ID", newEra.id()
        );
        sendAsync(payload);
    }

    @Override
    public void onMilestoneThresholdReached(
            EraDefinition era,
            MilestoneGoal goal,
            int thresholdPercent,
            long current,
            long target
    ) {
        if (!configManager.isDiscordEnabled()) {
            return;
        }
        String title = "Milestone " + thresholdPercent + "% Reached!";
        String description = "**" + goal.displayName() + "** in **" + era.displayName()
                + "** has crossed **" + thresholdPercent + "%** completion.";

        String payload = buildEmbedJson(
                configManager.getDiscordUsername(),
                title,
                description,
                COLOR_MILESTONE,
                "Progress", current + " / " + target,
                "Current Era", era.displayName()
        );
        sendAsync(payload);
    }

    private void sendAsync(String jsonPayload) {
        String url = configManager.getDiscordWebhookUrl();
        if (url.isBlank()) {
            return;
        }

        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            try {
                URI uri = URI.create(url);
                HttpRequest request = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(jsonPayload))
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    logger.warn("Discord webhook returned HTTP {}: {}", response.statusCode(), response.body());
                }
            } catch (Exception ex) {
                logger.warn("Failed to deliver Discord webhook notification: {}", ex.getMessage());
            }
        });
    }

    private static String buildEmbedJson(
            String username,
            String title,
            String description,
            int color,
            String field1Name,
            String field1Value,
            String field2Name,
            String field2Value
    ) {
        return "{"
                + "\"username\":\"" + escapeJson(username) + "\","
                + "\"embeds\":[{"
                + "\"title\":\"" + escapeJson(title) + "\","
                + "\"description\":\"" + escapeJson(description) + "\","
                + "\"color\":" + color + ","
                + "\"fields\":["
                + "{\"name\":\"" + escapeJson(field1Name) + "\",\"value\":\"" + escapeJson(field1Value) + "\",\"inline\":true},"
                + "{\"name\":\"" + escapeJson(field2Name) + "\",\"value\":\"" + escapeJson(field2Value) + "\",\"inline\":true}"
                + "],"
                + "\"timestamp\":\"" + Instant.now() + "\""
                + "}]}";
    }

    private static String escapeJson(String input) {
        if (input == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length() + 16);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}