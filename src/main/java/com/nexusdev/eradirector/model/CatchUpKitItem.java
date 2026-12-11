package com.nexusdev.eradirector.model;

import org.bukkit.Material;

import java.util.Map;

public record CatchUpKitItem(
        Material material,
        int amount,
        String displayNameMiniMessage,
        Map<String, Integer> enchantments
) {
    public CatchUpKitItem {
        if (material == null || material.isAir()) {
            throw new IllegalArgumentException("CatchUpKitItem material cannot be null or AIR");
        }
        amount = Math.clamp(amount, 1, material.getMaxStackSize());
        enchantments = Map.copyOf(enchantments);
    }
}