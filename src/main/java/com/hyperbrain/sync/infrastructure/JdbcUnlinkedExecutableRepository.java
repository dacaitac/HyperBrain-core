package com.hyperbrain.sync.infrastructure;

import com.hyperbrain.sync.domain.model.CoreExecutable;
import com.hyperbrain.sync.domain.port.out.UnlinkedExecutableRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** JDBC adapter for {@link UnlinkedExecutableRepository}. */
@Repository
class JdbcUnlinkedExecutableRepository implements UnlinkedExecutableRepository {

    private static final String SQL = """
        SELECT e.id, e.user_id, e.name, e.description, e.type, e.status, e.start_time, e.end_time,
               e.source_calendar, e.system_generated, e.origin
        FROM core_executable e
        WHERE NOT EXISTS (
            SELECT 1 FROM sync_mappings m WHERE m.local_id = e.id AND m.external_system = ?)
        """;

    private final JdbcTemplate jdbcTemplate;

    JdbcUnlinkedExecutableRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public List<CoreExecutable> findWithoutMapping(String externalSystem) {
        return jdbcTemplate.query(SQL, (rs, rowNum) -> new CoreExecutable(
            rs.getObject("id", UUID.class),
            rs.getObject("user_id", UUID.class),
            rs.getString("name"),
            rs.getString("description"),
            rs.getString("type"),
            rs.getString("status"),
            toInstant(rs.getTimestamp("start_time")),
            toInstant(rs.getTimestamp("end_time")),
            rs.getString("source_calendar"),
            rs.getBoolean("system_generated"),
            rs.getString("origin")), externalSystem);
    }

    private static OffsetDateTime toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().atOffset(ZoneOffset.UTC);
    }
}
