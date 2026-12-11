package com.nexusdev.eradirector.model;

import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class PlayerProfile {

    private final UUID playerUuid;
    private final long firstJoinEpochMs;
    private final AtomicLong lastSeenEpochMs;
    private final AtomicLong playtimeSeconds;
    private final AtomicBoolean bossbarEnabled;
    private final AtomicBoolean catchupGraduated;
    private final Set<String> claimedKits;

    public PlayerProfile(
            UUID playerUuid,
            long firstJoinEpochMs,
            long lastSeenEpochMs,
            long playtimeSeconds,
            boolean bossbarEnabled,
            boolean catchupGraduated,
            Set<String> initialClaimedKits
    ) {
        this.playerUuid = playerUuid;
        this.firstJoinEpochMs = firstJoinEpochMs;
        this.lastSeenEpochMs = new AtomicLong(lastSeenEpochMs);
        this.playtimeSeconds = new AtomicLong(Math.max(0L, playtimeSeconds));
        this.bossbarEnabled = new AtomicBoolean(bossbarEnabled);
        this.catchupGraduated = new AtomicBoolean(catchupGraduated);
        this.claimedKits = ConcurrentHashMap.newKeySet();
        if (initialClaimedKits != null) {
            this.claimedKits.addAll(initialClaimedKits);
        }
    }

    public UUID getPlayerUuid() {
        return playerUuid;
    }

    public long getFirstJoinEpochMs() {
        return firstJoinEpochMs;
    }

    public long getLastSeenEpochMs() {
        return lastSeenEpochMs.get();
    }

    public void touchLastSeen(long nowEpochMs) {
        lastSeenEpochMs.set(nowEpochMs);
    }

    public long getPlaytimeSeconds() {
        return playtimeSeconds.get();
    }

    public double getPlaytimeHours() {
        return playtimeSeconds.get() / 3600.0;
    }

    public long addPlaytimeSeconds(long deltaSeconds) {
        if (deltaSeconds <= 0L) {
            return playtimeSeconds.get();
        }
        return playtimeSeconds.addAndGet(deltaSeconds);
    }

    public boolean isBossbarEnabled() {
        return bossbarEnabled.get();
    }

    public boolean toggleBossbar() {
        while (true) {
            boolean current = bossbarEnabled.get();
            if (bossbarEnabled.compareAndSet(current, !current)) {
                return !current;
            }
        }
    }

    public void setBossbarEnabled(boolean enabled) {
        bossbarEnabled.set(enabled);
    }

    public boolean isCatchupGraduated() {
        return catchupGraduated.get();
    }

    public boolean markCatchupGraduated() {
        return catchupGraduated.compareAndSet(false, true);
    }

    public boolean hasClaimedKit(String eraId) {
        return eraId != null && claimedKits.contains(eraId);
    }

    public boolean markKitClaimed(String eraId) {
        return eraId != null && !eraId.isBlank() && claimedKits.add(eraId);
    }

    public Set<String> getClaimedKitsSnapshot() {
        return Collections.unmodifiableSet(Set.copyOf(claimedKits));
    }
}