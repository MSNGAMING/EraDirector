package com.nexusdev.eradirector.model;

public record ContributionResult(
        Status status,
        MilestoneGoal goal,
        long acceptedAmount,
        long newGlobalTotal,
        long effectiveTarget,
        long personalCap,
        long remainingPersonalCap,
        boolean triggeredEraUnlock
) {
    public enum Status {
        ACCEPTED,
        PERSONAL_CAP_REACHED,
        GOAL_ALREADY_COMPLETE,
        GOAL_NOT_FOUND,
        FINAL_ERA,
        INVALID_AMOUNT
    }

    public boolean isAccepted() {
        return status == Status.ACCEPTED && acceptedAmount > 0L;
    }
}