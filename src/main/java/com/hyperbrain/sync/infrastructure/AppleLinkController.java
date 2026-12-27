package com.hyperbrain.sync.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.hyperbrain.sync.application.AppleLinkService;
import com.hyperbrain.sync.domain.model.AppleEventRef;
import com.hyperbrain.sync.domain.model.AppleReminderRef;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Manual trigger of {@link AppleLinkService}. The body is what SentinelAPI answers to
 * {@code GET /reminders}, so the core never has to reach the Mac. Reports without storing anything
 * unless {@code apply=true}.
 */
@RestController
@ConditionalOnProperty(name = "app.features.sync.apple-link-tool.enabled", havingValue = "true")
class AppleLinkController {

    private final AppleLinkService service;

    AppleLinkController(AppleLinkService service) {
        this.service = service;
    }

    @PostMapping("/internal/apple/links")
    AppleLinkService.Report link(@RequestBody JsonNode reminders,
                                 @RequestParam(defaultValue = "false") boolean apply) {
        return service.link(parse(reminders), apply);
    }

    /** The body is what SentinelAPI answers to {@code GET /events}. */
    @PostMapping("/internal/apple/event-links")
    AppleLinkService.EventReport linkEvents(@RequestBody JsonNode events,
                                            @RequestParam(defaultValue = "false") boolean apply) {
        if (!events.isArray()) {
            throw new IllegalArgumentException("Expected the array returned by GET /events");
        }
        List<AppleEventRef> refs = new ArrayList<>();
        for (JsonNode item : events) {
            JsonNode payload = item.path("payload");
            refs.add(new AppleEventRef(
                item.required("id").asText(),
                payload.required("title").asText(),
                payload.required("calendar_name").asText(),
                OffsetDateTime.parse(payload.required("start_time").asText()),
                !payload.path("recurrence").asText("").isBlank()));
        }
        return service.linkEvents(refs, apply);
    }

    private static List<AppleReminderRef> parse(JsonNode body) {
        if (!body.isArray()) {
            throw new IllegalArgumentException("Expected the array returned by GET /reminders");
        }
        List<AppleReminderRef> reminders = new ArrayList<>();
        for (JsonNode item : body) {
            JsonNode payload = item.path("payload");
            String due = payload.path("due_date").asText(null);
            reminders.add(new AppleReminderRef(
                item.required("id").asText(),
                payload.required("title").asText(),
                payload.required("list_name").asText(),
                due == null ? null : OffsetDateTime.parse(due)));
        }
        return reminders;
    }
}
