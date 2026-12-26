package com.blinkut.common;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Fixed-width UTC ISO-8601 timestamp helper ({@code yyyy-MM-dd'T'HH:mm:ss.SSS'Z'}).
 * Guarantees safe lexicographical comparisons in SQL VARCHAR timestamp columns
 * (avoids the '.' [ASCII 46] vs 'Z' [ASCII 90] mismatch when Instant.toString()
 * omits fractional seconds on exact whole seconds).
 */
public final class TimeUtil {
    private static final DateTimeFormatter FIXED_UTC_MS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private TimeUtil() {}

    public static String nowIso() {
        return FIXED_UTC_MS.format(Instant.now());
    }

    public static String formatIso(Instant instant) {
        return FIXED_UTC_MS.format(instant);
    }
}
