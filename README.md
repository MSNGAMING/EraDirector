# EraDirector

**Anti-Two-Week-Phase SMP Progression & Late-Joiner Catch-Up Director** for Paper, Purpur, and Folia (`1.21+`).

EraDirector paces survival multiplayer servers through configurable **Eras** using calendar timers, community milestones, or hybrid unlock conditions—preventing day-one rush to the Nether, Diamonds, or The End while helping late joiners catch up smoothly.

---

## Features

- **Era Progression & Unlock Modes**
  - `CALENDAR`: Automatically unlocks after `duration-hours`.
  - `MILESTONE`: Unlocks when all configured goals reach 100%.
  - `HYBRID`: Unlocks when **either** all milestones complete **or** the timer expires.
- **Community Milestone Tracking**
  - `ITEM_CONTRIBUTION` (`/era contribute [hand|all]`) with per-player contribution caps (`max-percent-per-player`).
  - `BLOCK_MINE` (with anti-exploit tracking for player-placed blocks, pistons, and explosions).
  - `MOB_KILL` and `UNIQUE_PLAYERS_ADVANCEMENT`.
- **Dynamic Player Scaling**
  - Sub-linear scaling (`baseline-players`, `min-players`, `max-players`, `scale-exponent`) over an active-player window so default targets work for both small and large SMPs.
- **Progression Gating**
  - Restricts dimensions (e.g., `NETHER`, `THE_END`), End Portal Frame interaction, crafting recipes, Crafter blocks, smithing recipes, villager trades (materials & enchantments), and enchanting table/anvil level & tier caps per era.
- **Late-Joiner Catch-Up Mode**
  - Activates automatically for newer players below `max-playtime-hours` once the server reaches `min-era-index`.
  - Provides a tapering XP multiplier (`max-xp-multiplier` down to `1.0x`), anvil & enchanting level discounts, and per-era Catch-Up Kits (`/era claim`) with PersistentDataContainer (PDC) tracking.
- **Cross-Play UI & BossBar**
  - Native Paper Dialog API UI for Java players, Floodgate Cumulus `SimpleForm` for Bedrock players, and clickable MiniMessage chat fallback.
  - Configurable Adventure BossBar with toggle support (`/era bossbar`).
- **Integrations & Storage**
  - **SQLite (WAL mode) + HikariCP** (shaded & relocated).
  - **PlaceholderAPI** (`%eraprogression_*%`) and **Floodgate** soft-hooks.
  - **Discord Webhooks** for era unlocks, admin overrides, and milestone percentage thresholds.
  - **Folia-ready** region/global/async scheduler usage.

---

## Commands & Permissions

### Commands
- `/era` — Open the Era progression UI.
- `/era contribute [hand|all]` — Contribute matching items toward active `ITEM_CONTRIBUTION` goals.
- `/era claim` — Claim the current era's Catch-Up Kit (if eligible).
- `/era bossbar` — Toggle the Era progression BossBar.
- `/era admin advance` — Force-advance to the next era.
- `/era admin set <eraId>` — Set the active era directly.
- `/era admin addprogress <goalId> <amount>` — Add progress to a goal in the current era.
- `/era admin reload` — Reload `config.yml` and `eras.yml`.
- `/era admin debug <player>` — Inspect a player's tracked profile and Catch-Up state.

### Permissions
| Permission | Description | Default |
|---|---|---|
| `eraprogression.use` | View era progress, contribute items, toggle BossBar, and claim Catch-Up kits. | `true` |
| `eraprogression.admin` | Advance/set eras, modify progress, reload configs, and inspect players. | `op` |

---

## PlaceholderAPI Placeholders

When PlaceholderAPI is installed, the `eraprogression` expansion provides:

- `%eraprogression_era_id%` — Current era ID.
- `%eraprogression_era_name%` — Current era display name.
- `%eraprogression_progress_percent%` — Overall era completion percentage.
- `%eraprogression_time_remaining%` — Remaining time (`Final Era` or `Milestone` when not timer-bound).
- `%eraprogression_catchup_active%` — `true` or `false` for the player's Catch-Up status.

---

## Configuration

- `src/main/resources/config.yml` — Storage, dynamic scaling, timer intervals, blocked-action feedback, Catch-Up settings, BossBar styling, Discord webhook settings, and MiniMessage strings.
- `src/main/resources/eras.yml` — Ordered list of eras (`era_1_iron`, `era_2_nether`, `era_3_trials`, `era_4_end`), goals, locks, and Catch-Up kits.

---

## Building from Source

Requires **Java 21+** and **Maven**:

```bash
mvn clean package
```

The shaded plugin JAR will be output to `target/EraDirector-<version>.jar`.
