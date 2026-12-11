package com.nexusdev.eradirector.model;

public interface EraTransitionListener {

    default void onEraUnlocked(EraDefinition previousEra, EraDefinition newEra, boolean adminOverride) {
    }

    default void onMilestoneThresholdReached(EraDefinition era, MilestoneGoal goal, int thresholdPercent, long current, long target) {
    }

    default void onProgressChanged(EraDefinition era) {
    }
}