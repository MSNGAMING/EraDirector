package com.nexusdev.eradirector.model;

import java.util.Locale;
import java.util.Optional;

public enum UnlockMode {
    CALENDAR,
    MILESTONE,
    HYBRID;

    public static Optional<UnlockMode> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(UnlockMode.valueOf(raw.trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}