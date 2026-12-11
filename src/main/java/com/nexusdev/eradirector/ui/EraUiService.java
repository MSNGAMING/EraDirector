package com.nexusdev.eradirector.ui;

import com.nexusdev.eradirector.config.ConfigManager;
import com.nexusdev.eradirector.integrations.FloodgateHook;
import com.nexusdev.eradirector.managers.CatchUpManager;
import com.nexusdev.eradirector.managers.EraManager;
import com.nexusdev.eradirector.model.EraDefinition;
import com.nexusdev.eradirector.model.EraLockConfig;
import com.nexusdev.eradirector.model.GoalType;
import com.nexusdev.eradirector.model.MilestoneGoal;
import com.nexusdev.eradirector.utils.TimeFormatter;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.entity.Player;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class EraUiService {

    private final ConfigManager configManager;
    private final EraManager eraManager;
    private final CatchUpManager catchUpManager;
    private final FloodgateHook floodgateHook;
    private final Logger logger;
    private final boolean dialogApiAvailable;

    public EraUiService(
            ConfigManager configManager,
            EraManager eraManager,
            CatchUpManager catchUpManager,
            FloodgateHook floodgateHook,
            Logger logger
    ) {
        this.configManager = configManager;
        this.eraManager = eraManager;
        this.catchUpManager = catchUpManager;
        this.floodgateHook = floodgateHook;
        this.logger = logger;
        this.dialogApiAvailable = detectDialogApi();
    }

    private static boolean detectDialogApi() {
        try {
            Class.forName("io.papermc.paper.dialog.Dialog");
            Class.forName("io.papermc.paper.registry.data.dialog.DialogBase");
            return true;
        } catch (ClassNotFoundException | LinkageError ex) {
            return false;
        }
    }

    public void openProgressView(Player player) {
        UUID uuid = player.getUniqueId();

        // 1. Bedrock players via Floodgate Cumulus SimpleForm
        if (floodgateHook != null && floodgateHook.isBedrockPlayer(uuid)) {
            if (openBedrockForm(player)) {
                return;
            }
        }

        // 2. Java players via Native Paper Dialog API
        if (dialogApiAvailable) {
            try {
                openJavaDialog(player);
                return;
            } catch (UnsupportedOperationException | LinkageError ex) {
                logger.warn("Paper Dialog API unavailable on this server build; falling back to MiniMessage UI: {}",
                        ex.getMessage());
            }
        }

        // 3. Universal clickable MiniMessage fallback (pre-Dialog 1.21.x servers)
        sendChatFallback(player);
    }

    private void openJavaDialog(Player player) {
        UUID uuid = player.getUniqueId();
        EraDefinition era = eraManager.getCurrentEra();
        double overallPercent = eraManager.getOverallProgressPercent();
        String timeStr = formatTimeRemaining();

        List<DialogBody> bodies = new ArrayList<>();

        // Overview Header
        StringBuilder overview = new StringBuilder();
        if (!era.description().isBlank()) {
            overview.append("<gray>").append(era.description()).append("</gray>\n\n");
        }
        overview.append("<white>Unlock Mode:</white> <aqua>").append(era.unlockMode().name()).append("</aqua>")
                .append("  <dark_gray>|</dark_gray>  ")
                .append("<white>Progress:</white> <green><bold>")
                .append(TimeFormatter.formatPercent(overallPercent)).append("%</bold></green>")
                .append("  <dark_gray>|</dark_gray>  ")
                .append("<white>Timer:</white> <yellow>").append(timeStr).append("</yellow>\n")
                .append(TimeFormatter.renderMiniMessageBar(overallPercent, 24));
        bodies.add(DialogBody.plainMessage(configManager.getMessages().parse(overview.toString()), 340));

        // Milestones & Personal Cap Section
        if (!eraManager.isFinalEra() && !era.goals().isEmpty()) {
            StringBuilder goalsSb = new StringBuilder("<gold><bold>Era Milestones</bold></gold>\n");
            for (MilestoneGoal goal : era.goals()) {
                long current = eraManager.getGoalProgress(goal.id());
                long target = eraManager.getEffectiveTarget(goal);
                double pct = Math.clamp((current * 100.0) / target, 0.0, 100.0);
                long remainingCap = eraManager.getRemainingPersonalCap(uuid, goal);
                long personalCap = eraManager.getPersonalCap(goal, target);

                goalsSb.append("\n<white>• ").append(goal.displayName()).append("</white> ")
                        .append("<aqua>").append(current).append("/").append(target).append("</aqua> ")
                        .append("<gray>(").append(TimeFormatter.formatPercent(pct)).append("%)</gray>\n")
                        .append("  ").append(TimeFormatter.renderMiniMessageBar(pct, 16))
                        .append("  <dark_gray>Cap left: <yellow>").append(remainingCap)
                        .append("</yellow>/").append(personalCap).append("</dark_gray>");
            }
            bodies.add(DialogBody.plainMessage(configManager.getMessages().parse(goalsSb.toString()), 340));
        }

        // Locked Features Section
        String locksSummary = buildLockedFeaturesSummary(era.locks());
        bodies.add(DialogBody.plainMessage(
                configManager.getMessages().parse("<red><bold>Currently Sealed</bold></red>\n<gray>" + locksSummary + "</gray>"),
                340
        ));

        // Catch-Up Status Section
        bodies.add(DialogBody.plainMessage(
                configManager.getMessages().parse(buildCatchUpMiniMessage(uuid)),
                340
        ));

        // Action Buttons (stateless ClickEvent.runCommand -> zero callback leaks, Folia-safe)
        List<ActionButton> actions = new ArrayList<>();
        if (!eraManager.isFinalEra() && hasItemContributionGoal(era)) {
            actions.add(ActionButton.builder(Component.text("Contribute Hand", NamedTextColor.GREEN))
                    .tooltip(Component.text("Donate matching items from your main hand", NamedTextColor.GRAY))
                    .action(DialogAction.staticAction(ClickEvent.runCommand("/era contribute hand")))
                    .build());
            actions.add(ActionButton.builder(Component.text("Contribute All", NamedTextColor.AQUA))
                    .tooltip(Component.text("Donate all matching items from your inventory", NamedTextColor.GRAY))
                    .action(DialogAction.staticAction(ClickEvent.runCommand("/era contribute all")))
                    .build());
        }
        if (catchUpManager.canClaimCurrentKit(uuid)) {
            actions.add(ActionButton.builder(Component.text("Claim Catch-Up Kit", NamedTextColor.GOLD))
                    .tooltip(Component.text("Claim your one-time Catch-Up kit for this era", NamedTextColor.GRAY))
                    .action(DialogAction.staticAction(ClickEvent.runCommand("/era claim")))
                    .build());
        }
        actions.add(ActionButton.builder(Component.text("Toggle BossBar", NamedTextColor.YELLOW))
                .tooltip(Component.text("Show or hide the live era progression BossBar", NamedTextColor.GRAY))
                .action(DialogAction.staticAction(ClickEvent.runCommand("/era bossbar")))
                .build());

        ActionButton closeButton = ActionButton.builder(Component.text("Close", NamedTextColor.RED))
                .build();

        Dialog dialog = Dialog.create(builder -> builder.empty()
                .base(DialogBase.builder(
                                Component.text(era.displayName(), NamedTextColor.GOLD, TextDecoration.BOLD))
                        .body(bodies)
                        .afterAction(DialogBase.DialogAfterAction.CLOSE)
                        .build())
                .type(DialogType.multiAction(actions, closeButton, 2))
        );

        player.showDialog(dialog);
    }

    private boolean openBedrockForm(Player player) {
        UUID uuid = player.getUniqueId();
        EraDefinition era = eraManager.getCurrentEra();
        double overallPercent = eraManager.getOverallProgressPercent();

        StringBuilder content = new StringBuilder();
        if (!era.description().isBlank()) {
            content.append(era.description()).append("\n\n");
        }
        content.append("Progress: ").append(TimeFormatter.formatPercent(overallPercent)).append("% ")
                .append(TimeFormatter.renderPlainBar(overallPercent, 14)).append("\n")
                .append("Timer: ").append(formatTimeRemaining()).append("\n\n");

        if (!eraManager.isFinalEra() && !era.goals().isEmpty()) {
            content.append("=== Milestones ===\n");
            for (MilestoneGoal goal : era.goals()) {
                long current = eraManager.getGoalProgress(goal.id());
                long target = eraManager.getEffectiveTarget(goal);
                long capLeft = eraManager.getRemainingPersonalCap(uuid, goal);
                content.append("- ").append(goal.displayName()).append(": ")
                        .append(current).append("/").append(target)
                        .append(" (Cap left: ").append(capLeft).append(")\n");
            }
            content.append("\n");
        }

        content.append("=== Sealed Features ===\n")
                .append(buildLockedFeaturesSummary(era.locks())).append("\n\n")
                .append("=== Catch-Up Status ===\n")
                .append(buildCatchUpPlainText(uuid));

        List<FloodgateHook.FormAction> actions = new ArrayList<>();
        if (!eraManager.isFinalEra() && hasItemContributionGoal(era)) {
            actions.add(new FloodgateHook.FormAction("Contribute Hand", "era contribute hand"));
            actions.add(new FloodgateHook.FormAction("Contribute All", "era contribute all"));
        }
        if (catchUpManager.canClaimCurrentKit(uuid)) {
            actions.add(new FloodgateHook.FormAction("Claim Catch-Up Kit", "era claim"));
        }
        actions.add(new FloodgateHook.FormAction("Toggle BossBar", "era bossbar"));
        actions.add(new FloodgateHook.FormAction("Close", ""));

        return floodgateHook.sendEraForm(player, era.displayName(), content.toString(), actions);
    }

    private void sendChatFallback(Player player) {
        UUID uuid = player.getUniqueId();
        EraDefinition era = eraManager.getCurrentEra();
        double overallPercent = eraManager.getOverallProgressPercent();

        StringBuilder sb = new StringBuilder();
        sb.append("<dark_gray><st>                                        </st></dark_gray>\n")
                .append("<gold><bold>").append(era.displayName()).append("</bold></gold> ")
                .append("<dark_gray>|</dark_gray> <green>").append(TimeFormatter.formatPercent(overallPercent)).append("%</green> ")
                .append("<dark_gray>|</dark_gray> <yellow>").append(formatTimeRemaining()).append("</yellow>\n")
                .append(TimeFormatter.renderMiniMessageBar(overallPercent, 24)).append("\n");

        if (!era.description().isBlank()) {
            sb.append("<gray>").append(era.description()).append("</gray>\n");
        }

        if (!eraManager.isFinalEra() && !era.goals().isEmpty()) {
            sb.append("\n<gold><bold>Milestones:</bold></gold>\n");
            for (MilestoneGoal goal : era.goals()) {
                long current = eraManager.getGoalProgress(goal.id());
                long target = eraManager.getEffectiveTarget(goal);
                double pct = Math.clamp((current * 100.0) / target, 0.0, 100.0);
                long capLeft = eraManager.getRemainingPersonalCap(uuid, goal);
                sb.append("<white>• ").append(goal.displayName()).append(":</white> ")
                        .append("<aqua>").append(current).append("/").append(target).append("</aqua> ")
                        .append(TimeFormatter.renderMiniMessageBar(pct, 12))
                        .append(" <gray>(Cap left: <yellow>").append(capLeft).append("</yellow>)</gray>\n");
            }
        }

        sb.append("\n<red><bold>Sealed:</bold></red> <gray>").append(buildLockedFeaturesSummary(era.locks())).append("</gray>\n")
                .append(buildCatchUpMiniMessage(uuid)).append("\n\n");

        if (!eraManager.isFinalEra() && hasItemContributionGoal(era)) {
            sb.append("<click:run_command:'/era contribute hand'><green><bold>[Contribute Hand]</bold></green></click>  ")
                    .append("<click:run_command:'/era contribute all'><aqua><bold>[Contribute All]</bold></aqua></click>  ");
        }
        if (catchUpManager.canClaimCurrentKit(uuid)) {
            sb.append("<click:run_command:'/era claim'><gold><bold>[Claim Kit]</bold></gold></click>  ");
        }
        sb.append("<click:run_command:'/era bossbar'><yellow><bold>[Toggle BossBar]</bold></yellow></click>\n")
                .append("<dark_gray><st>                                        </st></dark_gray>");

        player.sendMessage(configManager.getMessages().parse(sb.toString()));
    }

    private String buildCatchUpMiniMessage(UUID uuid) {
        if (!configManager.isCatchUpEnabled()
                || eraManager.getCurrentEraIndex() < configManager.getCatchUpMinEraIndex()) {
            return "<gold><bold>Catch-Up Director</bold></gold>\n<gray>Inactive in this era.</gray>";
        }
        if (!catchUpManager.isCatchUpActive(uuid)) {
            return "<gold><bold>Catch-Up Director</bold></gold>\n<green>Graduated — playing at standard SMP rates.</green>";
        }
        String xp = String.format(Locale.US, "%.2fx", catchUpManager.getXpMultiplier(uuid));
        String hrs = String.format(Locale.US, "%.1fh", catchUpManager.getRemainingCatchUpHours(uuid));
        String kitStatus = catchUpManager.canClaimCurrentKit(uuid)
                ? "<gold>Kit Ready (/era claim)</gold>"
                : "<gray>Kit Claimed / None</gray>";

        return "<gold><bold>Catch-Up Director: ACTIVE</bold></gold>\n"
                + "<white>XP Boost:</white> <green>" + xp + "</green>  <dark_gray>|</dark_gray>  "
                + "<white>Anvil/Enchant Discount:</white> <aqua>"
                + configManager.getCatchUpAnvilDiscountPercent() + "% / "
                + configManager.getCatchUpEnchantDiscountPercent() + "%</aqua>\n"
                + "<white>Remaining Window:</white> <yellow>" + hrs + "</yellow>  <dark_gray>|</dark_gray>  " + kitStatus;
    }

    private String buildCatchUpPlainText(UUID uuid) {
        if (!configManager.isCatchUpEnabled()
                || eraManager.getCurrentEraIndex() < configManager.getCatchUpMinEraIndex()) {
            return "Inactive in this era.";
        }
        if (!catchUpManager.isCatchUpActive(uuid)) {
            return "Graduated — playing at standard SMP rates.";
        }
        return String.format(
                Locale.US,
                "ACTIVE | XP Boost: %.2fx | Discounts: %d%% Anvil / %d%% Enchant | Remaining: %.1fh",
                catchUpManager.getXpMultiplier(uuid),
                configManager.getCatchUpAnvilDiscountPercent(),
                configManager.getCatchUpEnchantDiscountPercent(),
                catchUpManager.getRemainingCatchUpHours(uuid)
        );
    }

    private String buildLockedFeaturesSummary(EraLockConfig locks) {
        List<String> parts = new ArrayList<>();
        if (!locks.lockedDimensions().isEmpty()) {
            String dims = locks.lockedDimensions().stream()
                    .map(env -> switch (env) {
                        case NETHER -> "Nether";
                        case THE_END -> "The End";
                        default -> env.name();
                    })
                    .sorted()
                    .reduce((a, b) -> a + ", " + b)
                    .orElse("");
            parts.add("Dimensions: " + dims);
        }
        if (locks.lockEndPortalFrames()) {
            parts.add("End Portal Frames");
        }
        if (!locks.lockedCraftingMaterials().isEmpty()) {
            parts.add(locks.lockedCraftingMaterials().size() + " Crafting Recipes");
        }
        if (!locks.lockedSmithingMaterials().isEmpty()) {
            parts.add(locks.lockedSmithingMaterials().size() + " Smithing Upgrades");
        }
        if (!locks.lockedVillagerTradeMaterials().isEmpty() || !locks.lockedVillagerTradeEnchantments().isEmpty()) {
            parts.add("Restricted Villager Trades");
        }
        if (locks.maxEnchantLevel() > 0 || locks.maxEnchantTier() > 0) {
            parts.add("Enchant Cap (Lv " + locks.maxEnchantLevel() + " / Tier " + locks.maxEnchantTier() + ")");
        }
        return parts.isEmpty() ? "Nothing sealed — full progression unlocked!" : String.join(" • ", parts);
    }

    private String formatTimeRemaining() {
        if (eraManager.isFinalEra()) {
            return "Final Era";
        }
        long remainingMs = eraManager.getTimeRemainingMillis();
        return remainingMs < 0L ? "Milestone only" : TimeFormatter.formatDurationMillis(remainingMs);
    }

    private static boolean hasItemContributionGoal(EraDefinition era) {
        return era.goals().stream().anyMatch(g -> g.type() == GoalType.ITEM_CONTRIBUTION);
    }
}