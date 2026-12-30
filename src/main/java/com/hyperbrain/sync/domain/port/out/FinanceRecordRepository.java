package com.hyperbrain.sync.domain.port.out;

import com.hyperbrain.sync.domain.model.FinanceEntity;
import com.hyperbrain.sync.domain.model.SyncMapping;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The finance tables seen as rows of canonical strings (one per mapped column, {@code null} when
 * empty), so one reconciliation serves all of them.
 */
public interface FinanceRecordRepository {

    /** @return every row of the user, keyed by id */
    Map<UUID, Map<String, String>> findAll(FinanceEntity entity, UUID userId);

    void insert(FinanceEntity entity, UUID id, UUID userId, Map<String, String> values);

    void update(FinanceEntity entity, UUID id, Map<String, String> values);

    void delete(FinanceEntity entity, UUID id);

    /** @return the Notion mappings whose stored baseline belongs to the entity */
    List<SyncMapping> findMappings(FinanceEntity entity);
}
