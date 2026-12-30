package com.hyperbrain.sync.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hyperbrain.shared.features.ConditionalOnAnyFeature;
import com.hyperbrain.shared.features.Feature;
import com.hyperbrain.shared.features.FeatureFlags;
import com.hyperbrain.sync.application.SyncEventIngestionService;
import com.hyperbrain.sync.domain.EventProcessingException;
import com.hyperbrain.sync.domain.model.SentinelEvent;
import io.awspring.cloud.sqs.annotation.SqsListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * SQS adapter for the inbound sync pipeline. Listens on {@code sync-events.fifo}, deserializes and
 * validates the message, then delegates to {@link SyncEventIngestionService}. It holds no business
 * logic: dedup, loop protection and routing live in the application layer.
 *
 * <p>On a malformed or schema-invalid message it throws {@link EventProcessingException}, so Spring
 * Cloud AWS does not delete the message — it is redelivered and eventually sent to the DLQ.
 *
 * <p>Both satellites share the queue, so the listener runs while either inbound direction is on. An
 * event from the one that is off is acknowledged and dropped: leaving it in the queue would block the
 * other satellite and replay an outdated change later.
 *
 * <p>Notion webhook deliveries (ADR-011, HU-14) share this queue but carry the
 * {@code NotionWebhookEnvelope} (AsyncAPI v1.4.0): they are normalized by
 * {@link NotionEnvelopeNormalizer} into TASK/CYCLE events and ingested through the same dedup +
 * routing path; deliveries of unmapped databases or non-page entities are discarded with a log
 * (CA-1) and acknowledged, so they never poison the DLQ.
 */
@Component
@ConditionalOnAnyFeature({Feature.NOTION_INBOUND, Feature.APPLE_INBOUND})
public class SqsConsumer {

    private static final Logger log = LoggerFactory.getLogger(SqsConsumer.class);

    private static final String NOTION_SOURCE_SYSTEM = "NOTION";

    private final ObjectMapper objectMapper;
    private final SyncEventIngestionService ingestionService;
    private final NotionEnvelopeNormalizer notionNormalizer;
    private final FeatureFlags features;
    private FinanceSyncTrigger financeSync;

    public SqsConsumer(
        ObjectMapper objectMapper,
        SyncEventIngestionService ingestionService,
        NotionEnvelopeNormalizer notionNormalizer,
        FeatureFlags features
    ) {
        this.objectMapper = objectMapper;
        this.ingestionService = ingestionService;
        this.notionNormalizer = notionNormalizer;
        this.features = features;
    }

    /** Present only while the finance sync is switched on. */
    @Autowired(required = false)
    void setFinanceSync(FinanceSyncTrigger financeSync) {
        this.financeSync = financeSync;
    }

    @SqsListener("${spring.cloud.aws.sqs.queues.sync-events}")
    public void onMessage(String body) {
        JsonNode root = parse(body);
        if (NOTION_SOURCE_SYSTEM.equals(root.path("source_system").asText())) {
            if (isDisabled(Feature.NOTION_INBOUND)) {
                return;
            }
            if (financeSync != null && notionNormalizer.concernsFinance(root)) {
                financeSync.request();
                return;
            }
            notionNormalizer.normalize(root).ifPresent(event -> {
                log.info("notion event received: {} entityId={} messageId={}",
                    event.entityType(), event.entityId(), event.eventId());
                ingestionService.ingest(event);
            });
            return;
        }
        if (isDisabled(Feature.APPLE_INBOUND)) {
            return;
        }
        SentinelEvent event = deserialize(root);
        validate(event);
        log.info(
            "sync event received: {} {} entityId={} eventId={}",
            event.entityType(),
            event.operation(),
            event.entityId(),
            event.eventId());
        ingestionService.ingest(event);
    }

    private boolean isDisabled(Feature inbound) {
        if (features.isEnabled(inbound)) {
            return false;
        }
        log.info("Sync event dropped: {} is disabled", inbound.path());
        return true;
    }

    private JsonNode parse(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (JsonProcessingException ex) {
            throw new EventProcessingException("Malformed sync event payload", ex);
        }
    }

    private SentinelEvent deserialize(JsonNode root) {
        try {
            return objectMapper.treeToValue(root, SentinelEventMessage.class).toDomain();
        } catch (JsonProcessingException ex) {
            throw new EventProcessingException("Malformed sync event payload", ex);
        }
    }

    private void validate(SentinelEvent event) {
        if (event.eventId() == null
            || event.sourceSystem() == null
            || event.entityType() == null
            || event.operation() == null
            || event.entityId() == null) {
            throw new EventProcessingException("Sync event missing required fields: " + event);
        }
        log.debug("Accepted sync event {} ({}/{})", event.eventId(), event.entityType(), event.operation());
    }
}
