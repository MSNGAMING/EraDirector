package com.nexusdev.eradirector.listeners;

import com.nexusdev.eradirector.config.ConfigManager;
import com.nexusdev.eradirector.managers.EraManager;
import com.nexusdev.eradirector.model.EraDefinition;
import com.nexusdev.eradirector.utils.FeedbackCooldown;
import com.nexusdev.eradirector.utils.TimeFormatter;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemEnchantments;
import io.papermc.paper.event.entity.EntityPortalReadyEvent;
import io.papermc.paper.event.player.PlayerTradeEvent;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.PortalType;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.EndPortalFrame;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.enchantments.EnchantmentOffer;
import org.bukkit.entity.Entity;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.CrafterCraftEvent;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.event.enchantment.PrepareItemEnchantEvent;
import org.bukkit.event.entity.EntityPortalEnterEvent;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.inventory.PrepareSmithingEvent;
import org.bukkit.event.inventory.SmithItemEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.inventory.AnvilInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantInventory;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.plugin.Plugin;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public final class ProgressionGatingListener implements Listener {

    private final Plugin plugin;
    private final ConfigManager configManager;
    private final EraManager eraManager;
    private final FeedbackCooldown feedbackCooldown;

    public ProgressionGatingListener(
            Plugin plugin,
            ConfigManager configManager,
            EraManager eraManager,
            FeedbackCooldown feedbackCooldown
    ) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.eraManager = eraManager;
        this.feedbackCooldown = feedbackCooldown;
    }

    // =========================================================================
    // 1. Dimension, Portal & Warp Gating (Folia + Paper + Purpur exploit-proof)
    // =========================================================================

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityPortalEnter(EntityPortalEnterEvent event) {
        World.Environment fromEnv = event.getLocation().getWorld().getEnvironment();
        World.Environment targetEnv = inferTargetEnvironment(fromEnv, event.getPortalType());
        if (targetEnv != null && eraManager.isDimensionLocked(targetEnv)) {
            event.setCancelled(true);
            notifyEntityOrRider(event.getEntity(), formatDimensionName(targetEnv) + " travel is sealed");
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityPortalReady(EntityPortalReadyEvent event) {
        World targetWorld = event.getTargetWorld();
        World.Environment targetEnv = targetWorld != null
                ? targetWorld.getEnvironment()
                : inferTargetEnvironment(event.getEntity().getWorld().getEnvironment(), event.getPortalType());

        if (targetEnv != null && eraManager.isDimensionLocked(targetEnv)) {
            event.setCancelled(true);
            notifyEntityOrRider(event.getEntity(), formatDimensionName(targetEnv) + " travel is sealed");
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerPortal(PlayerPortalEvent event) {
        World.Environment targetEnv = resolveTargetEnvironment(event.getFrom(), event.getTo(), event.getCause());
        if (targetEnv != null && eraManager.isDimensionLocked(targetEnv)) {
            event.setCancelled(true);
            event.setCanCreatePortal(false);
            sendBlockedFeedback(event.getPlayer(), formatDimensionName(targetEnv) + " travel is sealed");
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityPortal(EntityPortalEvent event) {
        World.Environment targetEnv = resolveEntityTargetEnvironment(
                event.getFrom(), event.getTo(), event.getPortalType()
        );
        if (targetEnv != null && eraManager.isDimensionLocked(targetEnv)) {
            event.setCancelled(true);
            event.setCanCreatePortal(false);
            notifyEntityOrRider(event.getEntity(), formatDimensionName(targetEnv) + " travel is sealed");
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPortalCreate(PortalCreateEvent event) {
        if (event.getReason() == PortalCreateEvent.CreateReason.FIRE
                && eraManager.isDimensionLocked(World.Environment.NETHER)) {
            event.setCancelled(true);
            if (event.getEntity() instanceof Player player) {
                sendBlockedFeedback(player, "Igniting Nether Portals is sealed");
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        if (event instanceof PlayerPortalEvent) {
            return;
        }
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null || to.getWorld() == null || from.getWorld() == null) {
            return;
        }
        World.Environment fromEnv = from.getWorld().getEnvironment();
        World.Environment toEnv = to.getWorld().getEnvironment();
        if (fromEnv != toEnv
                && eraManager.isDimensionLocked(toEnv)
                && !event.getPlayer().hasPermission("eraprogression.admin")) {
            event.setCancelled(true);
            sendBlockedFeedback(event.getPlayer(), formatDimensionName(toEnv) + " travel is sealed");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        World.Environment currentEnv = player.getWorld().getEnvironment();
        if (!eraManager.isDimensionLocked(currentEnv) || player.hasPermission("eraprogression.admin")) {
            return;
        }
        World safeWorld = findUnlockedWorld();
        if (safeWorld != null) {
            player.teleportAsync(safeWorld.getSpawnLocation());
            sendBlockedFeedback(player, formatDimensionName(currentEnv) + " travel is sealed");
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEndPortalFrameInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || !eraManager.isEndPortalFramesLocked()) {
            return;
        }
        Block clicked = event.getClickedBlock();
        ItemStack held = event.getItem();
        if (clicked == null || clicked.getType() != Material.END_PORTAL_FRAME) {
            return;
        }
        if (held == null || held.getType() != Material.ENDER_EYE) {
            return;
        }
        if (clicked.getBlockData() instanceof EndPortalFrame frame && !frame.hasEye()) {
            event.setCancelled(true);
            sendBlockedFeedback(event.getPlayer(), "Activating End Portal Frames is sealed");
        }
    }

    // =========================================================================
    // 2. Crafting, 1.21+ Redstone Crafter & Smithing Gating
    // =========================================================================

    @EventHandler(priority = EventPriority.HIGH)
    public void onPrepareCraft(PrepareItemCraftEvent event) {
        ItemStack result = event.getInventory().getResult();
        if (result == null || result.getType().isAir()) {
            return;
        }
        if (eraManager.isCraftingLocked(result.getType())) {
            event.getInventory().setResult(null);
            String reason = "Crafting " + formatMaterialName(result.getType()) + " is locked";
            for (HumanEntity viewer : event.getViewers()) {
                if (viewer instanceof Player player) {
                    sendBlockedFeedback(player, reason);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCraftItem(CraftItemEvent event) {
        ItemStack recipeResult = event.getRecipe().getResult();
        ItemStack currentItem = event.getCurrentItem();

        Material lockedMat = null;
        if (eraManager.isCraftingLocked(recipeResult.getType())) {
            lockedMat = recipeResult.getType();
        } else if (currentItem != null && eraManager.isCraftingLocked(currentItem.getType())) {
            lockedMat = currentItem.getType();
        }

        if (lockedMat != null) {
            event.setCancelled(true);
            if (event.getWhoClicked() instanceof Player player) {
                sendBlockedFeedback(player, "Crafting " + formatMaterialName(lockedMat) + " is locked");
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCrafterCraft(CrafterCraftEvent event) {
        ItemStack result = event.getResult();
        if (eraManager.isCraftingLocked(result.getType())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPrepareSmithing(PrepareSmithingEvent event) {
        ItemStack result = event.getResult();
        if (result == null || result.getType().isAir()) {
            return;
        }
        if (eraManager.isSmithingLocked(result.getType())) {
            event.setResult(null);
            String reason = "Smithing " + formatMaterialName(result.getType()) + " is locked";
            for (HumanEntity viewer : event.getViewers()) {
                if (viewer instanceof Player player) {
                    sendBlockedFeedback(player, reason);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSmithItem(SmithItemEvent event) {
        ItemStack result = event.getInventory().getResult();
        ItemStack clicked = event.getCurrentItem();

        Material lockedMat = null;
        if (result != null && eraManager.isSmithingLocked(result.getType())) {
            lockedMat = result.getType();
        } else if (clicked != null && eraManager.isSmithingLocked(clicked.getType())) {
            lockedMat = clicked.getType();
        }

        if (lockedMat != null) {
            event.setCancelled(true);
            if (event.getWhoClicked() instanceof Player player) {
                sendBlockedFeedback(player, "Smithing " + formatMaterialName(lockedMat) + " is locked");
            }
        }
    }

    // =========================================================================
    // 3. Villager Trading Gating (Non-Destructive: Never Bricks Villagers)
    // =========================================================================

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerTrade(PlayerTradeEvent event) {
        ItemStack result = event.getTrade().getResult();
        String lockedReason = findLockedTradeReason(result);
        if (lockedReason != null) {
            event.setCancelled(true);
            sendBlockedFeedback(event.getPlayer(), lockedReason);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMerchantInventoryClick(InventoryClickEvent event) {
        if (!(event.getInventory() instanceof MerchantInventory merchantInv)) {
            return;
        }
        if (event.getSlotType() != InventoryType.SlotType.RESULT) {
            return;
        }

        MerchantRecipe selected = merchantInv.getSelectedRecipe();
        ItemStack result = selected != null ? selected.getResult() : event.getCurrentItem();
        if (result == null || result.getType().isAir()) {
            return;
        }

        String lockedReason = findLockedTradeReason(result);
        if (lockedReason != null) {
            event.setCancelled(true);
            if (event.getWhoClicked() instanceof Player player) {
                sendBlockedFeedback(player, lockedReason);
            }
        }
    }

    private String findLockedTradeReason(ItemStack result) {
        if (result == null || result.getType().isAir()) {
            return null;
        }
        if (eraManager.isVillagerTradeMaterialLocked(result.getType())) {
            return "Trading for " + formatMaterialName(result.getType()) + " is locked";
        }
        int maxTier = eraManager.getMaxEnchantTier();
        for (Map.Entry<Enchantment, Integer> entry : collectAllEnchantments(result).entrySet()) {
            String key = entry.getKey().key().asString();
            if (eraManager.isVillagerTradeEnchantmentLocked(key)) {
                return "Trading for " + formatEnchantmentKey(key) + " is locked";
            }
            if (maxTier > 0 && entry.getValue() > maxTier) {
                return "Trading for enchantments above Tier " + maxTier + " is locked";
            }
        }
        return null;
    }

    // =========================================================================
    // 4. Enchanting Table & Anvil Tier Capping (Prepare + Result Click Guard)
    // =========================================================================

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPrepareItemEnchant(PrepareItemEnchantEvent event) {
        int maxLevel = eraManager.getMaxEnchantLevel();
        int maxTier = eraManager.getMaxEnchantTier();
        if (maxLevel <= 0 && maxTier <= 0) {
            return;
        }

        EnchantmentOffer[] offers = event.getOffers();
        for (int i = 0; i < offers.length; i++) {
            EnchantmentOffer offer = offers[i];
            if (offer == null) {
                continue;
            }
            if (maxLevel > 0 && offer.getCost() > maxLevel) {
                offers[i] = null;
                continue;
            }
            if (maxTier > 0 && offer.getEnchantmentLevel() > maxTier) {
                offer.setEnchantmentLevel(maxTier);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEnchantItem(EnchantItemEvent event) {
        int maxLevel = eraManager.getMaxEnchantLevel();
        int maxTier = eraManager.getMaxEnchantTier();

        if (maxLevel > 0 && event.getExpLevelCost() > maxLevel) {
            event.setCancelled(true);
            sendBlockedFeedback(event.getEnchanter(), "Enchanting above level " + maxLevel + " is locked");
            return;
        }

        if (maxTier > 0) {
            Map<Enchantment, Integer> toAdd = event.getEnchantsToAdd();
            for (Map.Entry<Enchantment, Integer> entry : toAdd.entrySet()) {
                if (entry.getValue() > maxTier) {
                    entry.setValue(maxTier);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPrepareAnvil(PrepareAnvilEvent event) {
        int maxTier = eraManager.getMaxEnchantTier();
        if (maxTier <= 0) {
            return;
        }
        ItemStack result = event.getResult();
        if (isAnvilResultOverTiered(event.getInventory().getFirstItem(), result, maxTier)) {
            event.setResult(null);
            String reason = "Anvil enchantments above Tier " + maxTier + " are locked";
            for (HumanEntity viewer : event.getViewers()) {
                if (viewer instanceof Player player) {
                    sendBlockedFeedback(player, reason);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAnvilResultClick(InventoryClickEvent event) {
        if (!(event.getInventory() instanceof AnvilInventory anvilInv)) {
            return;
        }
        if (event.getSlotType() != InventoryType.SlotType.RESULT) {
            return;
        }
        int maxTier = eraManager.getMaxEnchantTier();
        if (maxTier <= 0) {
            return;
        }
        ItemStack result = anvilInv.getResult() != null ? anvilInv.getResult() : event.getCurrentItem();
        if (isAnvilResultOverTiered(anvilInv.getFirstItem(), result, maxTier)) {
            event.setCancelled(true);
            anvilInv.setResult(null);
            if (event.getWhoClicked() instanceof Player player) {
                sendBlockedFeedback(player, "Anvil enchantments above Tier " + maxTier + " are locked");
            }
        }
    }

    private boolean isAnvilResultOverTiered(ItemStack firstInput, ItemStack result, int maxTier) {
        if (result == null || result.getType().isAir()) {
            return false;
        }
        Map<Enchantment, Integer> firstInputEnchants = collectAllEnchantments(firstInput);
        Map<Enchantment, Integer> resultEnchants = collectAllEnchantments(result);

        for (Map.Entry<Enchantment, Integer> entry : resultEnchants.entrySet()) {
            int resultLevel = entry.getValue();
            if (resultLevel <= maxTier) {
                continue;
            }
            // Allow pure rename/repair if the primary input already had this tier from natural loot
            int existingLevel = firstInputEnchants.getOrDefault(entry.getKey(), 0);
            if (resultLevel > existingLevel) {
                return true;
            }
        }
        return false;
    }

    // =========================================================================
    // Helpers (Region-Safe Feedback & Dimension Resolution)
    // =========================================================================

    private Map<Enchantment, Integer> collectAllEnchantments(ItemStack item) {
        if (item == null || item.getType().isAir()) {
            return Map.of();
        }
        Map<Enchantment, Integer> combined = new HashMap<>();
        ItemEnchantments applied = item.getData(DataComponentTypes.ENCHANTMENTS);
        if (applied != null) {
            applied.enchantments().forEach((ench, lvl) -> combined.merge(ench, lvl, Math::max));
        }
        ItemEnchantments stored = item.getData(DataComponentTypes.STORED_ENCHANTMENTS);
        if (stored != null) {
            stored.enchantments().forEach((ench, lvl) -> combined.merge(ench, lvl, Math::max));
        }
        return combined;
    }

    private void notifyEntityOrRider(Entity entity, String reason) {
        if (entity instanceof Player player) {
            sendBlockedFeedbackRegionSafe(player, reason);
            return;
        }
        for (Entity passenger : entity.getPassengers()) {
            if (passenger instanceof Player player) {
                sendBlockedFeedbackRegionSafe(player, reason);
            }
        }
        if (entity instanceof Projectile projectile && projectile.getShooter() instanceof Player shooter) {
            sendBlockedFeedbackRegionSafe(shooter, reason);
        }
    }

    private void sendBlockedFeedbackRegionSafe(Player player, String reason) {
        if (Bukkit.isOwnedByCurrentRegion(player)) {
            sendBlockedFeedback(player, reason);
        } else {
            player.getScheduler().run(plugin, task -> {
                if (player.isOnline()) {
                    sendBlockedFeedback(player, reason);
                }
            }, null);
        }
    }

    private void sendBlockedFeedback(Player player, String reason) {
        if (!feedbackCooldown.tryAcquire(player.getUniqueId(), configManager.getFeedbackCooldownMillis())) {
            return;
        }
        EraDefinition era = eraManager.getCurrentEra();
        String progressStr = TimeFormatter.formatPercent(eraManager.getOverallProgressPercent());
        long remainingMs = eraManager.getTimeRemainingMillis();
        String timeStr = remainingMs < 0L ? "Milestone only" : TimeFormatter.formatDurationMillis(remainingMs);

        player.sendMessage(configManager.getMessages().prefixed(
                "action-blocked",
                Placeholder.unparsed("era_name", era.displayName()),
                Placeholder.unparsed("reason", reason),
                Placeholder.unparsed("progress", progressStr),
                Placeholder.unparsed("time_remaining", timeStr)
        ));

        Key soundKey;
        try {
            soundKey = Key.key(configManager.getBlockedSoundKey());
        } catch (Exception ignored) {
            soundKey = Key.key("minecraft:block.note_block.bass");
        }
        player.playSound(
                Sound.sound(
                        soundKey,
                        Sound.Source.MASTER,
                        configManager.getBlockedSoundVolume(),
                        configManager.getBlockedSoundPitch()
                ),
                Sound.Emitter.self()
        );
    }

    private World findUnlockedWorld() {
        World fallback = null;
        for (World world : Bukkit.getWorlds()) {
            if (!eraManager.isDimensionLocked(world.getEnvironment())) {
                if (world.getEnvironment() == World.Environment.NORMAL) {
                    return world;
                }
                if (fallback == null) {
                    fallback = world;
                }
            }
        }
        return fallback;
    }

    private static World.Environment resolveTargetEnvironment(
            Location from,
            Location to,
            PlayerTeleportEvent.TeleportCause cause
    ) {
        if (to != null && to.getWorld() != null) {
            return to.getWorld().getEnvironment();
        }
        World.Environment fromEnv = (from != null && from.getWorld() != null)
                ? from.getWorld().getEnvironment()
                : World.Environment.NORMAL;
        if (cause == PlayerTeleportEvent.TeleportCause.NETHER_PORTAL) {
            return fromEnv == World.Environment.NETHER ? World.Environment.NORMAL : World.Environment.NETHER;
        }
        if (cause == PlayerTeleportEvent.TeleportCause.END_PORTAL
                || cause == PlayerTeleportEvent.TeleportCause.END_GATEWAY) {
            return fromEnv == World.Environment.THE_END ? World.Environment.NORMAL : World.Environment.THE_END;
        }
        return null;
    }

    private static World.Environment resolveEntityTargetEnvironment(
            Location from,
            Location to,
            PortalType portalType
    ) {
        if (to != null && to.getWorld() != null) {
            return to.getWorld().getEnvironment();
        }
        World.Environment fromEnv = (from != null && from.getWorld() != null)
                ? from.getWorld().getEnvironment()
                : World.Environment.NORMAL;
        return inferTargetEnvironment(fromEnv, portalType);
    }

    private static World.Environment inferTargetEnvironment(World.Environment fromEnv, PortalType portalType) {
        if (portalType == PortalType.NETHER) {
            return fromEnv == World.Environment.NETHER ? World.Environment.NORMAL : World.Environment.NETHER;
        }
        if (portalType == PortalType.ENDER) {
            return fromEnv == World.Environment.THE_END ? World.Environment.NORMAL : World.Environment.THE_END;
        }
        return null;
    }

    private static String formatDimensionName(World.Environment environment) {
        return switch (environment) {
            case NETHER -> "Nether";
            case THE_END -> "The End";
            case NORMAL -> "Overworld";
            default -> environment.name();
        };
    }

    private static String formatMaterialName(Material material) {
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

    private static String formatEnchantmentKey(String namespacedKey) {
        String raw = namespacedKey.contains(":") ? namespacedKey.substring(namespacedKey.indexOf(':') + 1) : namespacedKey;
        String[] parts = raw.toLowerCase(Locale.ROOT).split("_");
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