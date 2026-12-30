package com.hyperbrain.sync.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hyperbrain.shared.features.FeaturesProperties;
import com.hyperbrain.sync.domain.NotionPageNotFoundException;
import com.hyperbrain.sync.domain.model.FinanceEntity;
import com.hyperbrain.sync.domain.model.FinanceEntity.Field;
import com.hyperbrain.sync.domain.model.SyncMapping;
import com.hyperbrain.sync.domain.port.out.FinanceRecordRepository;
import com.hyperbrain.sync.domain.port.out.NotionPort;
import com.hyperbrain.sync.domain.port.out.SyncMappingRepository;
import com.hyperbrain.sync.infrastructure.FinancePageCodec;
import com.hyperbrain.sync.infrastructure.FinanceTime;
import com.hyperbrain.sync.infrastructure.NotionPageParser;
import com.hyperbrain.sync.infrastructure.NotionSyncProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Two-way reconciliation of the finance tables with their Notion databases. Each pass reads both
 * sides in full and compares them, column by column, with the baseline left by the previous pass
 * (kept in {@code sync_mappings.last_known_checksum}): the side that changed wins, and Notion wins
 * when both did. It depends on no webhook or outbox event, so a missed or failed change is simply
 * picked up by the next pass, and writes made by any client of the database are seen too.
 *
 * <p>A record deleted on one side is deleted on the other. A pass that would delete more than the
 * configured limit of one table deletes nothing of it and reports the anomaly.
 */
@Service
@ConditionalOnProperty(name = "app.features.sync.finance-notion.enabled", havingValue = "true")
public class FinanceSyncService {

    private static final Logger log = LoggerFactory.getLogger(FinanceSyncService.class);
    private static final String NOTION = "NOTION";

    private final FinanceRecordRepository records;
    private final SyncMappingRepository mappings;
    private final NotionPort notion;
    private final FinancePageCodec codec;
    private final NotionSyncProperties notionProperties;
    private final FeaturesProperties.FinanceNotion settings;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transaction;
    private final MeterRegistry meters;
    private final UUID userId;

    public FinanceSyncService(FinanceRecordRepository records, SyncMappingRepository mappings,
                              NotionPort notion, FinancePageCodec codec,
                              NotionSyncProperties notionProperties, FeaturesProperties features,
                              ObjectMapper objectMapper, TransactionTemplate transaction,
                              MeterRegistry meters,
                              @Value("${app.sync.default-user-id}") UUID userId) {
        this.records = records;
        this.mappings = mappings;
        this.notion = notion;
        this.codec = codec;
        this.notionProperties = notionProperties;
        this.settings = features.sync().financeNotion();
        this.objectMapper = objectMapper;
        this.transaction = transaction;
        this.meters = meters;
        this.userId = userId;
    }

    /** What one pass did to one table. */
    public static final class Summary {
        public int imported;
        public int exported;
        public int pulled;
        public int pushed;
        public int deletedLocal;
        public int deletedRemote;
        public int skipped;
        public int failed;
        public int deletesBlocked;

        public int changes() {
            return imported + exported + pulled + pushed + deletedLocal + deletedRemote;
        }

        @Override
        public String toString() {
            return "imported=" + imported + " exported=" + exported + " pulled=" + pulled
                + " pushed=" + pushed + " deletedLocal=" + deletedLocal + " deletedRemote=" + deletedRemote
                + " skipped=" + skipped + " failed=" + failed + " deletesBlocked=" + deletesBlocked;
        }
    }

    /** Runs one pass over every table that has a Notion database configured. */
    public synchronized Map<FinanceEntity, Summary> reconcile() {
        Map<FinanceEntity, Summary> result = new LinkedHashMap<>();
        // Relations are resolved for every row, so the links are read once per pass, not per relation.
        Links links = links();
        for (FinanceEntity entity : FinanceEntity.values()) {
            String dataSourceId = dataSourceId(entity);
            if (dataSourceId == null || dataSourceId.isBlank()) {
                continue;
            }
            Summary summary = new Summary();
            result.put(entity, summary);
            try {
                reconcile(entity, dataSourceId, links, summary);
            } catch (RuntimeException ex) {
                summary.failed++;
                log.error("Finance sync of {} aborted; retried on the next pass", entity.table(), ex);
            }
            if (summary.changes() > 0 || summary.failed > 0 || summary.deletesBlocked > 0) {
                log.info("Finance sync {}: {}", entity.table(), summary);
            }
            meters.counter("hyperbrain.sync.finance.changes", "table", entity.table())
                .increment(summary.changes());
            meters.counter("hyperbrain.sync.finance.failures", "table", entity.table())
                .increment(summary.failed + summary.deletesBlocked);
        }
        return result;
    }

    private void reconcile(FinanceEntity entity, String dataSourceId, Links links, Summary summary) {
        // Pages first: a failed or partial read throws here, before anything is judged missing.
        Map<String, JsonNode> pages = new LinkedHashMap<>();
        for (String json : notion.queryAllPages(dataSourceId)) {
            JsonNode page = parse(json);
            if (!page.path("archived").asBoolean(false) && !page.path("in_trash").asBoolean(false)) {
                pages.put(NotionPageParser.normalizeId(page.path("id").asText()), page);
            }
        }
        // Every property of the database, with its option names when it is a select.
        Map<String, List<String>> options = options(dataSourceId);
        Map<UUID, Map<String, String>> rows = records.findAll(entity, userId);
        List<SyncMapping> known = records.findMappings(entity);

        List<SyncMapping> goneInNotion = new ArrayList<>();
        List<SyncMapping> goneInDatabase = new ArrayList<>();
        for (SyncMapping mapping : known) {
            JsonNode page = pages.remove(mapping.externalId());
            Map<String, String> row = rows.remove(mapping.localId());
            if (row == null && page == null) {
                mappings.deleteByExternalSystemAndId(NOTION, mapping.externalId());
            } else if (row == null) {
                goneInDatabase.add(mapping);
            } else if (page == null) {
                goneInNotion.add(mapping);
            } else {
                guard(entity, mapping.externalId(), summary,
                    () -> merge(entity, mapping, page, row, options, links, summary));
            }
        }
        delete(entity, goneInNotion, goneInDatabase, summary);
        pages.forEach((pageId, page) -> guard(entity, pageId, summary,
            () -> importPage(entity, pageId, page, links, summary)));
        rows.forEach((localId, row) -> guard(entity, localId.toString(), summary,
            () -> exportRow(entity, dataSourceId, localId, row, options, links, summary)));
    }

    private void merge(FinanceEntity entity, SyncMapping mapping, JsonNode page, Map<String, String> row,
                       Map<String, List<String>> options, Links links, Summary summary) {
        Map<String, String> remote = codec.read(entity, page, links::localId);
        Map<String, String> base = baseline(mapping);
        Map<String, String> newBase = new LinkedHashMap<>(base);
        Map<String, String> pull = new LinkedHashMap<>();
        Map<String, String> push = new LinkedHashMap<>();
        for (Field field : entity.fields()) {
            String column = field.column();
            if (!page.path("properties").has(field.property())) {
                continue; // renamed or not created in Notion: the column is left alone on both sides
            }
            String local = row.get(column);
            boolean known = remote.containsKey(column);
            String theirs = remote.get(column);
            if (known && !Objects.equals(theirs, base.get(column))) {
                if (!Objects.equals(theirs, local)) {
                    pull.put(column, theirs);
                }
                newBase.put(column, theirs);
            } else if (!Objects.equals(local, base.get(column))) {
                if (!known || !Objects.equals(theirs, local)) {
                    push.put(column, local);
                }
                newBase.put(column, local);
            }
        }
        for (String column : codec.outdatedNames(entity, page, options)) {
            push.putIfAbsent(column, pull.getOrDefault(column, row.get(column)));
        }
        if (!push.isEmpty()) {
            Map<String, Object> props = codec.write(entity, push, options, links::externalId);
            if (!props.isEmpty()) {
                notion.updatePage(mapping.externalId(), props);
                summary.pushed++;
            }
        }
        if (pull.isEmpty() && newBase.equals(base)) {
            return;
        }
        transaction.executeWithoutResult(status -> {
            records.update(entity, mapping.localId(), pull);
            mappings.update(mapped(mapping.id(), mapping.localId(), mapping.externalId(), entity, newBase));
        });
        if (!pull.isEmpty()) {
            summary.pulled++;
        }
    }

    private void importPage(FinanceEntity entity, String pageId, JsonNode page, Links links,
                            Summary summary) {
        Map<String, String> values = codec.read(entity, page, links::localId);
        for (Field field : entity.fields()) {
            if (values.get(field.column()) == null && field.defaultValue() != null) {
                values.put(field.column(), field.defaultValue());
            }
            if (field.required() && values.get(field.column()) == null) {
                summary.skipped++;
                log.debug("Finance page {} has no usable '{}'; not imported", pageId, field.property());
                return;
            }
        }
        if (entity == FinanceEntity.TRANSACTION && FinanceTime.instant(values.get("occurred_at"))
                .isBefore(FinanceTime.instant(settings.since().toString()))) {
            return;
        }
        UUID localId = UUID.randomUUID();
        transaction.executeWithoutResult(status -> {
            records.insert(entity, localId, userId, values);
            mappings.insert(mapped(UUID.randomUUID(), localId, pageId, entity, values));
        });
        links.add(pageId, localId);
        summary.imported++;
    }

    private void exportRow(FinanceEntity entity, String dataSourceId, UUID localId, Map<String, String> row,
                           Map<String, List<String>> options, Links links, Summary summary) {
        Map<String, String> present = new LinkedHashMap<>(row);
        present.values().removeIf(Objects::isNull);
        Map<String, Object> props = codec.write(entity, present, options, links::externalId);
        // A property the database does not have would make Notion reject the whole page.
        props.keySet().retainAll(options.keySet());
        String pageId = NotionPageParser.normalizeId(notion.createPage(dataSourceId, props));
        mappings.insert(mapped(UUID.randomUUID(), localId, pageId, entity, row));
        links.add(pageId, localId);
        summary.exported++;
    }

    private void delete(FinanceEntity entity, List<SyncMapping> goneInNotion,
                        List<SyncMapping> goneInDatabase, Summary summary) {
        int total = goneInNotion.size() + goneInDatabase.size();
        if (total > settings.maxDeletesPerPass()) {
            summary.deletesBlocked = total;
            log.error("Finance sync would delete {} records of {} (limit {}); none deleted",
                total, entity.table(), settings.maxDeletesPerPass());
            return;
        }
        for (SyncMapping mapping : goneInNotion) {
            guard(entity, mapping.externalId(), summary, () -> {
                if (!isDeleted(mapping.externalId())) {
                    return;
                }
                transaction.executeWithoutResult(status -> {
                    records.delete(entity, mapping.localId());
                    mappings.deleteByExternalSystemAndId(NOTION, mapping.externalId());
                });
                summary.deletedLocal++;
            });
        }
        for (SyncMapping mapping : goneInDatabase) {
            guard(entity, mapping.externalId(), summary, () -> {
                try {
                    notion.archivePage(mapping.externalId());
                } catch (NotionPageNotFoundException ex) {
                    log.debug("Finance page {} was already gone", mapping.externalId());
                }
                mappings.deleteByExternalSystemAndId(NOTION, mapping.externalId());
                summary.deletedRemote++;
            });
        }
    }

    /** Absence from a query is not proof: the page itself has to say it is gone. */
    private boolean isDeleted(String pageId) {
        try {
            JsonNode page = parse(notion.retrievePage(pageId));
            return page.path("archived").asBoolean(false) || page.path("in_trash").asBoolean(false);
        } catch (NotionPageNotFoundException ex) {
            return true;
        }
    }

    private static void guard(FinanceEntity entity, String record, Summary summary, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            summary.failed++;
            log.warn("Finance sync of {} record {} failed; retried on the next pass",
                entity.table(), record, ex);
        }
    }

    private Links links() {
        Links links = new Links(new HashMap<>(), new HashMap<>());
        for (FinanceEntity entity : FinanceEntity.values()) {
            records.findMappings(entity).forEach(m -> links.add(m.externalId(), m.localId()));
        }
        return links;
    }

    /** The page of each row and the row of each page, across the finance tables. */
    private record Links(Map<String, UUID> byPage, Map<UUID, String> byRow) {

        private void add(String pageId, UUID localId) {
            byPage.put(pageId, localId);
            byRow.put(localId, pageId);
        }

        private Optional<UUID> localId(String table, String pageId) {
            return Optional.ofNullable(byPage.get(pageId));
        }

        private Optional<String> externalId(String table, UUID localId) {
            return Optional.ofNullable(byRow.get(localId));
        }
    }

    private Map<String, List<String>> options(String dataSourceId) {
        Map<String, List<String>> options = new LinkedHashMap<>();
        parse(notion.retrieveDataSource(dataSourceId)).path("properties").fields().forEachRemaining(e -> {
            JsonNode kind = e.getValue().path(e.getValue().path("type").asText());
            List<String> names = new ArrayList<>();
            kind.path("options").forEach(o -> names.add(o.path("name").asText()));
            options.put(e.getKey(), names);
        });
        return options;
    }

    private SyncMapping mapped(UUID id, UUID localId, String pageId, FinanceEntity entity,
                               Map<String, String> baseline) {
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("entity", entity.table());
        stored.put("fields", baseline);
        try {
            return new SyncMapping(id, userId, localId, NOTION, pageId,
                objectMapper.writeValueAsString(stored), "SYNCED", OffsetDateTime.now());
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Unserializable finance baseline", ex);
        }
    }

    private Map<String, String> baseline(SyncMapping mapping) {
        Map<String, String> values = new LinkedHashMap<>();
        parse(mapping.lastKnownChecksum()).path("fields").fields().forEachRemaining(
            e -> values.put(e.getKey(), e.getValue().isNull() ? null : e.getValue().asText()));
        return values;
    }

    private JsonNode parse(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Unparseable JSON", ex);
        }
    }

    private String dataSourceId(FinanceEntity entity) {
        return switch (entity) {
            case ACCOUNT -> notionProperties.getFinAccountsDataSourceId();
            case CATEGORY -> notionProperties.getFinCategoriesDataSourceId();
            case GOAL -> notionProperties.getFinGoalsDataSourceId();
            case BUDGET -> notionProperties.getFinBudgetsDataSourceId();
            case NETWORTH -> notionProperties.getFinNetworthDataSourceId();
            case TRANSACTION -> notionProperties.getFinTransactionsDataSourceId();
        };
    }
}
