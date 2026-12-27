package com.hyperbrain.shared.outbox;

import com.hyperbrain.shared.features.FeaturesProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Deletes the outbox events that were delivered long ago. {@link OutboxPurgeScheduler} triggers it. */
@Service
public class OutboxPurgeService {

    private static final Logger log = LoggerFactory.getLogger(OutboxPurgeService.class);

    private final OutboxRepository repository;
    private final int retentionDays;

    public OutboxPurgeService(OutboxRepository repository, FeaturesProperties features) {
        this.repository = repository;
        this.retentionDays = features.maintenance().outboxPurge().retentionDays();
    }

    /**
     * Deletes processed events older than the configured retention window.
     *
     * @return the number of rows purged
     */
    @Transactional
    public int purgeExpired() {
        int deleted = repository.purgeProcessedOlderThan(retentionDays);
        if (deleted > 0) {
            log.info("Purged {} processed outbox events older than {} days", deleted, retentionDays);
        }
        return deleted;
    }
}
