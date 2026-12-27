package com.hyperbrain.sync.domain.model;

import java.time.OffsetDateTime;

/**
 * What identifies an existing Apple reminder well enough to find the row it belongs to.
 *
 * @param externalId EventKit identifier
 * @param title      reminder title
 * @param listName   list it lives in
 * @param dueDate    due instant; null when it has none
 */
public record AppleReminderRef(String externalId, String title, String listName, OffsetDateTime dueDate) {
}
