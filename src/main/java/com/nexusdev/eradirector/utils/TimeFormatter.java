package com.nexusdev.eradirector.utils;

import java.util.Locale;

public final class TimeFormatter {

    private TimeFormatter() {
    }

    public static String formatDurationMillis(long millis) {
        if (millis <= 0L) {
            return "Ready";
        }
        long totalSeconds = millis / 1000L;
        long days = totalSeconds / 86_400L;
        long hours = (totalSeconds % 86_400L) / 3_600L;
        long minutes = (totalSeconds % 3_600L) / 60L;
        long seconds = totalSeconds % 60L;

        StringBuilder sb = new StringBuilder();
        if (days > 0) {
            sb.append(days).append("d ");
        }
        if (hours > 0 || days > 0) {
            sb.append(hours).append("h ");
        }
        if (minutes > 0 || hours > 0 || days > 0) {
            sb.append(minutes).append("m");
        } else {
            sb.append(seconds).append("s");
        }
        return sb.toString().trim();
    }

    public static String formatPercent(double percent) {
        double clamped = Math.clamp(percent, 0.0, 100.0);
        return String.format(Locale.US, "%.1f", clamped);
    }

    public static String renderMiniMessageBar(double percent, int segments) {
        double clamped = Math.clamp(percent, 0.0, 100.0);
        int filled = (int) Math.round((clamped / 100.0) * segments);
        StringBuilder sb = new StringBuilder("<dark_gray>[</dark_gray><green>");
        for (int i = 0; i < segments; i++) {
            if (i == filled) {
                sb.append("</green><gray>");
            }
            sb.append(i < filled ? "█" : "░");
        }
        sb.append("</gray><dark_gray>]</dark_gray>");
        return sb.toString();
    }

    public static String renderPlainBar(double percent, int segments) {
        double clamped = Math.clamp(percent, 0.0, 100.0);
        int filled = (int) Math.round((clamped / 100.0) * segments);
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < segments; i++) {
            sb.append(i < filled ? "█" : "░");
        }
        sb.append("]");
        return sb.toString();
    }
}