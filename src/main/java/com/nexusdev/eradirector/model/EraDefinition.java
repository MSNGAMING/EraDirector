package com.nexusdev.eradirector.model;

import java.util.List;
import java.util.Optional;

public record EraDefinition(
        int index,
        String id,
        String displayName,
        String description,
        UnlockMode unlockMode,
        long durationHours,
        List<MilestoneGoal> goals,
        EraLockConfig locks,
        List<CatchUpKitItem> catchUpKit
) {
    public EraDefinition {
        goals = List.copyOf(goals);
        catchUpKit = List.copyOf(catchUpKit);
        locks = locks == null ? EraLockConfig.NONE : locks;
    }

    public long durationMillis() {
        return Math.max(0L, durationHours) * 3_600_000L;
    }

    public Optional<MilestoneGoal> findGoal(String goalId) {
        if (goalId == null || goalId.isBlank()) {
            return Optional.empty();
        }
        return goals.stream()
                .filter(goal -> goal.id().equalsIgnoreCase(goalId))
                .findFirst();
    }
}