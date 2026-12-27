package com.hyperbrain.sync.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hyperbrain.sync.domain.model.CycleSnapshot;
import com.hyperbrain.sync.domain.model.ExecutableSnapshot;
import com.hyperbrain.sync.domain.model.NotionCyclePage;
import com.hyperbrain.sync.domain.model.NotionTaskPage;
import com.hyperbrain.sync.domain.model.SyncMapping;
import com.hyperbrain.sync.domain.port.out.NotionPort;
import com.hyperbrain.sync.domain.port.out.SyncMappingRepository;
import com.hyperbrain.sync.domain.port.out.SyncSnapshotRepository;
import com.hyperbrain.sync.domain.service.NotionCycleInboundMapper;
import com.hyperbrain.sync.domain.service.NotionCycleMapper;
import com.hyperbrain.sync.domain.service.NotionTaskMapper;
import com.hyperbrain.sync.domain.service.SourceAwareMerge;
import com.hyperbrain.sync.infrastructure.NotionPageParser;
import com.hyperbrain.sync.infrastructure.NotionSyncProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Records, for rows that were loaded without going through the sync, the checksum their Notion page
 * would have left. Only {@code sync_mappings} is written: no row of the domain is touched, nothing is
 * sent anywhere and no event is staged. A page that does not say what its row says gets no checksum and
 * is reported, so that the difference is resolved on purpose instead of being hidden.
 */
@Service
@ConditionalOnProperty(name = "app.features.sync.notion-fingerprint-tool.enabled", havingValue = "true")
public class NotionFingerprintService {

    private static final String EXTERNAL_SYSTEM = "NOTION";

    private final NotionPort notion;
    private final NotionPageParser pageParser;
    private final NotionSyncProperties properties;
    private final SyncMappingRepository syncMappingRepo;
    private final SyncSnapshotRepository snapshotRepo;
    private final ObjectMapper objectMapper;
    private final UUID defaultUserId;

    public NotionFingerprintService(
        NotionPort notion,
        NotionPageParser pageParser,
        NotionSyncProperties properties,
        SyncMappingRepository syncMappingRepo,
        SyncSnapshotRepository snapshotRepo,
        ObjectMapper objectMapper,
        @Value("${app.sync.default-user-id}") UUID defaultUserId
    ) {
        this.notion = notion;
        this.pageParser = pageParser;
        this.properties = properties;
        this.syncMappingRepo = syncMappingRepo;
        this.snapshotRepo = snapshotRepo;
        this.objectMapper = objectMapper;
        this.defaultUserId = defaultUserId;
    }

    /**
     * @param applied   whether the checksums were stored, or only counted
     * @param matching  pages that say what their row says
     * @param differing page ids whose row says something else, or whose relations are not mapped
     * @param unmapped  page ids with no local row
     */
    public record Report(boolean applied, int matching, List<String> differing, List<String> unmapped) {
    }

    /**
     * Compares every page of both databases with its row.
     *
     * @param apply false to only report
     * @return what matched and what did not
     */
    @Transactional
    public Report fingerprint(boolean apply) {
        Tally tally = new Tally(apply);
        for (String json : notion.queryAllPages(properties.getCyclesDataSourceId())) {
            cycle(pageParser.parseCycle(parse(json)), tally);
        }
        for (String json : notion.queryAllPages(properties.getTasksDataSourceId())) {
            task(pageParser.parseTask(parse(json)), tally);
        }
        return new Report(apply, tally.matching, tally.differing, tally.unmapped);
    }

    private void cycle(NotionCyclePage page, Tally tally) {
        if (page.archived()) {
            return;
        }
        Optional<SyncMapping> mapping = mappingOf(page.pageId());
        if (mapping.isEmpty()) {
            tally.unmapped.add(page.pageId());
            return;
        }
        UUID localId = mapping.get().localId();
        UUID parentId = localIdOf(page.parentRelationId());
        CycleSnapshot fromPage =
            NotionCycleInboundMapper.toSnapshot(page, localId, defaultUserId, parentId);
        boolean same = isResolved(page.parentRelationId(), parentId)
            && snapshotRepo.findCycle(localId).filter(fromPage::equals).isPresent();
        record(tally, same, mapping.get(), page.pageId(),
            NotionCycleMapper.map(fromPage, page.parentRelationId()), page.lastEditedTime());
    }

    private void task(NotionTaskPage page, Tally tally) {
        if (page.archived()) {
            return;
        }
        Optional<SyncMapping> mapping = mappingOf(page.pageId());
        if (mapping.isEmpty()) {
            tally.unmapped.add(page.pageId());
            return;
        }
        UUID localId = mapping.get().localId();
        ExecutableSnapshot current = snapshotRepo.findExecutable(localId).orElse(null);
        if (current == null) {
            tally.differing.add(page.pageId());
            return;
        }
        UUID cycleId = localIdOf(page.cycleRelationId());
        UUID targetId = localIdOf(page.parentRelationId());
        boolean contained = targetId != null && isTimeBlock(targetId);
        ExecutableSnapshot merged = SourceAwareMerge.mergeNotionTask(current, page, localId,
            defaultUserId, cycleId, contained ? null : targetId, contained ? targetId : null);
        boolean same = isResolved(page.cycleRelationId(), cycleId)
            && isResolved(page.parentRelationId(), targetId)
            && merged.sameStateAs(current);
        record(tally, same, mapping.get(), page.pageId(),
            NotionTaskMapper.map(merged, page.cycleRelationId(), page.parentRelationId()),
            page.lastEditedTime());
    }

    private void record(Tally tally, boolean same, SyncMapping mapping, String pageId,
                        Map<String, Object> canonicalProps, java.time.OffsetDateTime editedAt) {
        if (!same) {
            tally.differing.add(pageId);
            return;
        }
        tally.matching++;
        if (tally.apply) {
            syncMappingRepo.update(new SyncMapping(mapping.id(), mapping.userId(), mapping.localId(),
                EXTERNAL_SYSTEM, pageId, ChecksumSupport.compute(pageId, canonicalProps, objectMapper),
                mapping.syncStatus(), editedAt != null ? editedAt : mapping.lastSyncedAt()));
        }
    }

    private Optional<SyncMapping> mappingOf(String pageId) {
        return syncMappingRepo.findByExternalSystemAndId(EXTERNAL_SYSTEM, pageId);
    }

    private UUID localIdOf(String pageId) {
        return pageId == null ? null : mappingOf(pageId).map(SyncMapping::localId).orElse(null);
    }

    private static boolean isResolved(String relationPageId, UUID localId) {
        return relationPageId == null || localId != null;
    }

    private boolean isTimeBlock(UUID executableId) {
        return snapshotRepo.findExecutable(executableId)
            .filter(row -> "TIME_BLOCK".equals(row.type()))
            .isPresent();
    }

    private JsonNode parse(String pageJson) {
        try {
            return objectMapper.readTree(pageJson);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Unparseable page in Notion query response", ex);
        }
    }

    private static final class Tally {
        private final boolean apply;
        private final List<String> differing = new ArrayList<>();
        private final List<String> unmapped = new ArrayList<>();
        private int matching;

        private Tally(boolean apply) {
            this.apply = apply;
        }
    }
}
