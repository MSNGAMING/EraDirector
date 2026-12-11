package com.nexusdev.eradirector.managers;

import com.nexusdev.eradirector.config.ConfigManager;
import com.nexusdev.eradirector.model.EraDefinition;
import com.nexusdev.eradirector.model.EraTransitionListener;
import com.nexusdev.eradirector.model.PlayerProfile;
import com.nexusdev.eradirector.utils.TimeFormatter;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class BossBarManager implements EraTransitionListener, Listener {

    private final Plugin plugin;
    private final ConfigManager configManager;
    private final EraManager eraManager;

    private final BossBar bossBar;
    private final Set<UUID> activeViewers = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean dirty = new AtomicBoolean(true);
    private final AtomicLong lastRefreshEpochMs = new AtomicLong(0L);
    private volatile ScheduledTask refreshTask;

    public BossBarManager(Plugin plugin, ConfigManager configManager, EraManager eraManager) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.eraManager = eraManager;
        this.bossBar = BossBar.bossBar(
                Component.empty(),
                0.0f,
                configManager.getBossBarColor(),
                configManager.getBossBarOverlay()
        );
    }

    public void initialize() {
        eraManager.registerListener(this);
        refreshVisuals();

        // Check dirty flag every 2 seconds; periodic timer updates follow config update-interval-seconds
        this.refreshTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                plugin,
                task -> tickRefresh(),
                40L,
                40L
        );

        for (Player player : Bukkit.getOnlinePlayers()) {
            syncPlayerAttachment(player);
        }
    }

    public void shutdown() {
        eraManager.unregisterListener(this);
        if (refreshTask != null) {
            refreshTask.cancel();
            refreshTask = null;
        }
        // Safe during plugin disable: Adventure BossBar removal only sends a Netty packet without mutating region state
        for (UUID uuid : Set.copyOf(activeViewers)) {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) {
                player.hideBossBar(bossBar);
            }
        }
        activeViewers.clear();
    }

    public void onConfigReloaded() {
        bossBar.color(configManager.getBossBarColor());
        bossBar.overlay(configManager.getBossBarOverlay());
        dirty.set(true);
        refreshVisuals();
    }

    private void tickRefresh() {
        long now = System.currentTimeMillis();
        long timerIntervalMs = configManager.getBossBarUpdateIntervalSeconds() * 1000L;
        boolean timerDue = (now - lastRefreshEpochMs.get()) >= timerIntervalMs;

        if (dirty.compareAndSet(true, false) || timerDue) {
            refreshVisuals();
        }
    }

    public void refreshVisuals() {
        lastRefreshEpochMs.set(System.currentTimeMillis());

        EraDefinition era = eraManager.getCurrentEra();
        double percent = eraManager.getOverallProgressPercent();
        float progress = (float) Math.clamp(percent / 100.0, 0.0, 1.0);

        long remainingMs = eraManager.getTimeRemainingMillis();
        String timeStr;
        if (eraManager.isFinalEra()) {
            timeStr = "Final Era";
        } else if (remainingMs < 0L) {
            timeStr = "Milestone";
        } else {
            timeStr = TimeFormatter.formatDurationMillis(remainingMs);
        }

        Component title = configManager.getMessages().parse(
                configManager.getBossBarTitleFormat(),
                Placeholder.unparsed("era_name", era.displayName()),
                Placeholder.unparsed("era_id", era.id()),
                Placeholder.unparsed("progress", TimeFormatter.formatPercent(percent)),
                Placeholder.unparsed("time_remaining", timeStr)
        );

        bossBar.name(title);
        bossBar.progress(progress);
    }

    public void toggleForPlayer(Player player) {
        UUID uuid = player.getUniqueId();
        eraManager.loadOnlineProfile(uuid).thenAccept(profile -> {
            if (!eraManager.isPlayerSessionActive(uuid)) {
                return;
            }
            boolean nowEnabled = profile.toggleBossbar();
            eraManager.saveProfile(profile);

            player.getScheduler().run(plugin, task -> {
                if (!player.isOnline()) {
                    return;
                }
                if (nowEnabled) {
                    activeViewers.add(uuid);
                    player.showBossBar(bossBar);
                    player.sendMessage(configManager.getMessages().prefixed("bossbar-enabled"));
                } else {
                    activeViewers.remove(uuid);
                    player.hideBossBar(bossBar);
                    player.sendMessage(configManager.getMessages().prefixed("bossbar-disabled"));
                }
            }, null);
        });
    }

    private void syncPlayerAttachment(Player player) {
        UUID uuid = player.getUniqueId();
        eraManager.loadOnlineProfile(uuid).thenAccept((PlayerProfile profile) -> {
            if (!eraManager.isPlayerSessionActive(uuid) || !profile.isBossbarEnabled()) {
                return;
            }
            player.getScheduler().run(plugin, task -> {
                if (player.isOnline() && eraManager.isPlayerSessionActive(uuid) && profile.isBossbarEnabled()) {
                    activeViewers.add(uuid);
                    player.showBossBar(bossBar);
                }
            }, null);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        syncPlayerAttachment(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        if (activeViewers.remove(uuid)) {
            event.getPlayer().hideBossBar(bossBar);
        }
    }

    @Override
    public void onEraUnlocked(EraDefinition previousEra, EraDefinition newEra, boolean adminOverride) {
        dirty.set(false);
        Bukkit.getGlobalRegionScheduler().execute(plugin, this::refreshVisuals);
    }

    @Override
    public void onProgressChanged(EraDefinition era) {
        // Coalesce rapid mining/kill progress updates; never broadcast packets from region tick threads
        dirty.set(true);
    }
}