package com.hyperbrain.sync.domain.model;

import java.time.OffsetDateTime;

/**
 * What identifies an existing Apple calendar event well enough to find the row it belongs to.
 *
 * @param externalId EventKit identifier
 * @param title      event title
 * @param calendar   calendar it lives in
 * @param start      start instant
 * @param recurring  whether it is part of a series, which a single row must never overwrite
 */
public record AppleEventRef(String externalId, String title, String calendar, OffsetDateTime start,
                            boolean recurring) {
}
