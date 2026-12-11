package com.nexusdev.eradirector.utils;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class FeedbackCooldown {

    private final ConcurrentHashMap<UUID, Long> lastFeedbackEpochMs = new ConcurrentHashMap<>();

    /**
     * Atomically checks if the cooldown has elapsed for a player and updates the timestamp if allowed.
     */
    public boolean tryAcquire(UUID playerUuid, long cooldownMillis) {
        long now = System.currentTimeMillis();
        long[] acquired = {0L};
        lastFeedbackEpochMs.compute(playerUuid, (uuid, previous) -> {
            if (previous == null || (now - previous) >= cooldownMillis) {
                acquired[0] = 1L;
                return now;
            }
            return previous;
        });
        return acquired[0] == 1L;
    }

    public void clear(UUID playerUuid) {
        lastFeedbackEpochMs.remove(playerUuid);
    }

    public void clearAll() {
        lastFeedbackEpochMs.clear();
    }
}