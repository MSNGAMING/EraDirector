package com.nexusdev.eradirector.listeners;

import com.nexusdev.eradirector.managers.CatchUpManager;
import com.nexusdev.eradirector.managers.EraManager;
import com.nexusdev.eradirector.utils.FeedbackCooldown;
import org.bukkit.enchantments.EnchantmentOffer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.event.enchantment.PrepareItemEnchantEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.player.PlayerExpChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.view.AnvilView;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class CatchUpListener implements Listener {

    private final EraManager eraManager;
    private final CatchUpManager catchUpManager;
    private final FeedbackCooldown feedbackCooldown;

    private final ConcurrentHashMap<UUID, int[]> activeDiscountedOffers = new ConcurrentHashMap<>();

    public CatchUpListener(
            EraManager eraManager,
            CatchUpManager catchUpManager,
            FeedbackCooldown feedbackCooldown
    ) {
        this.eraManager = eraManager;
        this.catchUpManager = catchUpManager;
        this.feedbackCooldown = feedbackCooldown;
    }

    // =========================================================================
    // Player Lifecycle (Session Token Registration -> Coalesced Async Load)
    // =========================================================================

    @EventHandler(priority = EventPriority.LOW)
    public void onPlayerJoin(PlayerJoinEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        eraManager.markPlayerConnected(uuid);
        eraManager.loadOnlineProfile(uuid).thenAccept(profile -> catchUpManager.onPlayerJoin(uuid, profile));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        catchUpManager.onPlayerQuit(uuid);
        feedbackCooldown.clear(uuid);
        activeDiscountedOffers.remove(uuid);
        eraManager.unloadOnlineProfile(uuid);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        if (event.getInventory().getType() == InventoryType.ENCHANTING) {
            activeDiscountedOffers.remove(event.getPlayer().getUniqueId());
        }
    }

    // =========================================================================
    // Catch-Up XP Taper Boost
    // =========================================================================

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerExpChange(PlayerExpChangeEvent event) {
        int rawAmount = event.getAmount();
        if (rawAmount <= 0) {
            return;
        }
        double multiplier = catchUpManager.getXpMultiplier(event.getPlayer().getUniqueId());
        if (multiplier <= 1.001) {
            return;
        }
        int boosted = Math.max(rawAmount, (int) Math.round(rawAmount * multiplier));
        event.setAmount(boosted);
    }

    // =========================================================================
    // Catch-Up Anvil & Enchanting Discounts
    // =========================================================================

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPrepareAnvil(PrepareAnvilEvent event) {
        ItemStack result = event.getResult();
        if (result == null || result.getType().isAir()) {
            return;
        }
        if (!(event.getView().getPlayer() instanceof Player player)) {
            return;
        }
        AnvilView view = event.getView();
        int baseCost = view.getRepairCost();
        // Never bypass vanilla's "Too Expensive!" cap (default 40 levels)
        if (baseCost <= 1 || baseCost >= view.getMaximumRepairCost()) {
            return;
        }
        int discounted = catchUpManager.applyAnvilDiscount(player.getUniqueId(), baseCost);
        if (discounted != baseCost) {
            view.setRepairCost(discounted);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPrepareItemEnchant(PrepareItemEnchantEvent event) {
        UUID uuid = event.getEnchanter().getUniqueId();
        if (!catchUpManager.isCatchUpActive(uuid)) {
            activeDiscountedOffers.remove(uuid);
            return;
        }

        EnchantmentOffer[] offers = event.getOffers();
        int[] trackedCosts = new int[]{-1, -1, -1};
        for (int i = 0; i < offers.length && i < 3; i++) {
            EnchantmentOffer offer = offers[i];
            if (offer == null) {
                continue;
            }
            int discounted = catchUpManager.applyEnchantDiscount(uuid, offer.getCost());
            offer.setCost(discounted);
            trackedCosts[i] = discounted;
        }
        activeDiscountedOffers.put(uuid, trackedCosts);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEnchantItem(EnchantItemEvent event) {
        UUID uuid = event.getEnchanter().getUniqueId();
        int[] tracked = activeDiscountedOffers.remove(uuid);
        if (!catchUpManager.isCatchUpActive(uuid)) {
            return;
        }

        int button = event.whichButton();
        int currentCost = event.getExpLevelCost();
        if (tracked == null || button < 0 || button >= tracked.length || tracked[button] != currentCost) {
            event.setExpLevelCost(catchUpManager.applyEnchantDiscount(uuid, currentCost));
        }
    }
}