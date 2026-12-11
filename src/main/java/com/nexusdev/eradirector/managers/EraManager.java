package com.nexusdev.eradirector.managers;

import com.nexusdev.eradirector.config.ConfigManager;
import com.nexusdev.eradirector.model.ContributionResult;
import com.nexusdev.eradirector.model.EraDefinition;
import com.nexusdev.eradirector.model.EraState;
import com.nexusdev.eradirector.model.EraTransitionListener;
import com.nexusdev.eradirector.model.GoalType;
import com.nexusdev.eradirector.model.MilestoneGoal;
import com.nexusdev.eradirector.model.PlayerProfile;
import com.nexusdev.eradirector.model.UnlockMode;
import com.nexusdev.eradirector.storage.DatabaseManager;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class EraManager {

    private final Plugin plugin;
    private final ConfigManager configManager;
    private final DatabaseManager databaseManager;
    private final Logger logger;

    private final Object stateMutationLock = new Object();
    private final AtomicReference<EraState> currentState = new AtomicReference<>();

    // Current-era read caches (never hit SQLite on tick/region threads)
    private final ConcurrentHashMap<String, AtomicLong> goalProgressCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<Integer>> notifiedThresholdsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<UUID, AtomicLong>> playerContributionsCache = new ConcurrentHashMap<>();

    // Race-free online player profile cache with in-flight load coalescing
    private final AtomicLong sessionSequence = new AtomicLong(0L);
    private final ConcurrentHashMap<UUID, Long> activeSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<PlayerProfile>> inFlightProfileLoads = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, PlayerProfile> onlineProfiles = new ConcurrentHashMap<>();

    private final CopyOnWriteArrayList<EraTransitionListener> listeners = new CopyOnWriteArrayList<>();

    private volatile ScheduledTask globalTickTask;
    private volatile long lastActiveSnapshotRefreshMs = 0L;

    public EraManager(Plugin plugin, ConfigManager configManager, DatabaseManager databaseManager) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.databaseManager = databaseManager;
        this.logger = plugin.getSLF4JLogger();
    }

    public void initialize() {
        List<EraDefinition> eras = configManager.getEras();
        if (eras.isEmpty()) {
            throw new IllegalStateException("Cannot initialize EraManager with zero configured eras.");
        }

        long windowStart = System.currentTimeMillis() - (configManager.getActiveWindowDays() * 86_400_000L);
        int activeCount = Math.max(1, databaseManager.countActivePlayersSync(windowStart));

        EraState loaded = databaseManager.loadEraStateSync().orElse(null);
        if (loaded == null || configManager.getEraById(loaded.currentEraId()).isEmpty()) {
            if (loaded != null) {
                logger.warn("Persisted era '{}' no longer exists in eras.yml; resetting to first era '{}'.",
                        loaded.currentEraId(), eras.getFirst().id());
            }
            loaded = new EraState(eras.getFirst().id(), System.currentTimeMillis(), activeCount);
            databaseManager.saveEraStateAsync(loaded);
        } else {
            loaded = loaded.withActivePlayersSnapshot(activeCount);
        }

        currentState.set(loaded);
        loadEraCachesSync(loaded.currentEraId());
        startGlobalTicker();

        logger.info("EraManager active on '{}' (active players snapshot: {}).",
                loaded.currentEraId(), loaded.activePlayersSnapshot());
    }

    private void loadEraCachesSync(String eraId) {
        synchronized (stateMutationLock) {
            goalProgressCache.clear();
            notifiedThresholdsCache.clear();
            playerContributionsCache.clear();

            var progressRows = databaseManager.loadMilestoneProgressSync(eraId);
            for (var entry : progressRows.entrySet()) {
                goalProgressCache.put(entry.getKey(), new AtomicLong(entry.getValue().currentAmount()));
                Set<Integer> set = ConcurrentHashMap.newKeySet();
                set.addAll(entry.getValue().notifiedThresholds());
                notifiedThresholdsCache.put(entry.getKey(), set);
            }

            var contribRows = databaseManager.loadPlayerContributionsSync(eraId);
            for (var goalEntry : contribRows.entrySet()) {
                ConcurrentHashMap<UUID, AtomicLong> perPlayer = new ConcurrentHashMap<>();
                for (var playerEntry : goalEntry.getValue().entrySet()) {
                    perPlayer.put(playerEntry.getKey(), new AtomicLong(playerEntry.getValue()));
                }
                playerContributionsCache.put(goalEntry.getKey(), perPlayer);
            }
        }
    }

    private void startGlobalTicker() {
        long intervalTicks = Math.max(40L, configManager.getTimerCheckIntervalSeconds() * 20L);
        this.globalTickTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                plugin,
                task -> tickGlobalState(),
                intervalTicks,
                intervalTicks
        );
    }

    public void shutdown() {
        if (globalTickTask != null) {
            globalTickTask.cancel();
            globalTickTask = null;
        }
        activeSessions.clear();
        inFlightProfileLoads.clear();
        for (PlayerProfile profile : onlineProfiles.values()) {
            profile.touchLastSeen(System.currentTimeMillis());
            databaseManager.saveProfileAsync(profile);
        }
        onlineProfiles.clear();
        EraState state = currentState.get();
        if (state != null) {
            databaseManager.saveEraStateAsync(state);
        }
    }

    public void registerListener(EraTransitionListener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void unregisterListener(EraTransitionListener listener) {
        listeners.remove(listener);
    }

    // --- Periodic Timer & Active-Player Scaling Refresh ---

    private void tickGlobalState() {
        long now = System.currentTimeMillis();

        if (now - lastActiveSnapshotRefreshMs >= 300_000L) {
            lastActiveSnapshotRefreshMs = now;
            long windowStart = now - (configManager.getActiveWindowDays() * 86_400_000L);
            int onlineCount = Bukkit.getOnlinePlayers().size();
            databaseManager.countActivePlayersAsync(windowStart).thenAccept(dbActive -> {
                int effectiveActive = Math.max(1, Math.max(dbActive, onlineCount));
                currentState.updateAndGet(s -> s == null ? null : s.withActivePlayersSnapshot(effectiveActive));
            });
        }

        EraDefinition current = getCurrentEra();
        if (isFinalEra()) {
            return;
        }

        UnlockMode mode = current.unlockMode();
        if (mode == UnlockMode.CALENDAR || mode == UnlockMode.HYBRID) {
            long durationMs = current.durationMillis();
            EraState state = currentState.get();
            if (durationMs > 0L && now >= state.eraStartedAtEpochMs() + durationMs) {
                advanceEra(false);
                return;
            }
        }

        if (mode == UnlockMode.MILESTONE || mode == UnlockMode.HYBRID) {
            if (!current.goals().isEmpty() && areAllGoalsComplete(current)) {
                advanceEra(false);
            }
        }
    }

    // --- Contribution & Milestone Engine ---

    public ContributionResult recordContribution(UUID playerUuid, String goalId, long requestedAmount) {
        if (requestedAmount <= 0L) {
            return new ContributionResult(ContributionResult.Status.INVALID_AMOUNT, null, 0, 0, 0, 0, 0, false);
        }

        EraDefinition unlockedFrom = null;
        EraDefinition unlockedTo = null;
        List<ThresholdNotification> pendingThresholds = new ArrayList<>();
        ContributionResult result;

        synchronized (stateMutationLock) {
            EraDefinition era = getCurrentEra();
            if (isFinalEra()) {
                return new ContributionResult(ContributionResult.Status.FINAL_ERA, null, 0, 0, 0, 0, 0, false);
            }

            Optional<MilestoneGoal> goalOpt = era.findGoal(goalId);
            if (goalOpt.isEmpty()) {
                return new ContributionResult(ContributionResult.Status.GOAL_NOT_FOUND, null, 0, 0, 0, 0, 0, false);
            }

            MilestoneGoal goal = goalOpt.get();
            long effectiveTarget = getEffectiveTarget(goal);
            long personalCap = getPersonalCap(goal, effectiveTarget);

            AtomicLong globalCounter = goalProgressCache.computeIfAbsent(goal.id(), k -> new AtomicLong(0L));
            long currentGlobal = globalCounter.get();

            if (currentGlobal >= effectiveTarget) {
                return new ContributionResult(
                        ContributionResult.Status.GOAL_ALREADY_COMPLETE,
                        goal, 0L, currentGlobal, effectiveTarget, personalCap, 0L, false
                );
            }

            ConcurrentHashMap<UUID, AtomicLong> goalPlayers =
                    playerContributionsCache.computeIfAbsent(goal.id(), k -> new ConcurrentHashMap<>());
            AtomicLong playerCounter = goalPlayers.computeIfAbsent(playerUuid, k -> new AtomicLong(0L));
            long currentPlayerContrib = playerCounter.get();

            long remainingPersonal = Math.max(0L, personalCap - currentPlayerContrib);
            if (remainingPersonal <= 0L) {
                return new ContributionResult(
                        ContributionResult.Status.PERSONAL_CAP_REACHED,
                        goal, 0L, currentGlobal, effectiveTarget, personalCap, 0L, false
                );
            }

            long remainingGlobal = Math.max(0L, effectiveTarget - currentGlobal);
            long accepted = Math.min(requestedAmount, Math.min(remainingPersonal, remainingGlobal));
            if (accepted <= 0L) {
                return new ContributionResult(
                        ContributionResult.Status.GOAL_ALREADY_COMPLETE,
                        goal, 0L, currentGlobal, effectiveTarget, personalCap, remainingPersonal, false
                );
            }

            long newGlobal = globalCounter.addAndGet(accepted);
            long newPlayerTotal = playerCounter.addAndGet(accepted);
            long newRemainingPersonal = Math.max(0L, personalCap - newPlayerTotal);

            Set<Integer> notified = notifiedThresholdsCache.computeIfAbsent(goal.id(), k -> ConcurrentHashMap.newKeySet());
            double newPercent = (newGlobal * 100.0) / effectiveTarget;
            for (int threshold : configManager.getMilestoneThresholds()) {
                if (newPercent >= threshold && notified.add(threshold)) {
                    pendingThresholds.add(new ThresholdNotification(era, goal, threshold, newGlobal, effectiveTarget));
                }
            }

            databaseManager.saveMilestoneProgressAsync(era.id(), goal.id(), newGlobal, notified);
            databaseManager.savePlayerContributionAsync(era.id(), goal.id(), playerUuid, newPlayerTotal);

            boolean shouldUnlock = (era.unlockMode() == UnlockMode.MILESTONE || era.unlockMode() == UnlockMode.HYBRID)
                    && areAllGoalsComplete(era);

            if (shouldUnlock) {
                Optional<EraDefinition> nextOpt = getNextEra();
                if (nextOpt.isPresent()) {
                    unlockedFrom = era;
                    unlockedTo = nextOpt.get();
                    transitionToLocked(unlockedTo);
                }
            }

            result = new ContributionResult(
                    ContributionResult.Status.ACCEPTED,
                    goal, accepted, newGlobal, effectiveTarget, personalCap, newRemainingPersonal, unlockedTo != null
            );
        }

        for (ThresholdNotification tn : pendingThresholds) {
            for (EraTransitionListener listener : listeners) {
                listener.onMilestoneThresholdReached(tn.era(), tn.goal(), tn.threshold(), tn.current(), tn.target());
            }
        }
        if (unlockedTo != null) {
            fireEraUnlocked(unlockedFrom, unlockedTo, false);
        } else {
            fireProgressChanged(getCurrentEra());
        }

        return result;
    }

    public List<ContributionResult> recordTypedAction(UUID playerUuid, GoalType type, String targetKey, long amount) {
        EraDefinition era = getCurrentEra();
        if (isFinalEra() || era.goals().isEmpty()) {
            return List.of();
        }
        List<ContributionResult> results = new ArrayList<>();
        for (MilestoneGoal goal : era.goals()) {
            if (goal.type() == type && goal.matchesKey(targetKey)) {
                results.add(recordContribution(playerUuid, goal.id(), amount));
            }
        }
        return results;
    }

    // --- Admin Controls ---

    public Optional<EraDefinition> advanceEra(boolean adminOverride) {
        EraDefinition previous;
        EraDefinition next;
        synchronized (stateMutationLock) {
            previous = getCurrentEra();
            Optional<EraDefinition> nextOpt = getNextEra();
            if (nextOpt.isEmpty()) {
                return Optional.empty();
            }
            next = nextOpt.get();
            transitionToLocked(next);
        }
        fireEraUnlocked(previous, next, adminOverride);
        return Optional.of(next);
    }

    public Optional<EraDefinition> setEra(String eraId, boolean adminOverride) {
        Optional<EraDefinition> targetOpt = configManager.getEraById(eraId);
        if (targetOpt.isEmpty()) {
            return Optional.empty();
        }
        EraDefinition previous;
        EraDefinition target = targetOpt.get();
        synchronized (stateMutationLock) {
            previous = getCurrentEra();
            transitionToLocked(target);
        }
        fireEraUnlocked(previous, target, adminOverride);
        return Optional.of(target);
    }

    public ContributionResult adminAddProgress(String goalId, long amount) {
        if (amount <= 0L) {
            return new ContributionResult(ContributionResult.Status.INVALID_AMOUNT, null, 0, 0, 0, 0, 0, false);
        }

        EraDefinition unlockedFrom = null;
        EraDefinition unlockedTo = null;
        ContributionResult result;

        synchronized (stateMutationLock) {
            EraDefinition era = getCurrentEra();
            Optional<MilestoneGoal> goalOpt = era.findGoal(goalId);
            if (goalOpt.isEmpty()) {
                return new ContributionResult(ContributionResult.Status.GOAL_NOT_FOUND, null, 0, 0, 0, 0, 0, false);
            }

            MilestoneGoal goal = goalOpt.get();
            long effectiveTarget = getEffectiveTarget(goal);
            AtomicLong counter = goalProgressCache.computeIfAbsent(goal.id(), k -> new AtomicLong(0L));
            long current = counter.get();
            long newGlobal = Math.min(effectiveTarget, current + amount);
            long accepted = Math.max(0L, newGlobal - current);
            counter.set(newGlobal);

            Set<Integer> notified = notifiedThresholdsCache.computeIfAbsent(goal.id(), k -> ConcurrentHashMap.newKeySet());
            databaseManager.saveMilestoneProgressAsync(era.id(), goal.id(), newGlobal, notified);

            boolean shouldUnlock = !isFinalEra()
                    && (era.unlockMode() == UnlockMode.MILESTONE || era.unlockMode() == UnlockMode.HYBRID)
                    && areAllGoalsComplete(era);

            if (shouldUnlock) {
                Optional<EraDefinition> nextOpt = getNextEra();
                if (nextOpt.isPresent()) {
                    unlockedFrom = era;
                    unlockedTo = nextOpt.get();
                    transitionToLocked(unlockedTo);
                }
            }

            result = new ContributionResult(
                    ContributionResult.Status.ACCEPTED,
                    goal, accepted, newGlobal, effectiveTarget, effectiveTarget, 0L, unlockedTo != null
            );
        }

        if (unlockedTo != null) {
            fireEraUnlocked(unlockedFrom, unlockedTo, true);
        } else {
            fireProgressChanged(getCurrentEra());
        }
        return result;
    }

    private void transitionToLocked(EraDefinition targetEra) {
        int activeSnapshot = currentState.get() != null ? currentState.get().activePlayersSnapshot() : 1;
        EraState nextState = new EraState(targetEra.id(), System.currentTimeMillis(), activeSnapshot);
        currentState.set(nextState);

        goalProgressCache.clear();
        notifiedThresholdsCache.clear();
        playerContributionsCache.clear();

        databaseManager.clearEraProgressAsync(targetEra.id());
        databaseManager.saveEraStateAsync(nextState);
        logger.info("Transitioned server era to '{}' ({}).", targetEra.id(), targetEra.displayName());
    }

    private void fireEraUnlocked(EraDefinition previous, EraDefinition next, boolean adminOverride) {
        for (EraTransitionListener listener : listeners) {
            try {
                listener.onEraUnlocked(previous, next, adminOverride);
            } catch (Throwable t) {
                logger.error("Error in EraTransitionListener.onEraUnlocked", t);
            }
        }
    }

    private void fireProgressChanged(EraDefinition era) {
        for (EraTransitionListener listener : listeners) {
            try {
                listener.onProgressChanged(era);
            } catch (Throwable t) {
                logger.error("Error in EraTransitionListener.onProgressChanged", t);
            }
        }
    }

    // --- Dynamic Scaling & Cap Calculations ---

    public long getEffectiveTarget(MilestoneGoal goal) {
        if (!configManager.isScalingEnabled()) {
            return goal.baseTarget();
        }
        EraState state = currentState.get();
        int active = state != null ? state.activePlayersSnapshot() : configManager.getScalingBaselinePlayers();
        int clampedActive = Math.clamp(active, configManager.getScalingMinPlayers(), configManager.getScalingMaxPlayers());
        double ratio = (double) clampedActive / configManager.getScalingBaselinePlayers();
        double scaled = goal.baseTarget() * Math.pow(ratio, configManager.getScalingExponent());
        long target = Math.max(1L, Math.round(scaled));
        if (goal.type() == GoalType.UNIQUE_PLAYERS_ADVANCEMENT) {
            return Math.max(1L, Math.min(target, clampedActive));
        }
        return target;
    }

    public long getPersonalCap(MilestoneGoal goal, long effectiveTarget) {
        if (goal.type() == GoalType.UNIQUE_PLAYERS_ADVANCEMENT) {
            return 1L;
        }
        if (goal.maxPercentPerPlayer() >= 100.0) {
            return effectiveTarget;
        }
        return Math.max(1L, (long) Math.ceil(effectiveTarget * (goal.maxPercentPerPlayer() / 100.0)));
    }

    public long getPersonalCap(MilestoneGoal goal) {
        return getPersonalCap(goal, getEffectiveTarget(goal));
    }

    public long getGoalProgress(String goalId) {
        AtomicLong counter = goalProgressCache.get(goalId);
        return counter == null ? 0L : counter.get();
    }

    public long getPlayerContribution(UUID playerUuid, String goalId) {
        ConcurrentHashMap<UUID, AtomicLong> goalPlayers = playerContributionsCache.get(goalId);
        if (goalPlayers == null) {
            return 0L;
        }
        AtomicLong counter = goalPlayers.get(playerUuid);
        return counter == null ? 0L : counter.get();
    }

    public long getRemainingPersonalCap(UUID playerUuid, MilestoneGoal goal) {
        long cap = getPersonalCap(goal);
        long contributed = getPlayerContribution(playerUuid, goal.id());
        return Math.max(0L, cap - contributed);
    }

    private boolean areAllGoalsComplete(EraDefinition era) {
        if (era.goals().isEmpty()) {
            return false;
        }
        for (MilestoneGoal goal : era.goals()) {
            if (getGoalProgress(goal.id()) < getEffectiveTarget(goal)) {
                return false;
            }
        }
        return true;
    }

    // --- State & Progress Queries ---

    public EraState getEraState() {
        return currentState.get();
    }

    public EraDefinition getCurrentEra() {
        EraState state = currentState.get();
        if (state == null) {
            return configManager.getEras().getFirst();
        }
        return configManager.getEraById(state.currentEraId())
                .orElseGet(() -> configManager.getEras().getFirst());
    }

    public int getCurrentEraIndex() {
        return getCurrentEra().index();
    }

    public Optional<EraDefinition> getNextEra() {
        return configManager.getEraByIndex(getCurrentEra().index() + 1);
    }

    public boolean isFinalEra() {
        return getNextEra().isEmpty();
    }

    public double getMilestoneProgressPercent() {
        EraDefinition era = getCurrentEra();
        if (isFinalEra()) {
            return 100.0;
        }
        if (era.goals().isEmpty()) {
            return 0.0;
        }
        double sum = 0.0;
        for (MilestoneGoal goal : era.goals()) {
            long target = getEffectiveTarget(goal);
            long current = Math.min(target, getGoalProgress(goal.id()));
            sum += (current * 100.0) / target;
        }
        return sum / era.goals().size();
    }

    public double getCalendarProgressPercent() {
        EraDefinition era = getCurrentEra();
        if (isFinalEra()) {
            return 100.0;
        }
        long durationMs = era.durationMillis();
        if (durationMs <= 0L) {
            return 0.0;
        }
        long elapsed = Math.max(0L, System.currentTimeMillis() - currentState.get().eraStartedAtEpochMs());
        return Math.clamp((elapsed * 100.0) / durationMs, 0.0, 100.0);
    }

    public double getOverallProgressPercent() {
        if (isFinalEra()) {
            return 100.0;
        }
        EraDefinition era = getCurrentEra();
        return switch (era.unlockMode()) {
            case CALENDAR -> getCalendarProgressPercent();
            case MILESTONE -> getMilestoneProgressPercent();
            case HYBRID -> Math.max(getMilestoneProgressPercent(), getCalendarProgressPercent());
        };
    }

    public long getTimeRemainingMillis() {
        if (isFinalEra()) {
            return 0L;
        }
        EraDefinition era = getCurrentEra();
        if (era.unlockMode() == UnlockMode.MILESTONE || era.durationMillis() <= 0L) {
            return -1L;
        }
        long unlockAt = currentState.get().eraStartedAtEpochMs() + era.durationMillis();
        return Math.max(0L, unlockAt - System.currentTimeMillis());
    }

    // --- Gating Queries ---

    public boolean isDimensionLocked(World.Environment environment) {
        return getCurrentEra().locks().isDimensionLocked(environment);
    }

    public boolean isEndPortalFramesLocked() {
        return getCurrentEra().locks().lockEndPortalFrames();
    }

    public boolean isCraftingLocked(Material material) {
        return getCurrentEra().locks().isCraftingLocked(material);
    }

    public boolean isSmithingLocked(Material material) {
        return getCurrentEra().locks().isSmithingLocked(material);
    }

    public boolean isVillagerTradeMaterialLocked(Material material) {
        return getCurrentEra().locks().isVillagerTradeMaterialLocked(material);
    }

    public boolean isVillagerTradeEnchantmentLocked(String namespacedKey) {
        return getCurrentEra().locks().isVillagerTradeEnchantmentLocked(namespacedKey);
    }

    public int getMaxEnchantLevel() {
        return getCurrentEra().locks().maxEnchantLevel();
    }

    public int getMaxEnchantTier() {
        return getCurrentEra().locks().maxEnchantTier();
    }

    // --- Race-Free Online Player Profile Cache ---

    public void markPlayerConnected(UUID playerUuid) {
        activeSessions.put(playerUuid, sessionSequence.incrementAndGet());
    }

    public boolean isPlayerSessionActive(UUID playerUuid) {
        return activeSessions.containsKey(playerUuid);
    }

    public CompletableFuture<PlayerProfile> loadOnlineProfile(UUID playerUuid) {
        PlayerProfile existing = onlineProfiles.get(playerUuid);
        if (existing != null) {
            existing.touchLastSeen(System.currentTimeMillis());
            return CompletableFuture.completedFuture(existing);
        }

        // Ensure a session token exists if called from a hot-reload or command before Join LOWEST ran
        Long sessionToken = activeSessions.computeIfAbsent(playerUuid, k -> sessionSequence.incrementAndGet());

        return inFlightProfileLoads.computeIfAbsent(playerUuid, uuid -> {
            CompletableFuture<PlayerProfile> loadFuture = databaseManager
                    .loadOrCreateProfileAsync(uuid, configManager.isBossBarDefaultEnabled())
                    .thenApply(profile -> {
                        // Only cache if the exact same session is still connected (prevents fast-quit memory leaks)
                        if (sessionToken.equals(activeSessions.get(uuid))) {
                            PlayerProfile prior = onlineProfiles.putIfAbsent(uuid, profile);
                            return prior != null ? prior : profile;
                        }
                        return profile;
                    });

            loadFuture.whenComplete((res, err) -> inFlightProfileLoads.remove(uuid, loadFuture));
            return loadFuture;
        });
    }

    public Optional<PlayerProfile> getOnlineProfile(UUID playerUuid) {
        return Optional.ofNullable(onlineProfiles.get(playerUuid));
    }

    public void saveProfile(PlayerProfile profile) {
        if (profile != null) {
            databaseManager.saveProfileAsync(profile);
        }
    }

    public void saveProfileImmediate(PlayerProfile profile) {
        if (profile != null) {
            databaseManager.saveProfileImmediateAsync(profile);
        }
    }

    public void unloadOnlineProfile(UUID playerUuid) {
        activeSessions.remove(playerUuid);
        inFlightProfileLoads.remove(playerUuid);
        PlayerProfile removed = onlineProfiles.remove(playerUuid);
        if (removed != null) {
            removed.touchLastSeen(System.currentTimeMillis());
            databaseManager.saveProfileImmediateAsync(removed);
        }
    }

    public void onConfigReloaded() {
        EraState state = currentState.get();
        if (state != null && configManager.getEraById(state.currentEraId()).isEmpty()) {
            EraDefinition fallback = configManager.getEras().getFirst();
            logger.warn("Active era '{}' was removed from eras.yml during reload; switching to '{}'.",
                    state.currentEraId(), fallback.id());
            setEra(fallback.id(), true);
        }
    }

    private record ThresholdNotification(
            EraDefinition era,
            MilestoneGoal goal,
            int threshold,
            long current,
            long target
    ) {
    }
}