package com.nexusdev.eradirector.model;

import org.bukkit.Material;
import org.bukkit.World;

import java.util.Locale;
import java.util.Set;

public record EraLockConfig(
        Set<World.Environment> lockedDimensions,
        boolean lockEndPortalFrames,
        Set<Material> lockedCraftingMaterials,
        Set<Material> lockedSmithingMaterials,
        Set<Material> lockedVillagerTradeMaterials,
        Set<String> lockedVillagerTradeEnchantments,
        int maxEnchantLevel,
        int maxEnchantTier
) {
    public static final EraLockConfig NONE = new EraLockConfig(
            Set.of(), false, Set.of(), Set.of(), Set.of(), Set.of(), 0, 0
    );

    public EraLockConfig {
        lockedDimensions = Set.copyOf(lockedDimensions);
        lockedCraftingMaterials = Set.copyOf(lockedCraftingMaterials);
        lockedSmithingMaterials = Set.copyOf(lockedSmithingMaterials);
        lockedVillagerTradeMaterials = Set.copyOf(lockedVillagerTradeMaterials);
        lockedVillagerTradeEnchantments = Set.copyOf(lockedVillagerTradeEnchantments);
    }

    public boolean isDimensionLocked(World.Environment environment) {
        return environment != null && lockedDimensions.contains(environment);
    }

    public boolean isCraftingLocked(Material material) {
        return material != null && lockedCraftingMaterials.contains(material);
    }

    public boolean isSmithingLocked(Material material) {
        return material != null && lockedSmithingMaterials.contains(material);
    }

    public boolean isVillagerTradeMaterialLocked(Material material) {
        return material != null && lockedVillagerTradeMaterials.contains(material);
    }

    public boolean isVillagerTradeEnchantmentLocked(String namespacedKey) {
        return namespacedKey != null && lockedVillagerTradeEnchantments.contains(namespacedKey.toLowerCase(Locale.ROOT));
    }
}