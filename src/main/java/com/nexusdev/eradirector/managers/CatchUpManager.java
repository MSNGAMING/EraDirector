package com.nexusdev.eradirector.managers;

import com.nexusdev.eradirector.config.ConfigManager;
import com.nexusdev.eradirector.model.CatchUpKitItem;
import com.nexusdev.eradirector.model.EraDefinition;
import com.nexusdev.eradirector.model.EraTransitionListener;
import com.nexusdev.eradirector.model.PlayerProfile;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemEnchantments;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class CatchUpManager implements EraTransitionListener {

    private final Plugin plugin;
    private final ConfigManager configManager;
    private final EraManager eraManager;
    private final Logger logger;
    private final NamespacedKey catchUpKitPdcKey;

    private final ConcurrentHashMap<UUID, Long> lastPlaytimeSyncMs = new ConcurrentHashMap<>();
    private final Set<UUID> activeCatchUpPlayers = ConcurrentHashMap.newKeySet();

    private volatile ScheduledTask playtimeTickTask;

    public CatchUpManager(Plugin plugin, ConfigManager configManager, EraManager eraManager) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.eraManager = eraManager;
        this.logger = plugin.getSLF4JLogger();
        this.catchUpKitPdcKey = new NamespacedKey(plugin, "catchup_kit_era");
    }

    public void initialize() {
        eraManager.registerListener(this);
        long intervalTicks = Math.max(100L, configManager.getPlaytimeTickSeconds() * 20L);
        this.playtimeTickTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                plugin,
                task -> tickOnlinePlaytimes(),
                intervalTicks,
                intervalTicks
        );
    }

    public void shutdown() {
        eraManager.unregisterListener(this);
        if (playtimeTickTask != null) {
            playtimeTickTask.cancel();
            playtimeTickTask = null;
        }
        long now = System.currentTimeMillis();
        for (UUID uuid : List.copyOf(lastPlaytimeSyncMs.keySet())) {
            flushPlaytimeDelta(uuid, now, false);
        }
        lastPlaytimeSyncMs.clear();
        activeCatchUpPlayers.clear();
    }

    @Override
    public void onEraUnlocked(EraDefinition previousEra, EraDefinition newEra, boolean adminOverride) {
        for (UUID uuid : lastPlaytimeSyncMs.keySet()) {
            eraManager.getOnlineProfile(uuid).ifPresent(this::evaluateCatchUpStatus);
        }
    }

    public void onPlayerJoin(UUID playerUuid, PlayerProfile profile) {
        if (!eraManager.isPlayerSessionActive(playerUuid)) {
            return;
        }
        lastPlaytimeSyncMs.put(playerUuid, System.currentTimeMillis());
        evaluateCatchUpStatus(profile);
    }

    public void onPlayerQuit(UUID playerUuid) {
        flushPlaytimeDelta(playerUuid, System.currentTimeMillis(), false);
        lastPlaytimeSyncMs.remove(playerUuid);
        activeCatchUpPlayers.remove(playerUuid);
    }

    private void tickOnlinePlaytimes() {
        long now = System.currentTimeMillis();
        for (UUID uuid : List.copyOf(lastPlaytimeSyncMs.keySet())) {
            if (!eraManager.isPlayerSessionActive(uuid) || Bukkit.getPlayer(uuid) == null) {
                lastPlaytimeSyncMs.remove(uuid);
                activeCatchUpPlayers.remove(uuid);
                continue;
            }
            flushPlaytimeDelta(uuid, now, true);
        }
    }

    private void flushPlaytimeDelta(UUID playerUuid, long nowMs, boolean notifyGraduation) {
        Long previousMs = lastPlaytimeSyncMs.replace(playerUuid, nowMs);
        if (previousMs == null) {
            return;
        }
        long deltaSeconds = Math.max(0L, (nowMs - previousMs) / 1000L);
        Optional<PlayerProfile> profileOpt = eraManager.getOnlineProfile(playerUuid);
        if (profileOpt.isEmpty()) {
            return;
        }

        PlayerProfile profile = profileOpt.get();
        if (deltaSeconds > 0L) {
            profile.addPlaytimeSeconds(deltaSeconds);
            profile.touchLastSeen(nowMs);
        }

        boolean graduatedNow = evaluateCatchUpStatus(profile);
        if (graduatedNow) {
            eraManager.saveProfileImmediate(profile);
        } else {
            eraManager.saveProfile(profile);
        }

        if (graduatedNow && notifyGraduation) {
            Player player = Bukkit.getPlayer(playerUuid);
            if (player != null) {
                player.getScheduler().run(plugin, task -> {
                    if (player.isOnline()) {
                        player.sendMessage(configManager.getMessages().prefixed("catchup-graduated"));
                    }
                }, null);
            }
        }
    }

    private boolean evaluateCatchUpStatus(PlayerProfile profile) {
        UUID uuid = profile.getPlayerUuid();
        if (!configManager.isCatchUpEnabled()
                || eraManager.getCurrentEraIndex() < configManager.getCatchUpMinEraIndex()) {
            activeCatchUpPlayers.remove(uuid);
            return false;
        }

        if (profile.isCatchupGraduated()) {
            activeCatchUpPlayers.remove(uuid);
            return false;
        }

        double maxHours = configManager.getCatchUpMaxPlaytimeHours();
        if (profile.getPlaytimeHours() < maxHours) {
            activeCatchUpPlayers.add(uuid);
            return false;
        }

        boolean wasActiveInCatchUp = activeCatchUpPlayers.remove(uuid);
        boolean newlyMarked = profile.markCatchupGraduated();
        return wasActiveInCatchUp && newlyMarked;
    }

    // --- Catch-Up Queries ---

    public boolean isCatchUpActive(UUID playerUuid) {
        if (!configManager.isCatchUpEnabled()
                || eraManager.getCurrentEraIndex() < configManager.getCatchUpMinEraIndex()) {
            return false;
        }
        Optional<PlayerProfile> profileOpt = eraManager.getOnlineProfile(playerUuid);
        if (profileOpt.isEmpty()) {
            return false;
        }
        PlayerProfile profile = profileOpt.get();
        return !profile.isCatchupGraduated()
                && profile.getPlaytimeHours() < configManager.getCatchUpMaxPlaytimeHours();
    }

    public double getXpMultiplier(UUID playerUuid) {
        if (!isCatchUpActive(playerUuid)) {
            return 1.0;
        }
        PlayerProfile profile = eraManager.getOnlineProfile(playerUuid).orElse(null);
        if (profile == null) {
            return 1.0;
        }
        double maxHours = configManager.getCatchUpMaxPlaytimeHours();
        double maxMultiplier = configManager.getCatchUpMaxXpMultiplier();
        double remainingRatio = Math.clamp(1.0 - (profile.getPlaytimeHours() / maxHours), 0.0, 1.0);
        return 1.0 + ((maxMultiplier - 1.0) * remainingRatio);
    }

    public int applyAnvilDiscount(UUID playerUuid, int baseLevelCost) {
        if (baseLevelCost <= 1 || !isCatchUpActive(playerUuid)) {
            return baseLevelCost;
        }
        int discountPercent = configManager.getCatchUpAnvilDiscountPercent();
        if (discountPercent <= 0) {
            return baseLevelCost;
        }
        return Math.max(1, (int) Math.round(baseLevelCost * (1.0 - (discountPercent / 100.0))));
    }

    public int applyEnchantDiscount(UUID playerUuid, int baseLevelCost) {
        if (baseLevelCost <= 1 || !isCatchUpActive(playerUuid)) {
            return baseLevelCost;
        }
        int discountPercent = configManager.getCatchUpEnchantDiscountPercent();
        if (discountPercent <= 0) {
            return baseLevelCost;
        }
        return Math.max(1, (int) Math.round(baseLevelCost * (1.0 - (discountPercent / 100.0))));
    }

    public double getRemainingCatchUpHours(UUID playerUuid) {
        if (!isCatchUpActive(playerUuid)) {
            return 0.0;
        }
        return eraManager.getOnlineProfile(playerUuid)
                .map(p -> Math.max(0.0, configManager.getCatchUpMaxPlaytimeHours() - p.getPlaytimeHours()))
                .orElse(0.0);
    }

    public boolean canClaimCurrentKit(UUID playerUuid) {
        if (!isCatchUpActive(playerUuid)) {
            return false;
        }
        EraDefinition era = eraManager.getCurrentEra();
        if (era.catchUpKit().isEmpty()) {
            return false;
        }
        return eraManager.getOnlineProfile(playerUuid)
                .map(profile -> !profile.hasClaimedKit(era.id()))
                .orElse(false);
    }

    // --- One-Time Catch-Up Kit Claiming (Folia EntityScheduler Safe + Immediate Anti-Dupe Persist) ---

    public void claimCatchUpKit(Player player) {
        UUID uuid = player.getUniqueId();
        player.getScheduler().run(plugin, task -> {
            if (!player.isOnline()) {
                return;
            }

            if (!isCatchUpActive(uuid)) {
                player.sendMessage(configManager.getMessages().prefixed("catchup-not-eligible"));
                return;
            }

            EraDefinition era = eraManager.getCurrentEra();
            List<CatchUpKitItem> kitDefinitions = era.catchUpKit();
            if (kitDefinitions.isEmpty()) {
                player.sendMessage(configManager.getMessages().prefixed(
                        "catchup-no-kit",
                        Placeholder.unparsed("era_name", era.displayName())
                ));
                return;
            }

            Optional<PlayerProfile> profileOpt = eraManager.getOnlineProfile(uuid);
            if (profileOpt.isEmpty()) {
                player.sendMessage(configManager.getMessages().prefixed("catchup-not-eligible"));
                return;
            }
            PlayerProfile profile = profileOpt.get();

            if (profile.hasClaimedKit(era.id())) {
                player.sendMessage(configManager.getMessages().prefixed(
                        "catchup-already-claimed",
                        Placeholder.unparsed("era_name", era.displayName())
                ));
                return;
            }

            int emptySlots = countEmptyStorageSlots(player);
            if (emptySlots < kitDefinitions.size()) {
                player.sendMessage(configManager.getMessages().prefixed(
                        "catchup-inventory-full",
                        Placeholder.unparsed("slots", String.valueOf(kitDefinitions.size()))
                ));
                return;
            }

            if (!profile.markKitClaimed(era.id())) {
                player.sendMessage(configManager.getMessages().prefixed(
                        "catchup-already-claimed",
                        Placeholder.unparsed("era_name", era.displayName())
                ));
                return;
            }

            // Immediate SQLite write prevents crash-window kit duplication
            eraManager.saveProfileImmediate(profile);

            List<ItemStack> builtItems = buildKitItems(era.id(), kitDefinitions);
            Map<Integer, ItemStack> leftovers = player.getInventory().addItem(builtItems.toArray(ItemStack[]::new));
            for (ItemStack leftover : leftovers.values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), leftover);
            }

            player.sendMessage(configManager.getMessages().prefixed(
                    "catchup-claimed",
                    Placeholder.unparsed("era_name", era.displayName())
            ));
        }, null);
    }

    private int countEmptyStorageSlots(Player player) {
        int empty = 0;
        for (ItemStack slot : player.getInventory().getStorageContents()) {
            if (slot == null || slot.getType().isAir()) {
                empty++;
            }
        }
        return empty;
    }

    private List<ItemStack> buildKitItems(String eraId, List<CatchUpKitItem> definitions) {
        Registry<Enchantment> enchantRegistry = RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT);
        List<ItemStack> items = new ArrayList<>(definitions.size());

        for (CatchUpKitItem def : definitions) {
            ItemStack stack = ItemStack.of(def.material(), def.amount());

            if (def.displayNameMiniMessage() != null && !def.displayNameMiniMessage().isBlank()) {
                Component parsedName = configManager.getMessages()
                        .parse(def.displayNameMiniMessage())
                        .decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
                stack.setData(DataComponentTypes.CUSTOM_NAME, parsedName);
            }

            if (!def.enchantments().isEmpty()) {
                ItemEnchantments.Builder builder = ItemEnchantments.itemEnchantments();
                boolean hasAny = false;
                for (Map.Entry<String, Integer> entry : def.enchantments().entrySet()) {
                    NamespacedKey key = NamespacedKey.fromString(entry.getKey());
                    Enchantment enchantment = key != null ? enchantRegistry.get(key) : null;
                    if (enchantment == null) {
                        logger.warn("Unknown enchantment '{}' in catchup-kit for era '{}'; skipping.",
                                entry.getKey(), eraId);
                        continue;
                    }
                    int level = Math.clamp(entry.getValue(), 1, 255);
                    builder.add(enchantment, level);
                    hasAny = true;
                }
                if (hasAny) {
                    stack.setData(DataComponentTypes.ENCHANTMENTS, builder.build());
                }
            }

            stack.editPersistentDataContainer(pdc -> pdc.set(catchUpKitPdcKey, PersistentDataType.STRING, eraId));
            items.add(stack);
        }

        return items;
    }
}