package com.hyperbrain.sync.infrastructure;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/**
 * One spelling for a moment on both sides: a bare date at Bogota midnight, otherwise a Bogota
 * timestamp to the minute (Notion keeps no seconds).
 */
public final class FinanceTime {

    static final ZoneId ZONE = ZoneId.of("America/Bogota");

    private FinanceTime() {
    }

    public static String canonical(Instant instant) {
        ZonedDateTime at = instant.atZone(ZONE).truncatedTo(ChronoUnit.MINUTES);
        return at.toLocalTime().equals(LocalTime.MIDNIGHT)
            ? at.toLocalDate().toString()
            : at.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    public static String canonical(String notionValue) {
        return canonical(instant(notionValue));
    }

    public static Instant instant(String value) {
        return value.length() == 10
            ? LocalDate.parse(value).atStartOfDay(ZONE).toInstant()
            : OffsetDateTime.parse(value).toInstant();
    }
}
