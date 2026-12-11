package com.nexusdev.eradirector.model;

import java.util.Locale;
import java.util.Set;

public record MilestoneGoal(
        String id,
        String displayName,
        GoalType type,
        Set<String> targetKeys,
        long baseTarget,
        double maxPercentPerPlayer
) {
    public MilestoneGoal {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("MilestoneGoal id cannot be blank");
        }
        targetKeys = Set.copyOf(targetKeys);
        if (baseTarget < 1L) {
            throw new IllegalArgumentException("MilestoneGoal baseTarget must be at least 1 for goal: " + id);
        }
    }

    public boolean matchesKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        if (type == GoalType.UNIQUE_PLAYERS_ADVANCEMENT) {
            return targetKeys.contains(key.toLowerCase(Locale.ROOT));
        }
        return targetKeys.contains(key.toUpperCase(Locale.ROOT));
    }
}