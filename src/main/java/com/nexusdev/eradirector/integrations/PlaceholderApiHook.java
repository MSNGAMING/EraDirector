package com.nexusdev.eradirector.integrations;

import com.nexusdev.eradirector.managers.CatchUpManager;
import com.nexusdev.eradirector.managers.EraManager;
import com.nexusdev.eradirector.utils.TimeFormatter;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public final class PlaceholderApiHook extends PlaceholderExpansion {

    private final Plugin plugin;
    private final EraManager eraManager;
    private final CatchUpManager catchUpManager;

    public PlaceholderApiHook(Plugin plugin, EraManager eraManager, CatchUpManager catchUpManager) {
        this.plugin = plugin;
        this.eraManager = eraManager;
        this.catchUpManager = catchUpManager;
    }

    @Override
    public @NotNull String getIdentifier() {
        return "eraprogression";
    }

    @Override
    public @NotNull String getAuthor() {
        return "NexusDev";
    }

    @Override
    public @NotNull String getVersion() {
        return plugin.getPluginMeta().getVersion();
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public @Nullable String onRequest(@Nullable OfflinePlayer player, @NotNull String params) {
        return switch (params.toLowerCase()) {
            case "era_id" -> eraManager.getCurrentEra().id();
            case "era_name" -> eraManager.getCurrentEra().displayName();
            case "progress_percent" -> TimeFormatter.formatPercent(eraManager.getOverallProgressPercent());
            case "time_remaining" -> {
                if (eraManager.isFinalEra()) {
                    yield "Final Era";
                }
                long remainingMs = eraManager.getTimeRemainingMillis();
                yield remainingMs < 0L ? "Milestone" : TimeFormatter.formatDurationMillis(remainingMs);
            }
            case "catchup_active" -> (player != null && catchUpManager.isCatchUpActive(player.getUniqueId()))
                    ? "true"
                    : "false";
            default -> null;
        };
    }
}