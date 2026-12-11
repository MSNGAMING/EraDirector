package com.nexusdev.eradirector.config;

import com.nexusdev.eradirector.model.CatchUpKitItem;
import com.nexusdev.eradirector.model.EraDefinition;
import com.nexusdev.eradirector.model.EraLockConfig;
import com.nexusdev.eradirector.model.GoalType;
import com.nexusdev.eradirector.model.MilestoneGoal;
import com.nexusdev.eradirector.model.UnlockMode;
import net.kyori.adventure.bossbar.BossBar;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class ConfigManager {

    private final Plugin plugin;
    private final Logger logger;
    private final Messages messages;

    // Storage
    private String sqliteFileName = "eradirector.db";
    private int poolSize = 4;

    // Dynamic scaling
    private boolean scalingEnabled = true;
    private int scalingBaselinePlayers = 15;
    private int scalingMinPlayers = 4;
    private int scalingMaxPlayers = 150;
    private int activeWindowDays = 7;
    private double scalingExponent = 0.75;

    // Timers
    private int timerCheckIntervalSeconds = 10;
    private int playtimeTickSeconds = 30;

    // Feedback
    private long feedbackCooldownMillis = 2000L;
    private String blockedSoundKey = "minecraft:block.note_block.bass";
    private float blockedSoundVolume = 0.8f;
    private float blockedSoundPitch = 0.7f;

    // Catch-Up
    private boolean catchUpEnabled = true;
    private int catchUpMinEraIndex = 1;
    private double catchUpMaxPlaytimeHours = 12.0;
    private double catchUpMaxXpMultiplier = 2.0;
    private int catchUpAnvilDiscountPercent = 35;
    private int catchUpEnchantDiscountPercent = 30;

    // BossBar
    private boolean bossBarDefaultEnabled = true;
    private BossBar.Color bossBarColor = BossBar.Color.BLUE;
    private BossBar.Overlay bossBarOverlay = BossBar.Overlay.NOTCHED_10;
    private int bossBarUpdateIntervalSeconds = 5;
    private String bossBarTitleFormat = "<gold><bold><era_name></bold></gold> <dark_gray>|</dark_gray> <aqua><progress>%</aqua>";

    // Discord
    private boolean discordEnabled = false;
    private String discordWebhookUrl = "";
    private String discordUsername = "EraDirector";
    private boolean discordNotifyOnUnlock = true;
    private boolean discordNotifyOnAdminOverride = true;
    private List<Integer> milestoneThresholds = List.of(50, 90);

    // Ordered Eras
    private volatile List<EraDefinition> eras = List.of();
    private volatile Map<String, EraDefinition> erasById = Map.of();

    public ConfigManager(Plugin plugin) {
        this.plugin = plugin;
        this.logger = plugin.getSLF4JLogger();
        this.messages = new Messages(logger);
    }

    public void loadAll() {
        ensureDefaultResources();
        plugin.reloadConfig();
        loadMainConfig(plugin.getConfig());
        loadErasConfig();
    }

    private void ensureDefaultResources() {
        plugin.saveDefaultConfig();
        File erasFile = new File(plugin.getDataFolder(), "eras.yml");
        if (!erasFile.exists()) {
            plugin.saveResource("eras.yml", false);
        }
    }

    private void loadMainConfig(FileConfiguration cfg) {
        this.sqliteFileName = cfg.getString("storage.sqlite-file", "eradirector.db");
        this.poolSize = Math.max(4, cfg.getInt("storage.pool-size", 4));

        this.scalingEnabled = cfg.getBoolean("dynamic-scaling.enabled", true);
        this.scalingBaselinePlayers = Math.max(1, cfg.getInt("dynamic-scaling.baseline-players", 15));
        this.scalingMinPlayers = Math.max(1, cfg.getInt("dynamic-scaling.min-players", 4));
        this.scalingMaxPlayers = Math.max(this.scalingMinPlayers, cfg.getInt("dynamic-scaling.max-players", 150));
        this.activeWindowDays = Math.max(1, cfg.getInt("dynamic-scaling.active-window-days", 7));
        this.scalingExponent = Math.clamp(cfg.getDouble("dynamic-scaling.scale-exponent", 0.75), 0.1, 2.0);

        this.timerCheckIntervalSeconds = Math.max(2, cfg.getInt("timer.check-interval-seconds", 10));
        this.playtimeTickSeconds = Math.max(5, cfg.getInt("timer.playtime-tick-seconds", 30));

        this.feedbackCooldownMillis = Math.max(250L, cfg.getLong("feedback.cooldown-millis", 2000L));
        this.blockedSoundKey = cfg.getString("feedback.blocked-sound", "minecraft:block.note_block.bass");
        this.blockedSoundVolume = (float) Math.clamp(cfg.getDouble("feedback.blocked-sound-volume", 0.8), 0.0, 2.0);
        this.blockedSoundPitch = (float) Math.clamp(cfg.getDouble("feedback.blocked-sound-pitch", 0.7), 0.5, 2.0);

        this.catchUpEnabled = cfg.getBoolean("catchup.enabled", true);
        this.catchUpMinEraIndex = Math.max(0, cfg.getInt("catchup.min-era-index", 1));
        this.catchUpMaxPlaytimeHours = Math.max(0.5, cfg.getDouble("catchup.max-playtime-hours", 12.0));
        this.catchUpMaxXpMultiplier = Math.max(1.0, cfg.getDouble("catchup.max-xp-multiplier", 2.0));
        this.catchUpAnvilDiscountPercent = Math.clamp(cfg.getInt("catchup.anvil-discount-percent", 35), 0, 90);
        this.catchUpEnchantDiscountPercent = Math.clamp(cfg.getInt("catchup.enchant-discount-percent", 30), 0, 90);

        this.bossBarDefaultEnabled = cfg.getBoolean("bossbar.enabled-by-default", true);
        this.bossBarColor = parseBossBarColor(cfg.getString("bossbar.color", "BLUE"));
        this.bossBarOverlay = parseBossBarOverlay(cfg.getString("bossbar.overlay", "NOTCHED_10"));
        this.bossBarUpdateIntervalSeconds = Math.max(1, cfg.getInt("bossbar.update-interval-seconds", 5));
        this.bossBarTitleFormat = cfg.getString("bossbar.title-format", this.bossBarTitleFormat);

        this.discordEnabled = cfg.getBoolean("discord.enabled", false);
        this.discordWebhookUrl = cfg.getString("discord.webhook-url", "").trim();
        this.discordUsername = cfg.getString("discord.username", "EraDirector");
        this.discordNotifyOnUnlock = cfg.getBoolean("discord.notify-on-unlock", true);
        this.discordNotifyOnAdminOverride = cfg.getBoolean("discord.notify-on-admin-override", true);

        List<Integer> rawThresholds = cfg.getIntegerList("discord.milestone-thresholds");
        List<Integer> validatedThresholds = new ArrayList<>();
        for (Integer t : rawThresholds) {
            if (t != null && t > 0 && t < 100) {
                validatedThresholds.add(t);
            } else {
                logger.warn("Ignoring invalid Discord milestone threshold '{}' in config.yml (must be 1..99).", t);
            }
        }
        Collections.sort(validatedThresholds);
        this.milestoneThresholds = List.copyOf(validatedThresholds);

        messages.load(cfg.getConfigurationSection("messages"));
    }

    private void loadErasConfig() {
        File erasFile = new File(plugin.getDataFolder(), "eras.yml");
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(erasFile);
        var rawEraList = yaml.getMapList("eras");


        if (rawEraList.isEmpty()) {
            logger.error("No eras defined in eras.yml! Creating an emergency fallback era so the plugin can start.");
            EraDefinition fallback = new EraDefinition(
                    0, "era_default", "Default Era", "Fallback era due to empty eras.yml",
                    UnlockMode.CALENDAR, 0L, List.of(), EraLockConfig.NONE, List.of()
            );
            this.eras = List.of(fallback);
            this.erasById = Map.of(fallback.id(), fallback);
            return;
        }

        List<EraDefinition> loaded = new ArrayList<>();
        Map<String, EraDefinition> lookup = new LinkedHashMap<>();

        int index = 0;
        for (Map<?, ?> rawEra : rawEraList) {
            String id = asString(rawEra.get("id"), "").trim();
            if (id.isEmpty()) {
                logger.warn("Skipping era at index {} in eras.yml: missing required 'id' field.", index);
                continue;
            }
            if (lookup.containsKey(id.toLowerCase(Locale.ROOT))) {
                logger.warn("Skipping duplicate era id '{}' in eras.yml.", id);
                continue;
            }

            String displayName = asString(rawEra.get("display-name"), id);
            String description = asString(rawEra.get("description"), "");

            String modeRaw = asString(rawEra.get("unlock-mode"), "HYBRID");
            UnlockMode unlockMode = UnlockMode.parse(modeRaw).orElseGet(() -> {
                logger.warn("Era '{}' has invalid unlock-mode '{}'; defaulting to HYBRID.", id, modeRaw);
                return UnlockMode.HYBRID;
            });

            long durationHours = Math.max(0L, asLong(rawEra.get("duration-hours"), 72L));
            List<MilestoneGoal> goals = parseGoals(id, rawEra.get("goals"));
            EraLockConfig locks = parseLocks(id, rawEra.get("locks"));
            List<CatchUpKitItem> kit = parseCatchUpKit(id, rawEra.get("catchup-kit"));

            if ((unlockMode == UnlockMode.MILESTONE) && goals.isEmpty()) {
                logger.warn("Era '{}' uses MILESTONE unlock mode but has 0 valid goals.", id);
            }

            EraDefinition era = new EraDefinition(
                    index, id, displayName, description, unlockMode, durationHours, goals, locks, kit
            );
            loaded.add(era);
            lookup.put(id.toLowerCase(Locale.ROOT), era);
            index++;
        }

        if (loaded.isEmpty()) {
            throw new IllegalStateException("eras.yml contained entries, but zero valid eras could be parsed.");
        }

        this.eras = List.copyOf(loaded);
        this.erasById = Collections.unmodifiableMap(lookup);
        logger.info("Loaded {} era definitions from eras.yml.", loaded.size());
    }

    private List<MilestoneGoal> parseGoals(String eraId, Object rawGoalsObj) {
        if (!(rawGoalsObj instanceof List<?> list)) {
            return List.of();
        }
        List<MilestoneGoal> goals = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();

        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            String goalId = asString(map.get("id"), "").trim();
            if (goalId.isEmpty() || !seenIds.add(goalId.toLowerCase(Locale.ROOT))) {
                logger.warn("Skipping goal in era '{}': missing or duplicate id '{}'.", eraId, goalId);
                continue;
            }

            String typeRaw = asString(map.get("type"), "");
            Optional<GoalType> typeOpt = GoalType.parse(typeRaw);
            if (typeOpt.isEmpty()) {
                logger.warn("Skipping goal '{}' in era '{}': invalid GoalType '{}'.", goalId, eraId, typeRaw);
                continue;
            }
            GoalType type = typeOpt.get();

            String displayName = asString(map.get("display-name"), goalId);
            long baseTarget = Math.max(1L, asLong(map.get("base-target"), 100L));
            double maxPercent = Math.clamp(asDouble(map.get("max-percent-per-player"), 25.0), 1.0, 100.0);

            Set<String> targets = new HashSet<>();
            Object rawTargets = map.get("targets");
            if (rawTargets instanceof List<?> targetList) {
                for (Object entry : targetList) {
                    String key = asString(entry, "").trim();
                    if (key.isEmpty()) {
                        continue;
                    }
                    if (type == GoalType.ITEM_CONTRIBUTION || type == GoalType.BLOCK_MINE) {
                        Material mat = Material.matchMaterial(key);
                        if (mat == null) {
                            logger.warn("Goal '{}' in era '{}' references unknown Material '{}'.", goalId, eraId, key);
                            continue;
                        }
                        targets.add(mat.name());
                    } else if (type == GoalType.UNIQUE_PLAYERS_ADVANCEMENT) {
                        targets.add(key.toLowerCase(Locale.ROOT));
                    } else {
                        targets.add(key.toUpperCase(Locale.ROOT));
                    }
                }
            }

            if (targets.isEmpty()) {
                logger.warn("Skipping goal '{}' in era '{}': no valid targets configured.", goalId, eraId);
                continue;
            }

            goals.add(new MilestoneGoal(goalId, displayName, type, targets, baseTarget, maxPercent));
        }
        return goals;
    }

    private EraLockConfig parseLocks(String eraId, Object rawLocksObj) {
        if (!(rawLocksObj instanceof Map<?, ?> map)) {
            return EraLockConfig.NONE;
        }

        Set<World.Environment> dimensions = new HashSet<>();
        for (String envRaw : asStringList(map.get("dimensions"))) {
            try {
                dimensions.add(World.Environment.valueOf(envRaw.toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ex) {
                logger.warn("Era '{}' locks unknown dimension '{}'. Valid: NORMAL, NETHER, THE_END.", eraId, envRaw);
            }
        }

        boolean endPortalFrames = asBoolean(map.get("end-portal-frames"), false);
        Set<Material> crafting = parseMaterialSet(eraId, "crafting", map.get("crafting"));
        Set<Material> smithing = parseMaterialSet(eraId, "smithing", map.get("smithing"));
        Set<Material> villagerMaterials = parseMaterialSet(eraId, "villager-trade-materials", map.get("villager-trade-materials"));

        Set<String> villagerEnchants = new HashSet<>();
        for (String ench : asStringList(map.get("villager-trade-enchantments"))) {
            villagerEnchants.add(ench.toLowerCase(Locale.ROOT));
        }

        int maxEnchantLevel = Math.max(0, (int) asLong(map.get("max-enchant-level"), 0L));
        int maxEnchantTier = Math.max(0, (int) asLong(map.get("max-enchant-tier"), 0L));

        return new EraLockConfig(
                dimensions, endPortalFrames, crafting, smithing, villagerMaterials, villagerEnchants,
                maxEnchantLevel, maxEnchantTier
        );
    }

    private List<CatchUpKitItem> parseCatchUpKit(String eraId, Object rawKitObj) {
        if (!(rawKitObj instanceof List<?> list)) {
            return List.of();
        }
        List<CatchUpKitItem> items = new ArrayList<>();
        for (Object entry : list) {
            if (!(entry instanceof Map<?, ?> map)) {
                continue;
            }
            String matRaw = asString(map.get("material"), "").trim();
            Material mat = Material.matchMaterial(matRaw);
            if (mat == null || mat.isAir()) {
                logger.warn("Era '{}' catchup-kit has invalid material '{}'; skipping item.", eraId, matRaw);
                continue;
            }
            int amount = (int) Math.max(1L, asLong(map.get("amount"), 1L));
            String displayName = asString(map.get("display-name"), "");

            Map<String, Integer> enchants = new HashMap<>();
            Object rawEnchants = map.get("enchantments");
            if (rawEnchants instanceof Map<?, ?> enchMap) {
                for (Map.Entry<?, ?> e : enchMap.entrySet()) {
                    String key = asString(e.getKey(), "").trim().toLowerCase(Locale.ROOT);
                    int level = (int) Math.max(1L, asLong(e.getValue(), 1L));
                    if (!key.isEmpty()) {
                        enchants.put(key, level);
                    }
                }
            }

            items.add(new CatchUpKitItem(mat, amount, displayName, enchants));
        }
        return items;
    }

    private Set<Material> parseMaterialSet(String eraId, String fieldName, Object raw) {
        Set<Material> result = new HashSet<>();
        for (String name : asStringList(raw)) {
            Material mat = Material.matchMaterial(name);
            if (mat == null) {
                logger.warn("Era '{}' lock '{}' references unknown Material '{}'.", eraId, fieldName, name);
                continue;
            }
            result.add(mat);
        }
        return result;
    }

    private BossBar.Color parseBossBarColor(String raw) {
        try {
            return BossBar.Color.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (Exception ex) {
            logger.warn("Invalid bossbar.color '{}' in config.yml; defaulting to BLUE.", raw);
            return BossBar.Color.BLUE;
        }
    }

    private BossBar.Overlay parseBossBarOverlay(String raw) {
        try {
            return BossBar.Overlay.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (Exception ex) {
            logger.warn("Invalid bossbar.overlay '{}' in config.yml; defaulting to NOTCHED_10.", raw);
            return BossBar.Overlay.NOTCHED_10;
        }
    }

    private static List<String> asStringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item != null) {
                String s = item.toString().trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private static String asString(Object raw, String fallback) {
        return raw == null ? fallback : raw.toString();
    }

    private static long asLong(Object raw, long fallback) {
        if (raw instanceof Number num) {
            return num.longValue();
        }
        if (raw instanceof String str) {
            try {
                return Long.parseLong(str.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static double asDouble(Object raw, double fallback) {
        if (raw instanceof Number num) {
            return num.doubleValue();
        }
        if (raw instanceof String str) {
            try {
                return Double.parseDouble(str.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static boolean asBoolean(Object raw, boolean fallback) {
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof String s) {
            return Boolean.parseBoolean(s.trim());
        }
        return fallback;
    }

    // --- Accessors ---

    public Messages getMessages() {
        return messages;
    }

    public File getSqliteFile() {
        return new File(plugin.getDataFolder(), sqliteFileName);
    }

    public int getPoolSize() {
        return poolSize;
    }

    public boolean isScalingEnabled() {
        return scalingEnabled;
    }

    public int getScalingBaselinePlayers() {
        return scalingBaselinePlayers;
    }

    public int getScalingMinPlayers() {
        return scalingMinPlayers;
    }

    public int getScalingMaxPlayers() {
        return scalingMaxPlayers;
    }

    public int getActiveWindowDays() {
        return activeWindowDays;
    }

    public double getScalingExponent() {
        return scalingExponent;
    }

    public int getTimerCheckIntervalSeconds() {
        return timerCheckIntervalSeconds;
    }

    public int getPlaytimeTickSeconds() {
        return playtimeTickSeconds;
    }

    public long getFeedbackCooldownMillis() {
        return feedbackCooldownMillis;
    }

    public String getBlockedSoundKey() {
        return blockedSoundKey;
    }

    public float getBlockedSoundVolume() {
        return blockedSoundVolume;
    }

    public float getBlockedSoundPitch() {
        return blockedSoundPitch;
    }

    public boolean isCatchUpEnabled() {
        return catchUpEnabled;
    }

    public int getCatchUpMinEraIndex() {
        return catchUpMinEraIndex;
    }

    public double getCatchUpMaxPlaytimeHours() {
        return catchUpMaxPlaytimeHours;
    }

    public double getCatchUpMaxXpMultiplier() {
        return catchUpMaxXpMultiplier;
    }

    public int getCatchUpAnvilDiscountPercent() {
        return catchUpAnvilDiscountPercent;
    }

    public int getCatchUpEnchantDiscountPercent() {
        return catchUpEnchantDiscountPercent;
    }

    public boolean isBossBarDefaultEnabled() {
        return bossBarDefaultEnabled;
    }

    public BossBar.Color getBossBarColor() {
        return bossBarColor;
    }

    public BossBar.Overlay getBossBarOverlay() {
        return bossBarOverlay;
    }

    public int getBossBarUpdateIntervalSeconds() {
        return bossBarUpdateIntervalSeconds;
    }

    public String getBossBarTitleFormat() {
        return bossBarTitleFormat;
    }

    public boolean isDiscordEnabled() {
        return discordEnabled && !discordWebhookUrl.isBlank();
    }

    public String getDiscordWebhookUrl() {
        return discordWebhookUrl;
    }

    public String getDiscordUsername() {
        return discordUsername;
    }

    public boolean isDiscordNotifyOnUnlock() {
        return discordNotifyOnUnlock;
    }

    public boolean isDiscordNotifyOnAdminOverride() {
        return discordNotifyOnAdminOverride;
    }

    public List<Integer> getMilestoneThresholds() {
        return milestoneThresholds;
    }

    public List<EraDefinition> getEras() {
        return eras;
    }

    public Optional<EraDefinition> getEraById(String eraId) {
        if (eraId == null || eraId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(erasById.get(eraId.toLowerCase(Locale.ROOT)));
    }

    public Optional<EraDefinition> getEraByIndex(int index) {
        List<EraDefinition> list = this.eras;
        if (index < 0 || index >= list.size()) {
            return Optional.empty();
        }
        return Optional.of(list.get(index));
    }
}