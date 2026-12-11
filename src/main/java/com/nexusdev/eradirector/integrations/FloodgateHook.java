package com.nexusdev.eradirector.integrations;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.geysermc.cumulus.form.SimpleForm;
import org.geysermc.floodgate.api.FloodgateApi;

import java.util.List;
import java.util.UUID;

/**
 * Soft-hook isolating all Floodgate and Cumulus classes so Java-only servers never load them.
 */
public final class FloodgateHook {

    public record FormAction(String label, String commandWithoutSlash) {
    }

    private final Plugin plugin;

    public FloodgateHook(Plugin plugin) {
        this.plugin = plugin;
    }

    public boolean isBedrockPlayer(UUID uuid) {
        FloodgateApi api = FloodgateApi.getInstance();
        return api != null && api.isFloodgatePlayer(uuid);
    }

    public boolean sendEraForm(Player player, String title, String content, List<FormAction> actions) {
        FloodgateApi api = FloodgateApi.getInstance();
        UUID uuid = player.getUniqueId();
        if (api == null || !api.isFloodgatePlayer(uuid)) {
            return false;
        }

        SimpleForm.Builder builder = SimpleForm.builder()
                .title(title)
                .content(content);

        for (FormAction action : actions) {
            builder.button(action.label());
        }

        builder.validResultHandler(response -> {
            int clicked = response.clickedButtonId();
            if (clicked < 0 || clicked >= actions.size()) {
                return;
            }
            String cmd = actions.get(clicked).commandWithoutSlash();
            if (cmd == null || cmd.isBlank()) {
                return;
            }
            // Dispatch command execution strictly on the player's owning Folia entity scheduler
            player.getScheduler().run(plugin, task -> {
                if (player.isOnline()) {
                    player.performCommand(cmd);
                }
            }, null);
        });

        return api.sendForm(uuid, builder.build());
    }
}