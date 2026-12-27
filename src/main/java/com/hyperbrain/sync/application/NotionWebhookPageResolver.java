package com.hyperbrain.sync.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hyperbrain.sync.domain.EventProcessingException;
import com.hyperbrain.sync.domain.NotionPageNotFoundException;
import com.hyperbrain.sync.domain.model.SentinelEvent;
import com.hyperbrain.sync.domain.model.SyncMapping;
import com.hyperbrain.sync.domain.port.out.NotionPort;
import com.hyperbrain.sync.domain.port.out.SyncMappingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * Resolves the raw page object for one normalized Notion event (HU-14): automation
 * deliveries embed the full page under {@code data} and are used as-is; subscription
 * deliveries are thin, so the current page state is fetched from the Notion API — which also
 * makes every burst delivery converge to the latest state (CA-28).
 *
 * <p>An embedded copy edited in the same minute as what was last applied is fetched again too:
 * {@code last_edited_time} is truncated to the minute, so it cannot tell whether a copy that
 * arrives late is older than what the row holds. Strictly older copies are discarded downstream.
 *
 * <p>An empty result means the page is no longer accessible ({@code 404}): the caller must
 * process it as DELETED. A transient API failure propagates as {@link EventProcessingException}
 * so SQS redelivers and eventually parks the message in the DLQ (CA-22).
 */
@Component
@ConditionalOnProperty(name = "app.features.sync.notion-inbound.enabled", havingValue = "true")
public class NotionWebhookPageResolver {

    private static final Logger log = LoggerFactory.getLogger(NotionWebhookPageResolver.class);

    private final NotionPort notion;
    private final ObjectMapper objectMapper;

    private final SyncMappingRepository syncMappingRepo;

    public NotionWebhookPageResolver(NotionPort notion, ObjectMapper objectMapper,
                                     SyncMappingRepository syncMappingRepo) {
        this.notion = notion;
        this.syncMappingRepo = syncMappingRepo;
        this.objectMapper = objectMapper;
    }

    /**
     * Returns the page object for the event, or empty when the page no longer exists.
     *
     * @param event normalized Notion event whose payload is the raw webhook body
     * @return the raw page JSON, or empty (treat as DELETED)
     */
    public Optional<JsonNode> resolve(SentinelEvent event) {
        JsonNode webhook = parse(event.payload());
        JsonNode embedded = webhook.path("data");
        if ("page".equals(embedded.path("object").asText(null)) && embedded.has("properties")
                && !mayBeOutdated(event.entityId(), embedded)) {
            return Optional.of(embedded);
        }
        try {
            return Optional.of(parse(notion.retrievePage(event.entityId())));
        } catch (NotionPageNotFoundException ex) {
            log.info("Notion page {} is gone (404 on fetch); processing event {} as DELETED",
                event.entityId(), event.eventId());
            return Optional.empty();
        }
    }

    private boolean mayBeOutdated(String pageId, JsonNode embedded) {
        String editedAt = embedded.path("last_edited_time").asText(null);
        if (editedAt == null) {
            return false;
        }
        OffsetDateTime edited = OffsetDateTime.parse(editedAt);
        return syncMappingRepo.findByExternalSystemAndId("NOTION", pageId)
            .map(SyncMapping::lastSyncedAt)
            .filter(applied -> applied.truncatedTo(ChronoUnit.MINUTES).isEqual(edited.truncatedTo(ChronoUnit.MINUTES)))
            .isPresent();
    }

    private JsonNode parse(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException ex) {
            throw new EventProcessingException("Malformed Notion payload", ex);
        }
    }
}
