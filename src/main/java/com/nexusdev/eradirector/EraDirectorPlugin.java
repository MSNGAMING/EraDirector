package com.nexusdev.eradirector;

import com.nexusdev.eradirector.commands.EraCommand;
import com.nexusdev.eradirector.config.ConfigManager;
import com.nexusdev.eradirector.integrations.DiscordWebhookClient;
import com.nexusdev.eradirector.integrations.FloodgateHook;
import com.nexusdev.eradirector.integrations.PlaceholderApiHook;
import com.nexusdev.eradirector.listeners.CatchUpListener;
import com.nexusdev.eradirector.listeners.MilestoneTrackingListener;
import com.nexusdev.eradirector.listeners.ProgressionGatingListener;
import com.nexusdev.eradirector.managers.BossBarManager;
import com.nexusdev.eradirector.managers.CatchUpManager;
import com.nexusdev.eradirector.managers.EraManager;
import com.nexusdev.eradirector.model.EraDefinition;
import com.nexusdev.eradirector.model.EraTransitionListener;
import com.nexusdev.eradirector.model.MilestoneGoal;
import com.nexusdev.eradirector.storage.DatabaseManager;
import com.nexusdev.eradirector.ui.EraUiService;
import com.nexusdev.eradirector.utils.FeedbackCooldown;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.slf4j.Logger;

import java.sql.SQLException;

public final class EraDirectorPlugin extends JavaPlugin {

    private ConfigManager configManager;
    private DatabaseManager databaseManager;
    private EraManager eraManager;
    private CatchUpManager catchUpManager;
    private BossBarManager bossBarManager;
    private FeedbackCooldown feedbackCooldown;
    private PlaceholderApiHook placeholderApiHook;

    @Override
    public void onEnable() {
        Logger logger = getSLF4JLogger();

        // 1. Load Configuration & Eras
        this.configManager = new ConfigManager(this);
        this.configManager.loadAll();

        // 2. Initialize SQLite (WAL) + HikariCP
        this.databaseManager = new DatabaseManager(this, configManager);
        try {
            this.databaseManager.initialize();
        } catch (SQLException ex) {
            logger.error("Fatal error initializing SQLite database; disabling EraDirector.", ex);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // 3. Core Managers
        this.feedbackCooldown = new FeedbackCooldown();
        this.eraManager = new EraManager(this, configManager, databaseManager);
        this.eraManager.initialize();

        this.catchUpManager = new CatchUpManager(this, configManager, eraManager);
        this.catchUpManager.initialize();

        this.bossBarManager = new BossBarManager(this, configManager, eraManager);
        this.bossBarManager.initialize();

        // 4. Broadcast & Discord Transition Listeners
        this.eraManager.registerListener(new EraTransitionListener() {
            @Override
            public void onEraUnlocked(EraDefinition previousEra, EraDefinition newEra, boolean adminOverride) {
                Component msg = configManager.getMessages().prefixed(
                        "era-unlocked-broadcast",
                        Placeholder.unparsed("era_name", newEra.displayName()),
                        Placeholder.unparsed("description", newEra.description())
                );
                Bukkit.getServer().sendMessage(msg);
            }

            @Override
            public void onMilestoneThresholdReached(
                    EraDefinition era,
                    MilestoneGoal goal,
                    int thresholdPercent,
                    long current,
                    long target
            ) {
                Component msg = configManager.getMessages().prefixed(
                        "milestone-threshold-broadcast",
                        Placeholder.unparsed("goal_name", goal.displayName()),
                        Placeholder.unparsed("threshold", String.valueOf(thresholdPercent))
                );
                Bukkit.getServer().sendMessage(msg);
            }
        });

        DiscordWebhookClient discordClient = new DiscordWebhookClient(this, configManager);
        this.eraManager.registerListener(discordClient);

        // 5. Optional Soft-Hooks (Floodgate & PlaceholderAPI)
        PluginManager pm = getServer().getPluginManager();

        FloodgateHook floodgateHook = null;
        if (pm.isPluginEnabled("floodgate")) {
            floodgateHook = new FloodgateHook(this);
            logger.info("Floodgate detected — Bedrock Cumulus UI enabled.");
        }

        if (pm.isPluginEnabled("PlaceholderAPI")) {
            this.placeholderApiHook = new PlaceholderApiHook(this, eraManager, catchUpManager);
            this.placeholderApiHook.register();
            logger.info("PlaceholderAPI detected — %eraprogression_*% expansion registered.");
        }

        // 6. Cross-Play UI Service
        EraUiService uiService = new EraUiService(configManager, eraManager, catchUpManager, floodgateHook, logger);

        // 7. Register Event Listeners
        pm.registerEvents(new ProgressionGatingListener(this, configManager, eraManager, feedbackCooldown), this);
        pm.registerEvents(new MilestoneTrackingListener(this, configManager, eraManager), this);
        pm.registerEvents(new CatchUpListener(eraManager, catchUpManager, feedbackCooldown), this);
        pm.registerEvents(bossBarManager, this);

        // 8. Register Native Brigadier Commands via Paper LifecycleEvents
        EraCommand eraCommand = new EraCommand(
                this, configManager, eraManager, catchUpManager, bossBarManager, uiService, this::reloadPluginConfig
        );
        this.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
                event.registrar().register(
                        eraCommand.build(),
                        "View SMP era progression, contribute resources, and manage Catch-Up mode"
                )
        );

        logger.info("EraDirector v{} enabled cleanly (Paper/Purpur/Folia ready).", getPluginMeta().getVersion());
    }

    private void reloadPluginConfig() {
        configManager.loadAll();
        eraManager.onConfigReloaded();
        bossBarManager.onConfigReloaded();
    }

    @Override
    public void onDisable() {
        if (placeholderApiHook != null) {
            placeholderApiHook.unregister();
            placeholderApiHook = null;
        }
        if (bossBarManager != null) {
            bossBarManager.shutdown();
        }
        if (catchUpManager != null) {
            catchUpManager.shutdown();
        }
        if (eraManager != null) {
            eraManager.shutdown();
        }
        if (feedbackCooldown != null) {
            feedbackCooldown.clearAll();
        }
        if (databaseManager != null) {
            databaseManager.flushAndClose();
        }
    }
}