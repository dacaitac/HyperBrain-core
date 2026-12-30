package com.hyperbrain.sync.infrastructure;

import com.hyperbrain.sync.domain.model.FinanceEntity;
import com.hyperbrain.sync.domain.model.FinanceEntity.Field;
import com.hyperbrain.sync.domain.model.SyncMapping;
import com.hyperbrain.sync.domain.port.out.FinanceRecordRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** JDBC adapter. Table and column names come only from {@link FinanceEntity}, never from input. */
@Repository
class JdbcFinanceRecordRepository implements FinanceRecordRepository {

    private final JdbcTemplate jdbc;

    JdbcFinanceRecordRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Map<UUID, Map<String, String>> findAll(FinanceEntity entity, UUID userId) {
        String columns = entity.fields().stream().map(Field::column).collect(Collectors.joining(", "));
        String sql = "SELECT id, " + columns + " FROM " + entity.table()
            + (entity.ownedByUser() ? " WHERE user_id = ?" : "");
        Object[] args = entity.ownedByUser() ? new Object[] {userId} : new Object[0];
        Map<UUID, Map<String, String>> rows = new LinkedHashMap<>();
        jdbc.query(sql, rs -> {
            Map<String, String> values = new LinkedHashMap<>();
            for (Field field : entity.fields()) {
                values.put(field.column(), read(rs, field));
            }
            rows.put(rs.getObject("id", UUID.class), values);
        }, args);
        return rows;
    }

    @Override
    public void insert(FinanceEntity entity, UUID id, UUID userId, Map<String, String> values) {
        List<String> columns = new ArrayList<>(List.of("id"));
        List<Object> args = new ArrayList<>(List.of((Object) id));
        if (entity.ownedByUser()) {
            columns.add("user_id");
            args.add(userId);
        }
        for (Field field : entity.fields()) {
            String value = values.get(field.column());
            if (value != null) {
                columns.add(field.column());
                args.add(typed(field, value));
            }
        }
        String marks = columns.stream().map(c -> "?").collect(Collectors.joining(", "));
        jdbc.update("INSERT INTO " + entity.table() + " (" + String.join(", ", columns) + ") VALUES ("
            + marks + ")", args.toArray());
    }

    @Override
    public void update(FinanceEntity entity, UUID id, Map<String, String> values) {
        List<String> assignments = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        for (Field field : entity.fields()) {
            if (values.containsKey(field.column())) {
                String value = values.get(field.column());
                if (value == null) {
                    assignments.add(field.column() + " = NULL");
                } else {
                    assignments.add(field.column() + " = ?");
                    args.add(typed(field, value));
                }
            }
        }
        if (assignments.isEmpty()) {
            return;
        }
        if (entity == FinanceEntity.TRANSACTION) {
            assignments.add("updated_at = now()");
        }
        args.add(id);
        jdbc.update("UPDATE " + entity.table() + " SET " + String.join(", ", assignments) + " WHERE id = ?",
            args.toArray());
    }

    @Override
    public void delete(FinanceEntity entity, UUID id) {
        jdbc.update("DELETE FROM " + entity.table() + " WHERE id = ?", id);
    }

    @Override
    public List<SyncMapping> findMappings(FinanceEntity entity) {
        return jdbc.query("""
            SELECT id, user_id, local_id, external_system, external_id,
                   last_known_checksum, sync_status, last_synced_at
            FROM sync_mappings
            WHERE external_system = 'NOTION' AND starts_with(last_known_checksum, ?)
            """, (rs, n) -> {
                Timestamp at = rs.getTimestamp("last_synced_at");
                return new SyncMapping(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class),
                    rs.getObject("local_id", UUID.class), rs.getString("external_system"),
                    rs.getString("external_id"), rs.getString("last_known_checksum"),
                    rs.getString("sync_status"),
                    at != null ? at.toInstant().atOffset(ZoneOffset.UTC) : null);
            }, "{\"entity\":\"" + entity.table() + "\"");
    }

    private static String read(ResultSet rs, Field field) throws SQLException {
        String column = field.column();
        return switch (field.type()) {
            case NUMBER -> {
                BigDecimal number = rs.getBigDecimal(column);
                yield number == null ? null : number.stripTrailingZeros().toPlainString();
            }
            case DATE -> {
                Date date = rs.getDate(column);
                yield date == null ? null : date.toLocalDate().toString();
            }
            case DATETIME -> {
                Timestamp at = rs.getTimestamp(column);
                yield at == null ? null : FinanceTime.canonical(at.toInstant());
            }
            case CHECKBOX -> String.valueOf(rs.getBoolean(column));
            default -> rs.getString(column);
        };
    }

    private static Object typed(Field field, String value) {
        return switch (field.type()) {
            case NUMBER -> new BigDecimal(value);
            case DATE -> Date.valueOf(LocalDate.parse(value));
            case DATETIME -> Timestamp.from(FinanceTime.instant(value));
            case CHECKBOX -> Boolean.valueOf(value);
            case RELATION -> UUID.fromString(value);
            default -> value;
        };
    }
}
