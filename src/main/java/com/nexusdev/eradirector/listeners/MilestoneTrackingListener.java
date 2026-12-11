package com.nexusdev.eradirector.listeners;

import com.nexusdev.eradirector.config.ConfigManager;
import com.nexusdev.eradirector.managers.EraManager;
import com.nexusdev.eradirector.model.EraDefinition;
import com.nexusdev.eradirector.model.GoalType;
import com.nexusdev.eradirector.model.MilestoneGoal;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemEnchantments;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class MilestoneTrackingListener implements Listener {

    private final ConfigManager configManager;
    private final EraManager eraManager;
    private final NamespacedKey placedBlocksPdcKey;

    // Lightweight identity cache rebuilt automatically whenever eras.yml reloads
    private volatile List<EraDefinition> lastEraListRef;
    private volatile Set<String> trackedMineMaterials = Set.of();

    public MilestoneTrackingListener(Plugin plugin, ConfigManager configManager, EraManager eraManager) {
        this.configManager = configManager;
        this.eraManager = eraManager;
        this.placedBlocksPdcKey = new NamespacedKey(plugin, "placed_milestone_blocks");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDeath(EntityDeathEvent event) {
        Player killer = event.getEntity().getKiller();
        if (killer == null) {
            return;
        }
        eraManager.recordTypedAction(
                killer.getUniqueId(),
                GoalType.MOB_KILL,
                event.getEntityType().name(),
                1L
        );
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        Block block = event.getBlockPlaced();
        if (isTrackedMineMaterial(block.getType())) {
            markPlayerPlaced(block);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        Material type = block.getType();
        if (!isTrackedMineMaterial(type)) {
            return;
        }

        // Always clear any player-placed marker first; never award milestone credit for player-placed blocks
        boolean wasPlayerPlaced = unmarkPlayerPlaced(block);
        if (wasPlayerPlaced) {
            return;
        }

        Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.CREATIVE || !event.isDropItems()) {
            return;
        }
        if (hasSilkTouch(player.getInventory().getItemInMainHand())) {
            return;
        }

        eraManager.recordTypedAction(
                player.getUniqueId(),
                GoalType.BLOCK_MINE,
                type.name(),
                1L
        );
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        shiftPlacedMarkers(event.getBlocks(), event.getDirection());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (event.isSticky()) {
            shiftPlacedMarkers(event.getBlocks(), event.getDirection());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        for (Block block : event.blockList()) {
            if (isTrackedMineMaterial(block.getType())) {
                unmarkPlayerPlaced(block);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        for (Block block : event.blockList()) {
            if (isTrackedMineMaterial(block.getType())) {
                unmarkPlayerPlaced(block);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAdvancementDone(PlayerAdvancementDoneEvent event) {
        String key = event.getAdvancement().getKey().asString();
        eraManager.recordTypedAction(
                event.getPlayer().getUniqueId(),
                GoalType.UNIQUE_PLAYERS_ADVANCEMENT,
                key,
                1L
        );
    }

    // --- Chunk PDC Anti-Dupe Tracking (Region-Safe, Zero Disk/SQLite Overhead) ---

    private void shiftPlacedMarkers(List<Block> movedBlocks, BlockFace direction) {
        if (movedBlocks.isEmpty()) {
            return;
        }
        List<Block> shiftedDestinations = new ArrayList<>();
        for (Block block : movedBlocks) {
            if (isTrackedMineMaterial(block.getType()) && unmarkPlayerPlaced(block)) {
                shiftedDestinations.add(block.getRelative(direction));
            }
        }
        for (Block destination : shiftedDestinations) {
            if (Bukkit.isOwnedByCurrentRegion(destination)) {
                markPlayerPlaced(destination);
            }
        }
    }

    private void markPlayerPlaced(Block block) {
        Chunk chunk = block.getChunk();
        PersistentDataContainer pdc = chunk.getPersistentDataContainer();
        int packed = packBlockCoords(block);
        int[] existing = pdc.get(placedBlocksPdcKey, PersistentDataType.INTEGER_ARRAY);

        if (existing == null || existing.length == 0) {
            pdc.set(placedBlocksPdcKey, PersistentDataType.INTEGER_ARRAY, new int[]{packed});
            return;
        }
        for (int entry : existing) {
            if (entry == packed) {
                return;
            }
        }
        int[] updated = new int[existing.length + 1];
        System.arraycopy(existing, 0, updated, 0, existing.length);
        updated[existing.length] = packed;
        pdc.set(placedBlocksPdcKey, PersistentDataType.INTEGER_ARRAY, updated);
    }

    private boolean unmarkPlayerPlaced(Block block) {
        Chunk chunk = block.getChunk();
        PersistentDataContainer pdc = chunk.getPersistentDataContainer();
        int[] existing = pdc.get(placedBlocksPdcKey, PersistentDataType.INTEGER_ARRAY);
        if (existing == null || existing.length == 0) {
            return false;
        }

        int packed = packBlockCoords(block);
        int foundIndex = -1;
        for (int i = 0; i < existing.length; i++) {
            if (existing[i] == packed) {
                foundIndex = i;
                break;
            }
        }
        if (foundIndex < 0) {
            return false;
        }

        if (existing.length == 1) {
            pdc.remove(placedBlocksPdcKey);
        } else {
            int[] updated = new int[existing.length - 1];
            System.arraycopy(existing, 0, updated, 0, foundIndex);
            System.arraycopy(existing, foundIndex + 1, updated, foundIndex, existing.length - foundIndex - 1);
            pdc.set(placedBlocksPdcKey, PersistentDataType.INTEGER_ARRAY, updated);
        }
        return true;
    }

    /**
     * Packs chunk-relative X (4 bits), Z (4 bits), and offset Y (16 bits, supports Y = -2048..63487).
     */
    private static int packBlockCoords(Block block) {
        int rx = block.getX() & 15;
        int rz = block.getZ() & 15;
        int ry = (block.getY() + 2048) & 0xFFFF;
        return rx | (rz << 4) | (ry << 8);
    }

    private boolean isTrackedMineMaterial(Material material) {
        List<EraDefinition> eras = configManager.getEras();
        if (eras != lastEraListRef) {
            Set<String> rebuilt = new HashSet<>();
            for (EraDefinition era : eras) {
                for (MilestoneGoal goal : era.goals()) {
                    if (goal.type() == GoalType.BLOCK_MINE) {
                        rebuilt.addAll(goal.targetKeys());
                    }
                }
            }
            this.trackedMineMaterials = Set.copyOf(rebuilt);
            this.lastEraListRef = eras;
        }
        return trackedMineMaterials.contains(material.name());
    }

    private static boolean hasSilkTouch(ItemStack tool) {
        if (tool == null || tool.getType().isAir()) {
            return false;
        }
        ItemEnchantments enchantments = tool.getData(DataComponentTypes.ENCHANTMENTS);
        return enchantments != null && enchantments.enchantments().containsKey(Enchantment.SILK_TOUCH);
    }
}