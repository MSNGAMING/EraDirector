package com.nexusdev.eradirector.model;

public record EraState(
        String currentEraId,
        long eraStartedAtEpochMs,
        int activePlayersSnapshot
) {
    public EraState withActivePlayersSnapshot(int newSnapshot) {
        return new EraState(currentEraId, eraStartedAtEpochMs, Math.max(1, newSnapshot));
    }
}