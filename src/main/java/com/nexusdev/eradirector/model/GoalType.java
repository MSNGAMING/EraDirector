package com.nexusdev.eradirector.model;

import java.util.Locale;
import java.util.Optional;

public enum GoalType {
    ITEM_CONTRIBUTION,
    MOB_KILL,
    BLOCK_MINE,
    UNIQUE_PLAYERS_ADVANCEMENT;

    public static Optional<GoalType> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(GoalType.valueOf(raw.trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}