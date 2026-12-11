package com.nexusdev.eradirector.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.nexusdev.eradirector.config.ConfigManager;
import com.nexusdev.eradirector.managers.BossBarManager;
import com.nexusdev.eradirector.managers.CatchUpManager;
import com.nexusdev.eradirector.managers.EraManager;
import com.nexusdev.eradirector.model.ContributionResult;
import com.nexusdev.eradirector.model.EraDefinition;
import com.nexusdev.eradirector.model.GoalType;
import com.nexusdev.eradirector.model.MilestoneGoal;
import com.nexusdev.eradirector.model.PlayerProfile;
import com.nexusdev.eradirector.ui.EraUiService;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;
import io.papermc.paper.command.brigadier.argument.resolvers.selector.PlayerSelectorArgumentResolver;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemEnchantments;
import io.papermc.paper.datacomponent.item.ItemLore;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.Plugin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class EraCommand {

    private final Plugin plugin;
    private final ConfigManager configManager;
    private final EraManager eraManager;
    private final CatchUpManager catchUpManager;
    private final BossBarManager bossBarManager;
    private final EraUiService uiService;
    private final Runnable reloadCallback;

    public EraCommand(
            Plugin plugin,
            ConfigManager configManager,
            EraManager eraManager,
            CatchUpManager catchUpManager,
            BossBarManager bossBarManager,
            EraUiService uiService,
            Runnable reloadCallback
    ) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.eraManager = eraManager;
        this.catchUpManager = catchUpManager;
        this.bossBarManager = bossBarManager;
        this.uiService = uiService;
        this.reloadCallback = reloadCallback;
    }

    public LiteralCommandNode<CommandSourceStack> build() {
        return Commands.literal("era")
                .requires(source -> source.getSender().hasPermission("eraprogression.use"))
                .executes(this::executeOpenUi)

                .then(Commands.literal("contribute")
                        .executes(ctx -> executeContribute(ctx, false))
                        .then(Commands.literal("hand")
                                .executes(ctx -> executeContribute(ctx, false)))
                        .then(Commands.literal("all")
                                .executes(ctx -> executeContribute(ctx, true))))

                .then(Commands.literal("claim")
                        .executes(this::executeClaim))

                .then(Commands.literal("bossbar")
                        .executes(this::executeToggleBossBar))

                .then(Commands.literal("admin")
                        .requires(source -> source.getSender().hasPermission("eraprogression.admin"))
                        .then(Commands.literal("advance")
                                .executes(this::executeAdminAdvance))
                        .then(Commands.literal("set")
                                .then(Commands.argument("eraId", StringArgumentType.word())
                                        .suggests((ctx, builder) -> {
                                            String input = builder.getRemainingLowerCase();
                                            for (EraDefinition era : configManager.getEras()) {
                                                if (era.id().toLowerCase(Locale.ROOT).startsWith(input)) {
                                                    builder.suggest(era.id());
                                                }
                                            }
                                            return builder.buildFuture();
                                        })
                                        .executes(this::executeAdminSet)))
                        .then(Commands.literal("addprogress")
                                .then(Commands.argument("goalId", StringArgumentType.word())
                                        .suggests((ctx, builder) -> {
                                            String input = builder.getRemainingLowerCase();
                                            for (MilestoneGoal goal : eraManager.getCurrentEra().goals()) {
                                                if (goal.id().toLowerCase(Locale.ROOT).startsWith(input)) {
                                                    builder.suggest(goal.id());
                                                }
                                            }
                                            return builder.buildFuture();
                                        })
                                        .then(Commands.argument("amount", LongArgumentType.longArg(1L))
                                                .executes(this::executeAdminAddProgress))))
                        .then(Commands.literal("reload")
                                .executes(this::executeAdminReload))
                        .then(Commands.literal("debug")
                                .then(Commands.argument("player", ArgumentTypes.player())
                                        .executes(this::executeAdminDebug))))
                .build();
    }

    // =========================================================================
    // Player Subcommands
    // =========================================================================

    private int executeOpenUi(CommandContext<CommandSourceStack> ctx) {
        Player player = requirePlayer(ctx.getSource().getSender());
        if (player == null) {
            return Command.SINGLE_SUCCESS;
        }
        player.getScheduler().run(plugin, task -> {
            if (player.isOnline()) {
                uiService.openProgressView(player);
            }
        }, null);
        return Command.SINGLE_SUCCESS;
    }

    private int executeClaim(CommandContext<CommandSourceStack> ctx) {
        Player player = requirePlayer(ctx.getSource().getSender());
        if (player == null) {
            return Command.SINGLE_SUCCESS;
        }
        catchUpManager.claimCatchUpKit(player);
        return Command.SINGLE_SUCCESS;
    }

    private int executeToggleBossBar(CommandContext<CommandSourceStack> ctx) {
        Player player = requirePlayer(ctx.getSource().getSender());
        if (player == null) {
            return Command.SINGLE_SUCCESS;
        }
        bossBarManager.toggleForPlayer(player);
        return Command.SINGLE_SUCCESS;
    }

    private int executeContribute(CommandContext<CommandSourceStack> ctx, boolean allInventory) {
        Player player = requirePlayer(ctx.getSource().getSender());
        if (player == null) {
            return Command.SINGLE_SUCCESS;
        }

        player.getScheduler().run(plugin, task -> {
            if (!player.isOnline()) {
                return;
            }
            if (eraManager.isFinalEra()) {
                player.sendMessage(configManager.getMessages().prefixed("contribute-final-era"));
                return;
            }

            EraDefinition era = eraManager.getCurrentEra();
            List<MilestoneGoal> itemGoals = era.goals().stream()
                    .filter(g -> g.type() == GoalType.ITEM_CONTRIBUTION)
                    .toList();

            if (itemGoals.isEmpty()) {
                player.sendMessage(configManager.getMessages().prefixed("contribute-none-matching"));
                return;
            }

            if (!allInventory) {
                contributeFromHand(player, itemGoals);
            } else {
                contributeFromInventory(player, itemGoals);
            }
        }, null);

        return Command.SINGLE_SUCCESS;
    }

    private void contributeFromHand(Player player, List<MilestoneGoal> itemGoals) {
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (!isPlainVanillaItem(hand)) {
            player.sendMessage(configManager.getMessages().prefixed("contribute-none-matching"));
            return;
        }

        Material donatedType = hand.getType();
        MilestoneGoal matchedGoal = findMatchingGoal(itemGoals, donatedType);
        if (matchedGoal == null) {
            player.sendMessage(configManager.getMessages().prefixed("contribute-none-matching"));
            return;
        }

        ContributionResult result = eraManager.recordContribution(
                player.getUniqueId(), matchedGoal.id(), hand.getAmount()
        );

        if (result.isAccepted()) {
            int accepted = (int) result.acceptedAmount();
            int remaining = hand.getAmount() - accepted;
            player.getInventory().setItemInMainHand(remaining <= 0 ? null : hand.asQuantity(remaining));
            sendContributionSuccess(player, donatedType, result);
        } else {
            sendContributionFailure(player, result);
        }
    }

    private void contributeFromInventory(Player player, List<MilestoneGoal> itemGoals) {
        PlayerInventory inv = player.getInventory();
        ItemStack[] contents = inv.getStorageContents();

        Map<MilestoneGoal, Map<Material, Integer>> matchedCounts = new LinkedHashMap<>();
        for (ItemStack stack : contents) {
            if (!isPlainVanillaItem(stack)) {
                continue;
            }
            MilestoneGoal goal = findMatchingGoal(itemGoals, stack.getType());
            if (goal != null) {
                matchedCounts
                        .computeIfAbsent(goal, k -> new LinkedHashMap<>())
                        .merge(stack.getType(), stack.getAmount(), Integer::sum);
            }
        }

        if (matchedCounts.isEmpty()) {
            player.sendMessage(configManager.getMessages().prefixed("contribute-none-matching"));
            return;
        }

        boolean anyAccepted = false;
        ContributionResult lastFailure = null;

        for (Map.Entry<MilestoneGoal, Map<Material, Integer>> goalEntry : matchedCounts.entrySet()) {
            MilestoneGoal goal = goalEntry.getKey();
            for (Map.Entry<Material, Integer> matEntry : goalEntry.getValue().entrySet()) {
                Material material = matEntry.getKey();
                int available = matEntry.getValue();

                ContributionResult result = eraManager.recordContribution(
                        player.getUniqueId(), goal.id(), available
                );

                if (result.isAccepted()) {
                    removeExactPlainMaterial(inv, material, (int) result.acceptedAmount());
                    sendContributionSuccess(player, material, result);
                    anyAccepted = true;
                    if (result.triggeredEraUnlock()) {
                        return;
                    }
                } else {
                    lastFailure = result;
                }
            }
        }

        if (!anyAccepted && lastFailure != null) {
            sendContributionFailure(player, lastFailure);
        }
    }

    private static void removeExactPlainMaterial(PlayerInventory inv, Material material, int toRemove) {
        int remaining = toRemove;
        ItemStack[] contents = inv.getStorageContents();
        for (int i = 0; i < contents.length && remaining > 0; i++) {
            ItemStack slot = contents[i];
            if (slot == null || slot.getType() != material || !isPlainVanillaItem(slot)) {
                continue;
            }
            int take = Math.min(slot.getAmount(), remaining);
            int left = slot.getAmount() - take;
            contents[i] = left <= 0 ? null : slot.asQuantity(left);
            remaining -= take;
        }
        inv.setStorageContents(contents);
    }

    /**
     * Rejects custom-named, lored, enchanted, custom-model, or plugin-PDC items so /era contribute
     * never destroys custom currencies or special SMP items.
     */
    private static boolean isPlainVanillaItem(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) {
            return false;
        }
        if (stack.hasData(DataComponentTypes.CUSTOM_NAME)
                || stack.hasData(DataComponentTypes.CUSTOM_MODEL_DATA)) {
            return false;
        }
        if (!stack.getPersistentDataContainer().getKeys().isEmpty()) {
            return false;
        }
        ItemLore lore = stack.getData(DataComponentTypes.LORE);
        if (lore != null && !lore.lines().isEmpty()) {
            return false;
        }
        ItemEnchantments applied = stack.getData(DataComponentTypes.ENCHANTMENTS);
        if (applied != null && !applied.enchantments().isEmpty()) {
            return false;
        }
        ItemEnchantments stored = stack.getData(DataComponentTypes.STORED_ENCHANTMENTS);
        return stored == null || stored.enchantments().isEmpty();
    }

    private static MilestoneGoal findMatchingGoal(List<MilestoneGoal> goals, Material material) {
        String key = material.name();
        for (MilestoneGoal goal : goals) {
            if (goal.matchesKey(key)) {
                return goal;
            }
        }
        return null;
    }

    private void sendContributionSuccess(Player player, Material material, ContributionResult result) {
        player.sendMessage(configManager.getMessages().prefixed(
                "contribute-success",
                Placeholder.unparsed("amount", String.valueOf(result.acceptedAmount())),
                Placeholder.unparsed("item", formatMaterial(material)),
                Placeholder.unparsed("goal_name", result.goal().displayName()),
                Placeholder.unparsed("current", String.valueOf(result.newGlobalTotal())),
                Placeholder.unparsed("target", String.valueOf(result.effectiveTarget())),
                Placeholder.unparsed("cap_left", String.valueOf(result.remainingPersonalCap()))
        ));
    }

    private void sendContributionFailure(Player player, ContributionResult result) {
        switch (result.status()) {
            case PERSONAL_CAP_REACHED -> player.sendMessage(configManager.getMessages().prefixed(
                    "contribute-cap-reached",
                    Placeholder.unparsed("goal_name", result.goal().displayName()),
                    Placeholder.unparsed("cap", String.valueOf(result.personalCap()))
            ));
            case GOAL_ALREADY_COMPLETE -> player.sendMessage(configManager.getMessages().prefixed(
                    "contribute-goal-complete",
                    Placeholder.unparsed("goal_name", result.goal().displayName())
            ));
            case FINAL_ERA -> player.sendMessage(configManager.getMessages().prefixed("contribute-final-era"));
            default -> player.sendMessage(configManager.getMessages().prefixed("contribute-none-matching"));
        }
    }

    // =========================================================================
    // Admin Subcommands
    // =========================================================================

    private int executeAdminAdvance(CommandContext<CommandSourceStack> ctx) {
        CommandSender sender = ctx.getSource().getSender();
        Optional<EraDefinition> nextOpt = eraManager.advanceEra(true);
        if (nextOpt.isEmpty()) {
            sender.sendMessage(configManager.getMessages().prefixed("admin-already-final"));
            return Command.SINGLE_SUCCESS;
        }
        EraDefinition next = nextOpt.get();
        sender.sendMessage(configManager.getMessages().prefixed(
                "admin-era-set",
                Placeholder.unparsed("era_name", next.displayName()),
                Placeholder.unparsed("era_id", next.id())
        ));
        return Command.SINGLE_SUCCESS;
    }

    private int executeAdminSet(CommandContext<CommandSourceStack> ctx) {
        CommandSender sender = ctx.getSource().getSender();
        String eraId = StringArgumentType.getString(ctx, "eraId");
        Optional<EraDefinition> setOpt = eraManager.setEra(eraId, true);
        if (setOpt.isEmpty()) {
            sender.sendMessage(configManager.getMessages().prefixed(
                    "admin-era-not-found",
                    Placeholder.unparsed("era_id", eraId)
            ));
            return Command.SINGLE_SUCCESS;
        }
        EraDefinition era = setOpt.get();
        sender.sendMessage(configManager.getMessages().prefixed(
                "admin-era-set",
                Placeholder.unparsed("era_name", era.displayName()),
                Placeholder.unparsed("era_id", era.id())
        ));
        return Command.SINGLE_SUCCESS;
    }

    private int executeAdminAddProgress(CommandContext<CommandSourceStack> ctx) {
        CommandSender sender = ctx.getSource().getSender();
        String goalId = StringArgumentType.getString(ctx, "goalId");
        long amount = LongArgumentType.getLong(ctx, "amount");

        ContributionResult result = eraManager.adminAddProgress(goalId, amount);
        if (result.status() == ContributionResult.Status.GOAL_NOT_FOUND) {
            sender.sendMessage(configManager.getMessages().prefixed(
                    "admin-goal-not-found",
                    Placeholder.unparsed("goal_id", goalId)
            ));
            return Command.SINGLE_SUCCESS;
        }

        sender.sendMessage(configManager.getMessages().prefixed(
                "admin-progress-added",
                Placeholder.unparsed("amount", String.valueOf(result.acceptedAmount())),
                Placeholder.unparsed("goal_id", result.goal().id()),
                Placeholder.unparsed("current", String.valueOf(result.newGlobalTotal())),
                Placeholder.unparsed("target", String.valueOf(result.effectiveTarget()))
        ));
        return Command.SINGLE_SUCCESS;
    }

    private int executeAdminReload(CommandContext<CommandSourceStack> ctx) {
        reloadCallback.run();
        ctx.getSource().getSender().sendMessage(configManager.getMessages().prefixed("reloaded"));
        return Command.SINGLE_SUCCESS;
    }

    private int executeAdminDebug(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        CommandSender sender = ctx.getSource().getSender();
        PlayerSelectorArgumentResolver resolver = ctx.getArgument("player", PlayerSelectorArgumentResolver.class);
        List<Player> targets = resolver.resolve(ctx.getSource());
        if (targets.isEmpty()) {
            sender.sendMessage(configManager.getMessages().parse("<red>No matching online player found.</red>"));
            return Command.SINGLE_SUCCESS;
        }

        Player target = targets.getFirst();
        UUID uuid = target.getUniqueId();
        Optional<PlayerProfile> profileOpt = eraManager.getOnlineProfile(uuid);

        EraDefinition era = eraManager.getCurrentEra();
        StringBuilder sb = new StringBuilder();
        sb.append("<gold><bold>EraDirector Debug — ").append(target.getName()).append("</bold></gold>\n")
                .append("<gray>UUID:</gray> <white>").append(uuid).append("</white>\n")
                .append("<gray>Active Era:</gray> <yellow>").append(era.id())
                .append(" (index ").append(era.index()).append(")</yellow>\n")
                .append("<gray>Active Players Snapshot:</gray> <aqua>")
                .append(eraManager.getEraState().activePlayersSnapshot()).append("</aqua>\n");

        if (profileOpt.isPresent()) {
            PlayerProfile p = profileOpt.get();
            sb.append("<gray>Tracked Playtime:</gray> <white>")
                    .append(String.format(Locale.US, "%.2f hours (%ds)", p.getPlaytimeHours(), p.getPlaytimeSeconds()))
                    .append("</white>\n")
                    .append("<gray>Catch-Up Active:</gray> <aqua>").append(catchUpManager.isCatchUpActive(uuid))
                    .append("</aqua> <gray>(Graduated: ").append(p.isCatchupGraduated()).append(")</gray>\n")
                    .append("<gray>XP Multiplier:</gray> <green>")
                    .append(String.format(Locale.US, "%.2fx", catchUpManager.getXpMultiplier(uuid))).append("</green>\n")
                    .append("<gray>BossBar Enabled:</gray> <white>").append(p.isBossbarEnabled()).append("</white>\n")
                    .append("<gray>Claimed Kits:</gray> <white>")
                    .append(p.getClaimedKitsSnapshot().isEmpty() ? "None" : String.join(", ", p.getClaimedKitsSnapshot()))
                    .append("</white>");
        } else {
            sb.append("<red>Profile not yet loaded in memory cache.</red>");
        }

        sender.sendMessage(configManager.getMessages().parse(sb.toString()));
        return Command.SINGLE_SUCCESS;
    }

    private Player requirePlayer(CommandSender sender) {
        if (sender instanceof Player player) {
            return player;
        }
        sender.sendMessage(configManager.getMessages().prefixed("player-only"));
        return null;
    }

    private static String formatMaterial(Material material) {
        String[] parts = material.name().toLowerCase(Locale.ROOT).split("_");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            if (!parts[i].isEmpty()) {
                sb.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
            }
        }
        return sb.toString();
    }
}