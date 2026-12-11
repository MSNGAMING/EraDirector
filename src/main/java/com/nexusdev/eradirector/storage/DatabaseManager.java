package com.nexusdev.eradirector.storage;

import com.nexusdev.eradirector.config.ConfigManager;
import com.nexusdev.eradirector.model.EraState;
import com.nexusdev.eradirector.model.PlayerProfile;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

public final class DatabaseManager {

    private static final long BATCH_FLUSH_INTERVAL_SECONDS = 5L;

    private final Plugin plugin;
    private final ConfigManager configManager;
    private final Logger logger;

    private HikariDataSource dataSource;
    private volatile ScheduledTask batchFlushTask;

    // Single-writer serialized queue drained exclusively on Paper/Folia AsyncScheduler
    private final ConcurrentLinkedQueue<Runnable> writeQueue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    // Dirty-set coalescing maps (flushed every 5s in one atomic SQLite transaction)
    private final ConcurrentHashMap<MilestoneKey, MilestoneSnapshot> dirtyMilestones = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ContribKey, Long> dirtyContributions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ProfileSnapshot> dirtyProfiles = new ConcurrentHashMap<>();

    public record LoadedMilestoneRow(long currentAmount, Set<Integer> notifiedThresholds) {
    }

    private record MilestoneKey(String eraId, String goalId) {
    }

    private record MilestoneSnapshot(long currentAmount, String serializedThresholds) {
    }

    private record ContribKey(String eraId, String goalId, UUID playerUuid) {
    }

    private record ProfileSnapshot(
            UUID playerUuid,
            long firstJoin,
            long lastSeen,
            long playtimeSeconds,
            int bossbarEnabled,
            int catchupGraduated,
            String claimedKits
    ) {
        static ProfileSnapshot from(PlayerProfile profile) {
            return new ProfileSnapshot(
                    profile.getPlayerUuid(),
                    profile.getFirstJoinEpochMs(),
                    profile.getLastSeenEpochMs(),
                    profile.getPlaytimeSeconds(),
                    profile.isBossbarEnabled() ? 1 : 0,
                    profile.isCatchupGraduated() ? 1 : 0,
                    String.join(",", profile.getClaimedKitsSnapshot())
            );
        }
    }

    public DatabaseManager(Plugin plugin, ConfigManager configManager) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.logger = plugin.getSLF4JLogger();
    }

    public void initialize() throws SQLException {
        File dbFile = configManager.getSqliteFile();
        File parent = dbFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IllegalStateException("Failed to create plugin data directory: " + parent.getAbsolutePath());
        }

        int effectivePoolSize = Math.max(4, configManager.getPoolSize());
        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("EraDirector-SQLite");
        hikari.setDriverClassName("org.sqlite.JDBC");
        // Apply PRAGMAs natively via sqlite-jdbc URL parameters so multi-statement init SQL never drops busy_timeout
        hikari.setJdbcUrl("jdbc:sqlite:" + dbFile.getAbsolutePath()
                + "?journal_mode=WAL&synchronous=NORMAL&foreign_keys=ON&busy_timeout=5000");
        hikari.setMaximumPoolSize(effectivePoolSize);
        hikari.setConnectionTimeout(10_000L);

        this.dataSource = new HikariDataSource(hikari);
        verifyPragmasAndCreateSchema();
        startBatchFlusher();
    }

    private void verifyPragmasAndCreateSchema() throws SQLException {
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            String journalMode = "unknown";
            int busyTimeout = -1;
            try (ResultSet rs = stmt.executeQuery("PRAGMA journal_mode;")) {
                if (rs.next()) {
                    journalMode = rs.getString(1);
                }
            }
            try (ResultSet rs = stmt.executeQuery("PRAGMA busy_timeout;")) {
                if (rs.next()) {
                    busyTimeout = rs.getInt(1);
                }
            }

            if (!"wal".equalsIgnoreCase(journalMode) || busyTimeout < 5000) {
                logger.warn("SQLite PRAGMAs did not match expected values (journal_mode={}, busy_timeout={}ms).",
                        journalMode, busyTimeout);
            } else {
                logger.info("SQLite ready (journal_mode={}, busy_timeout={}ms, pool_size={}).",
                        journalMode, busyTimeout, dataSource.getMaximumPoolSize());
            }

            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS era_state (
                        id INTEGER PRIMARY KEY CHECK (id = 1),
                        current_era_id TEXT NOT NULL,
                        era_started_at INTEGER NOT NULL,
                        active_players_snapshot INTEGER NOT NULL
                    )
                    """);

            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS milestone_progress (
                        era_id TEXT NOT NULL,
                        goal_id TEXT NOT NULL,
                        current_amount INTEGER NOT NULL DEFAULT 0,
                        notified_thresholds TEXT NOT NULL DEFAULT '',
                        PRIMARY KEY (era_id, goal_id)
                    )
                    """);

            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS player_contributions (
                        era_id TEXT NOT NULL,
                        goal_id TEXT NOT NULL,
                        player_uuid TEXT NOT NULL,
                        contributed_amount INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY (era_id, goal_id, player_uuid)
                    )
                    """);

            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS player_profiles (
                        player_uuid TEXT PRIMARY KEY,
                        first_join INTEGER NOT NULL,
                        last_seen INTEGER NOT NULL,
                        playtime_seconds INTEGER NOT NULL DEFAULT 0,
                        bossbar_enabled INTEGER NOT NULL DEFAULT 1,
                        catchup_graduated INTEGER NOT NULL DEFAULT 0,
                        claimed_kits TEXT NOT NULL DEFAULT ''
                    )
                    """);

            stmt.execute("""
                    CREATE INDEX IF NOT EXISTS idx_profiles_last_seen
                    ON player_profiles (last_seen)
                    """);
        }
    }

    private void startBatchFlusher() {
        this.batchFlushTask = Bukkit.getAsyncScheduler().runAtFixedRate(
                plugin,
                task -> enqueueDirtyBatch(),
                BATCH_FLUSH_INTERVAL_SECONDS,
                BATCH_FLUSH_INTERVAL_SECONDS,
                TimeUnit.SECONDS
        );
    }

    // --- Synchronous Startup Loaders (called once during onEnable before listeners register) ---

    public Optional<EraState> loadEraStateSync() {
        String sql = "SELECT current_era_id, era_started_at, active_players_snapshot FROM era_state WHERE id = 1";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                return Optional.of(new EraState(
                        rs.getString("current_era_id"),
                        rs.getLong("era_started_at"),
                        rs.getInt("active_players_snapshot")
                ));
            }
        } catch (SQLException ex) {
            logger.error("Failed to load era_state from SQLite", ex);
        }
        return Optional.empty();
    }

    public Map<String, LoadedMilestoneRow> loadMilestoneProgressSync(String eraId) {
        Map<String, LoadedMilestoneRow> results = new HashMap<>();
        String sql = "SELECT goal_id, current_amount, notified_thresholds FROM milestone_progress WHERE era_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, eraId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String goalId = rs.getString("goal_id");
                    long amount = rs.getLong("current_amount");
                    Set<Integer> thresholds = parseIntSet(rs.getString("notified_thresholds"));
                    results.put(goalId, new LoadedMilestoneRow(amount, thresholds));
                }
            }
        } catch (SQLException ex) {
            logger.error("Failed to load milestone_progress for era '{}'", eraId, ex);
        }
        return results;
    }

    public Map<String, ConcurrentHashMap<UUID, Long>> loadPlayerContributionsSync(String eraId) {
        Map<String, ConcurrentHashMap<UUID, Long>> results = new HashMap<>();
        String sql = "SELECT goal_id, player_uuid, contributed_amount FROM player_contributions WHERE era_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, eraId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String goalId = rs.getString("goal_id");
                    UUID uuid = UUID.fromString(rs.getString("player_uuid"));
                    long amount = rs.getLong("contributed_amount");
                    results.computeIfAbsent(goalId, k -> new ConcurrentHashMap<>()).put(uuid, amount);
                }
            }
        } catch (SQLException ex) {
            logger.error("Failed to load player_contributions for era '{}'", eraId, ex);
        }
        return results;
    }

    public int countActivePlayersSync(long sinceEpochMs) {
        String sql = "SELECT COUNT(*) AS cnt FROM player_profiles WHERE last_seen >= ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, sinceEpochMs);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt("cnt");
                }
            }
        } catch (SQLException ex) {
            logger.error("Failed to count active players", ex);
        }
        return 0;
    }

    // --- Concurrent WAL Async Reads ---

    public CompletableFuture<Integer> countActivePlayersAsync(long sinceEpochMs) {
        CompletableFuture<Integer> future = new CompletableFuture<>();
        if (shuttingDown.get() || dataSource == null || dataSource.isClosed()) {
            future.complete(0);
            return future;
        }
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            try {
                future.complete(countActivePlayersSync(sinceEpochMs));
            } catch (Throwable t) {
                logger.error("Async active player count failed", t);
                future.complete(0);
            }
        });
        return future;
    }

    public CompletableFuture<PlayerProfile> loadOrCreateProfileAsync(UUID playerUuid, boolean defaultBossbarEnabled) {
        CompletableFuture<PlayerProfile> future = new CompletableFuture<>();
        if (shuttingDown.get() || dataSource == null || dataSource.isClosed()) {
            long now = System.currentTimeMillis();
            future.complete(new PlayerProfile(playerUuid, now, now, 0L, defaultBossbarEnabled, false, Set.of()));
            return future;
        }

        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            // If a batched snapshot is pending in memory (e.g., player relogged within 5s), read it first
            ProfileSnapshot pending = dirtyProfiles.get(playerUuid);
            if (pending != null) {
                PlayerProfile fromPending = new PlayerProfile(
                        playerUuid,
                        pending.firstJoin(),
                        System.currentTimeMillis(),
                        pending.playtimeSeconds(),
                        pending.bossbarEnabled() != 0,
                        pending.catchupGraduated() != 0,
                        parseStringSet(pending.claimedKits())
                );
                future.complete(fromPending);
                return;
            }

            String sql = """
                    SELECT first_join, last_seen, playtime_seconds, bossbar_enabled, catchup_graduated, claimed_kits
                    FROM player_profiles WHERE player_uuid = ?
                    """;
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerUuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        PlayerProfile loaded = new PlayerProfile(
                                playerUuid,
                                rs.getLong("first_join"),
                                rs.getLong("last_seen"),
                                rs.getLong("playtime_seconds"),
                                rs.getInt("bossbar_enabled") != 0,
                                rs.getInt("catchup_graduated") != 0,
                                parseStringSet(rs.getString("claimed_kits"))
                        );
                        loaded.touchLastSeen(System.currentTimeMillis());
                        future.complete(loaded);
                        return;
                    }
                }
            } catch (SQLException ex) {
                logger.error("Failed to load profile for {}", playerUuid, ex);
            }

            long now = System.currentTimeMillis();
            PlayerProfile created = new PlayerProfile(playerUuid, now, now, 0L, defaultBossbarEnabled, false, Set.of());
            saveProfileAsync(created);
            future.complete(created);
        });

        return future;
    }

    // --- Coalesced Batched Writes (High-Frequency Hot Path) ---

    public void saveMilestoneProgressAsync(String eraId, String goalId, long currentAmount, Set<Integer> notifiedThresholds) {
        String serializedThresholds = notifiedThresholds.stream()
                .sorted()
                .map(String::valueOf)
                .collect(Collectors.joining(","));
        dirtyMilestones.put(new MilestoneKey(eraId, goalId), new MilestoneSnapshot(currentAmount, serializedThresholds));
    }

    public void savePlayerContributionAsync(String eraId, String goalId, UUID playerUuid, long totalContributed) {
        dirtyContributions.put(new ContribKey(eraId, goalId, playerUuid), totalContributed);
    }

    public void saveProfileAsync(PlayerProfile profile) {
        dirtyProfiles.put(profile.getPlayerUuid(), ProfileSnapshot.from(profile));
    }

    // --- Immediate Non-Batched Writes (Anti-Dupe & State Transitions) ---

    public void saveProfileImmediateAsync(PlayerProfile profile) {
        ProfileSnapshot snap = ProfileSnapshot.from(profile);
        dirtyProfiles.remove(snap.playerUuid());
        enqueueWrite(() -> executeProfileUpsert(snap));
    }

    public void saveEraStateAsync(EraState state) {
        enqueueWrite(() -> {
            String sql = """
                    INSERT INTO era_state (id, current_era_id, era_started_at, active_players_snapshot)
                    VALUES (1, ?, ?, ?)
                    ON CONFLICT(id) DO UPDATE SET
                        current_era_id = excluded.current_era_id,
                        era_started_at = excluded.era_started_at,
                        active_players_snapshot = excluded.active_players_snapshot
                    """;
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, state.currentEraId());
                ps.setLong(2, state.eraStartedAtEpochMs());
                ps.setInt(3, state.activePlayersSnapshot());
                ps.executeUpdate();
            } catch (SQLException ex) {
                logger.error("Failed to persist era_state {}", state, ex);
            }
        });
    }

    public void clearEraProgressAsync(String eraId) {
        dirtyMilestones.keySet().removeIf(k -> k.eraId().equals(eraId));
        dirtyContributions.keySet().removeIf(k -> k.eraId().equals(eraId));

        enqueueWrite(() -> {
            try (Connection conn = dataSource.getConnection()) {
                conn.setAutoCommit(false);
                try {
                    try (PreparedStatement ps1 = conn.prepareStatement("DELETE FROM milestone_progress WHERE era_id = ?")) {
                        ps1.setString(1, eraId);
                        ps1.executeUpdate();
                    }
                    try (PreparedStatement ps2 = conn.prepareStatement("DELETE FROM player_contributions WHERE era_id = ?")) {
                        ps2.setString(1, eraId);
                        ps2.executeUpdate();
                    }
                    conn.commit();
                } catch (SQLException ex) {
                    conn.rollback();
                    throw ex;
                } finally {
                    conn.setAutoCommit(true);
                }
            } catch (SQLException ex) {
                logger.error("Failed to clear persisted progress for era '{}'", eraId, ex);
            }
        });
    }

    private void enqueueDirtyBatch() {
        if (dirtyMilestones.isEmpty() && dirtyContributions.isEmpty() && dirtyProfiles.isEmpty()) {
            return;
        }

        Map<MilestoneKey, MilestoneSnapshot> milestonesBatch = drainMap(dirtyMilestones);
        Map<ContribKey, Long> contribsBatch = drainMap(dirtyContributions);
        Map<UUID, ProfileSnapshot> profilesBatch = drainMap(dirtyProfiles);

        if (milestonesBatch.isEmpty() && contribsBatch.isEmpty() && profilesBatch.isEmpty()) {
            return;
        }

        enqueueWrite(() -> executeCombinedBatch(milestonesBatch, contribsBatch, profilesBatch));
    }

    private void executeCombinedBatch(
            Map<MilestoneKey, MilestoneSnapshot> milestonesBatch,
            Map<ContribKey, Long> contribsBatch,
            Map<UUID, ProfileSnapshot> profilesBatch
    ) {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                if (!milestonesBatch.isEmpty()) {
                    String sql = """
                            INSERT INTO milestone_progress (era_id, goal_id, current_amount, notified_thresholds)
                            VALUES (?, ?, ?, ?)
                            ON CONFLICT(era_id, goal_id) DO UPDATE SET
                                current_amount = excluded.current_amount,
                                notified_thresholds = excluded.notified_thresholds
                            """;
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        for (Map.Entry<MilestoneKey, MilestoneSnapshot> e : milestonesBatch.entrySet()) {
                            ps.setString(1, e.getKey().eraId());
                            ps.setString(2, e.getKey().goalId());
                            ps.setLong(3, e.getValue().currentAmount());
                            ps.setString(4, e.getValue().serializedThresholds());
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                }

                if (!contribsBatch.isEmpty()) {
                    String sql = """
                            INSERT INTO player_contributions (era_id, goal_id, player_uuid, contributed_amount)
                            VALUES (?, ?, ?, ?)
                            ON CONFLICT(era_id, goal_id, player_uuid) DO UPDATE SET
                                contributed_amount = excluded.contributed_amount
                            """;
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        for (Map.Entry<ContribKey, Long> e : contribsBatch.entrySet()) {
                            ps.setString(1, e.getKey().eraId());
                            ps.setString(2, e.getKey().goalId());
                            ps.setString(3, e.getKey().playerUuid().toString());
                            ps.setLong(4, e.getValue());
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                }

                if (!profilesBatch.isEmpty()) {
                    String sql = """
                            INSERT INTO player_profiles
                                (player_uuid, first_join, last_seen, playtime_seconds, bossbar_enabled, catchup_graduated, claimed_kits)
                            VALUES (?, ?, ?, ?, ?, ?, ?)
                            ON CONFLICT(player_uuid) DO UPDATE SET
                                last_seen = excluded.last_seen,
                                playtime_seconds = excluded.playtime_seconds,
                                bossbar_enabled = excluded.bossbar_enabled,
                                catchup_graduated = excluded.catchup_graduated,
                                claimed_kits = excluded.claimed_kits
                            """;
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        for (ProfileSnapshot snap : profilesBatch.values()) {
                            ps.setString(1, snap.playerUuid().toString());
                            ps.setLong(2, snap.firstJoin());
                            ps.setLong(3, snap.lastSeen());
                            ps.setLong(4, snap.playtimeSeconds());
                            ps.setInt(5, snap.bossbarEnabled());
                            ps.setInt(6, snap.catchupGraduated());
                            ps.setString(7, snap.claimedKits());
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                }

                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException ex) {
            logger.error("Failed to commit batched SQLite transaction", ex);
        }
    }

    private void executeProfileUpsert(ProfileSnapshot snap) {
        String sql = """
                INSERT INTO player_profiles
                    (player_uuid, first_join, last_seen, playtime_seconds, bossbar_enabled, catchup_graduated, claimed_kits)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(player_uuid) DO UPDATE SET
                    last_seen = excluded.last_seen,
                    playtime_seconds = excluded.playtime_seconds,
                    bossbar_enabled = excluded.bossbar_enabled,
                    catchup_graduated = excluded.catchup_graduated,
                    claimed_kits = excluded.claimed_kits
                """;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, snap.playerUuid().toString());
            ps.setLong(2, snap.firstJoin());
            ps.setLong(3, snap.lastSeen());
            ps.setLong(4, snap.playtimeSeconds());
            ps.setInt(5, snap.bossbarEnabled());
            ps.setInt(6, snap.catchupGraduated());
            ps.setString(7, snap.claimedKits());
            ps.executeUpdate();
        } catch (SQLException ex) {
            logger.error("Failed to immediately persist player_profile for {}", snap.playerUuid(), ex);
        }
    }

    private static <K, V> Map<K, V> drainMap(ConcurrentHashMap<K, V> source) {
        Map<K, V> drained = new HashMap<>();
        for (K key : source.keySet()) {
            V val = source.remove(key);
            if (val != null) {
                drained.put(key, val);
            }
        }
        return drained;
    }

    private void enqueueWrite(Runnable task) {
        if (dataSource == null || dataSource.isClosed()) {
            return;
        }
        writeQueue.add(task);
        if (!shuttingDown.get()) {
            scheduleDrain();
        }
    }

    private void scheduleDrain() {
        if (draining.compareAndSet(false, true)) {
            Bukkit.getAsyncScheduler().runNow(plugin, scheduledTask -> drainQueue());
        }
    }

    private void drainQueue() {
        try {
            Runnable job;
            while ((job = writeQueue.poll()) != null) {
                try {
                    job.run();
                } catch (Throwable t) {
                    logger.error("Uncaught exception in SQLite async write task", t);
                }
            }
        } finally {
            draining.set(false);
            if (!writeQueue.isEmpty() && !shuttingDown.get()) {
                scheduleDrain();
            }
        }
    }

    public void flushAndClose() {
        shuttingDown.set(true);
        if (batchFlushTask != null) {
            batchFlushTask.cancel();
            batchFlushTask = null;
        }

        // Convert any remaining coalesced dirty rows into a final batch job
        enqueueDirtyBatch();

        long deadline = System.currentTimeMillis() + 5_000L;
        while (draining.get() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        if (dataSource != null && !dataSource.isClosed()) {
            Runnable job;
            while ((job = writeQueue.poll()) != null) {
                try {
                    job.run();
                } catch (Throwable t) {
                    logger.error("Error flushing SQLite write during shutdown", t);
                }
            }
            dataSource.close();
            logger.info("SQLite database flushed and closed cleanly.");
        }
    }

    private static Set<Integer> parseIntSet(String csv) {
        Set<Integer> result = new HashSet<>();
        if (csv == null || csv.isBlank()) {
            return result;
        }
        for (String part : csv.split(",")) {
            try {
                result.add(Integer.parseInt(part.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return result;
    }

    private static Set<String> parseStringSet(String csv) {
        if (csv == null || csv.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
    }
}