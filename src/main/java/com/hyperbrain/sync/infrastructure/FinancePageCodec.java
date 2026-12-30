package com.hyperbrain.sync.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.hyperbrain.sync.domain.model.FinanceEntity;
import com.hyperbrain.sync.domain.model.FinanceEntity.Field;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;

/**
 * Converts between a Notion page and the canonical column values. A column missing from the result
 * of {@link #read} is unknown (property absent, unrecognised option, relation not mapped yet) and
 * the sync leaves it alone; a column present with {@code null} is really empty.
 */
@Component
public class FinancePageCodec {

    /**
     * @param resolve (target table, Notion page id) to local id
     */
    public Map<String, String> read(FinanceEntity entity, JsonNode page,
                                    BiFunction<String, String, Optional<UUID>> resolve) {
        JsonNode props = page.path("properties");
        Map<String, String> values = new LinkedHashMap<>();
        for (Field field : entity.fields()) {
            if (!props.has(field.property())) {
                continue;
            }
            JsonNode property = props.path(field.property());
            String value;
            if (field.type() == FinanceEntity.Type.RELATION) {
                JsonNode relation = property.path("relation");
                if (relation.isEmpty()) {
                    value = null;
                } else {
                    Optional<UUID> local = resolve.apply(field.target(),
                        NotionPageParser.normalizeId(relation.get(0).path("id").asText()));
                    if (local.isEmpty()) {
                        continue;
                    }
                    value = local.get().toString();
                }
            } else if (field.type() == FinanceEntity.Type.ACCOUNT_TYPE) {
                value = accountType(field, props);
            } else if (field.type() == FinanceEntity.Type.SELECT || field.type() == FinanceEntity.Type.STATUS) {
                String name = property.path(field.type() == FinanceEntity.Type.STATUS ? "status" : "select")
                    .path("name").asText(null);
                if (name == null || field.free()) {
                    value = name;
                } else {
                    value = valueOf(field, name);
                    if (value == null) {
                        continue;
                    }
                }
            } else {
                value = scalar(field, property);
            }
            if (value == null && field.emptyMeansUnknown()) {
                continue;
            }
            values.put(field.column(), value);
        }
        return values;
    }

    /**
     * The select columns a page spells with an alias although the database already offers the
     * preferred name, so that writing them again moves the page to it.
     */
    public java.util.Set<String> outdatedNames(FinanceEntity entity, JsonNode page,
                                              Map<String, List<String>> optionsByProperty) {
        java.util.Set<String> columns = new java.util.LinkedHashSet<>();
        for (Field field : entity.fields()) {
            if (field.type() != FinanceEntity.Type.SELECT || field.free()) {
                continue;
            }
            String name = page.path("properties").path(field.property()).path("select").path("name").asText(null);
            String value = name == null ? null : valueOf(field, name);
            if (value == null) {
                continue;
            }
            String preferred = field.options().get(value).get(0);
            if (!preferred.equals(name)
                    && optionsByProperty.getOrDefault(field.property(), List.of()).contains(preferred)) {
                columns.add(field.column());
            }
        }
        return columns;
    }

    /**
     * Builds the property map for the given columns.
     *
     * @param optionsByProperty option names each select currently has in Notion
     * @param externalId        (target table, local id) to Notion page id
     */
    public Map<String, Object> write(FinanceEntity entity, Map<String, String> values,
                                     Map<String, List<String>> optionsByProperty,
                                     BiFunction<String, UUID, Optional<String>> externalId) {
        Map<String, Object> props = new LinkedHashMap<>();
        for (Field field : entity.fields()) {
            if (!values.containsKey(field.column())) {
                continue;
            }
            String value = values.get(field.column());
            switch (field.type()) {
                case TITLE -> props.put(field.property(), Map.of("title", richText(value)));
                case TEXT -> props.put(field.property(), Map.of("rich_text", richText(value)));
                case NUMBER -> props.put(field.property(),
                    nullable("number", value == null ? null : new BigDecimal(value)));
                case DATE, DATETIME -> props.put(field.property(),
                    nullable("date", value == null ? null : Map.of("start", value)));
                case CHECKBOX -> props.put(field.property(), Map.of("checkbox", Boolean.parseBoolean(value)));
                case SELECT, ACCOUNT_TYPE, STATUS -> {
                    String kind = field.type() == FinanceEntity.Type.STATUS ? "status" : "select";
                    props.put(field.property(), nullable(kind, value == null
                        ? null : Map.of("name", optionName(field, value, optionsByProperty))));
                }
                case RELATION -> {
                    if (value == null) {
                        props.put(field.property(), Map.of("relation", List.of()));
                    } else {
                        externalId.apply(field.target(), UUID.fromString(value)).ifPresent(id ->
                            props.put(field.property(), Map.of("relation", List.of(Map.of("id", id)))));
                    }
                }
            }
        }
        if (entity == FinanceEntity.NETWORTH && values.get("snapshot_date") != null) {
            props.put("Name", Map.of("title", richText(values.get("snapshot_date"))));
        }
        return props;
    }

    private static String optionName(Field field, String value, Map<String, List<String>> existing) {
        if (field.free()) {
            return value;
        }
        List<String> names = field.options().get(value);
        List<String> present = existing.getOrDefault(field.property(), List.of());
        return names.stream().filter(present::contains).findFirst().orElse(names.get(0));
    }

    private static String valueOf(Field field, String optionName) {
        return field.options().entrySet().stream()
            .filter(e -> e.getValue().stream().anyMatch(optionName::equalsIgnoreCase))
            .map(Map.Entry::getKey)
            .findFirst()
            .orElse(null);
    }

    /** The panel group, when set, says more than the legacy account type. */
    private static String accountType(Field field, JsonNode props) {
        String group = props.path("Grupo").path("select").path("name").asText("");
        if (group.equals("Deuda de consumo") || group.equals("Hipotecario")) {
            return "LIABILITY";
        }
        if (group.equals("Dinero disponible")) {
            return "ASSET";
        }
        String name = props.path(field.property()).path("select").path("name").asText(null);
        return name == null ? null : valueOf(field, name);
    }

    private static String scalar(Field field, JsonNode property) {
        return switch (field.type()) {
            case TITLE, TEXT -> {
                StringBuilder text = new StringBuilder();
                for (JsonNode item : property.path(field.type() == FinanceEntity.Type.TITLE
                        ? "title" : "rich_text")) {
                    String plain = item.path("plain_text").asText(null);
                    text.append(plain != null ? plain : item.path("text").path("content").asText(""));
                }
                yield text.isEmpty() ? null : text.toString();
            }
            case NUMBER -> {
                JsonNode number = property.path("number");
                yield number.isNumber()
                    ? number.decimalValue().setScale(field.column().equals("rate_ea") ? 6 : 4,
                        java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
                    : null;
            }
            case DATE -> {
                String start = property.path("date").path("start").asText(null);
                yield start == null ? null : start.substring(0, 10);
            }
            case DATETIME -> {
                String start = property.path("date").path("start").asText(null);
                yield start == null ? null : FinanceTime.canonical(start);
            }
            case CHECKBOX -> String.valueOf(property.path("checkbox").asBoolean(false));
            default -> throw new IllegalStateException("Not a scalar: " + field.type());
        };
    }

    private static List<Map<String, Object>> richText(String value) {
        if (value == null) {
            return Collections.emptyList();
        }
        return List.of(Map.of("type", "text",
            "text", Map.of("content", value.substring(0, Math.min(2000, value.length())))));
    }

    private static Map<String, Object> nullable(String key, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
    }
}
