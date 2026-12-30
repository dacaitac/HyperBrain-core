package com.hyperbrain.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hyperbrain.support.DataFixture;
import com.hyperbrain.support.IntegrationTest;
import com.hyperbrain.sync.application.FinanceSyncService;
import com.hyperbrain.sync.application.FinanceSyncService.Summary;
import com.hyperbrain.sync.domain.NotionApiException;
import com.hyperbrain.sync.domain.NotionPageNotFoundException;
import com.hyperbrain.sync.domain.model.FinanceEntity;
import com.hyperbrain.sync.domain.port.out.NotionPort;
import com.hyperbrain.sync.domain.port.out.SyncMappingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@IntegrationTest
@Import(FinanceNotionSyncIT.FakeNotionConfig.class)
@DisplayName("Finance tables mirrored both ways with Notion")
class FinanceNotionSyncIT {

    private static final String ACCOUNTS = "ds-accounts";
    private static final String CATEGORIES = "ds-categories";
    private static final String TRANSACTIONS = "ds-transactions";
    private static final ObjectMapper JSON = new ObjectMapper();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("app.features.sync.notion-inbound.enabled", () -> "true");
        registry.add("app.features.sync.notion-outbound.enabled", () -> "true");
        registry.add("app.features.sync.finance-notion.enabled", () -> "true");
        // Passes are run by hand here; the one the application asks for on start never fires.
        registry.add("app.features.sync.finance-notion.debounce-ms", () -> "3600000");
        registry.add("app.features.sync.finance-notion.max-deletes-per-pass", () -> "3");
        registry.add("app.sync.notion.token", () -> "test-token");
        registry.add("app.sync.notion.fin-accounts-data-source-id", () -> ACCOUNTS);
        registry.add("app.sync.notion.fin-categories-data-source-id", () -> CATEGORIES);
        registry.add("app.sync.notion.fin-transactions-data-source-id", () -> TRANSACTIONS);
        registry.add("app.sync.notion.fin-goals-data-source-id", () -> "");
        registry.add("app.sync.notion.fin-budgets-data-source-id", () -> "");
        registry.add("app.sync.notion.fin-networth-data-source-id", () -> "");
    }

    @TestConfiguration
    static class FakeNotionConfig {
        @Bean
        @Primary
        FakeNotion fakeNotion() {
            return new FakeNotion();
        }
    }

    /** Notion as far as the sync can see it: pages that are queried, patched and archived. */
    static class FakeNotion implements NotionPort {
        final Map<String, ObjectNode> pages = new LinkedHashMap<>();
        final Map<String, String> parents = new LinkedHashMap<>();
        final List<String> writes = new ArrayList<>();
        boolean failQueries;
        boolean failWrites;
        List<String> typeOptions = List.of("Gasto", "Activo");
        private int sequence;

        void reset() {
            pages.clear();
            parents.clear();
            writes.clear();
            failQueries = false;
            failWrites = false;
            typeOptions = List.of("Gasto", "Activo");
        }

        String add(String dataSource, Map<String, Object> props) {
            String id = String.format("%032x", ++sequence);
            ObjectNode page = JSON.createObjectNode().put("id", id).put("archived", false);
            page.set("properties", JSON.valueToTree(props));
            pages.put(id, page);
            parents.put(id, dataSource);
            return id;
        }

        void set(String pageId, String property, Object value) {
            ((ObjectNode) pages.get(pageId).path("properties")).set(property, JSON.valueToTree(value));
        }

        JsonNode property(String pageId, String name) {
            return pages.get(pageId).path("properties").path(name);
        }

        @Override
        public String createPage(String dataSourceId, Map<String, Object> props) {
            write("create");
            return add(dataSourceId, props);
        }

        @Override
        public void updatePage(String pageId, Map<String, Object> props) {
            write("update " + props.keySet());
            props.forEach((name, value) -> set(pageId, name, value));
        }

        @Override
        public void archivePage(String pageId) {
            write("archive");
            pages.get(pageId).put("archived", true);
        }

        private void write(String what) {
            if (failWrites) {
                throw new NotionApiException("down");
            }
            writes.add(what);
        }

        @Override
        public String retrievePage(String pageId) {
            if (!pages.containsKey(pageId)) {
                throw new NotionPageNotFoundException(pageId);
            }
            return pages.get(pageId).toString();
        }

        @Override
        public List<String> queryAllPages(String dataSourceId) {
            if (failQueries) {
                throw new NotionApiException("down");
            }
            return pages.entrySet().stream()
                .filter(e -> parents.get(e.getKey()).equals(dataSourceId))
                .filter(e -> !e.getValue().path("archived").asBoolean())
                .map(e -> e.getValue().toString())
                .toList();
        }

        @Override
        public String retrieveDataSource(String dataSourceId) {
            ObjectNode properties = JSON.createObjectNode();
            for (FinanceEntity entity : FinanceEntity.values()) {
                entity.fields().forEach(f -> properties.putObject(f.property()).put("type", "other"));
            }
            options(properties.putObject("Type"), typeOptions.toArray(String[]::new));
            options(properties.putObject("Status"), "Completed", "Pending");
            return JSON.createObjectNode().set("properties", properties).toString();
        }

        private void options(ObjectNode property, String... names) {
            var list = property.put("type", "select").putObject("select").putArray("options");
            for (String name : names) {
                list.addObject().put("name", name);
            }
        }
    }

    private static Map<String, Object> title(String text) {
        return Map.of("title", List.of(Map.of("plain_text", text)));
    }

    private static Map<String, Object> select(String name) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("select", name == null ? null : Map.of("name", name));
        return value;
    }

    private static Map<String, Object> number(long value) {
        return Map.of("number", value);
    }

    private static Map<String, Object> date(String start) {
        return Map.of("date", Map.of("start", start));
    }

    private static Map<String, Object> relation(String... ids) {
        return Map.of("relation", java.util.Arrays.stream(ids).map(id -> Map.of("id", id)).toList());
    }

    @Autowired private FinanceSyncService sync;
    @Autowired private FakeNotion notion;
    @Autowired private JdbcTemplate jdbc;
    @MockitoSpyBean private SyncMappingRepository mappings;

    private String account;
    private String parentCategory;
    private String category;
    private String expense;

    @BeforeEach
    void seed() throws Exception {
        for (String table : List.of("sync_mappings", "fin_transaction", "fin_category", "fin_account")) {
            jdbc.update("DELETE FROM " + table);
        }
        try (var connection = jdbc.getDataSource().getConnection()) {
            DataFixture.insertSystemUser(connection);
        }
        notion.reset();
        account = notion.add(ACCOUNTS, Map.of("Name", title("Nequi"), "Type", select("Activo"),
            "Balance", number(1000), "In Zero Debt Goal", Map.of("checkbox", false)));
        // The child comes first, so its parent is not mapped yet when it is imported.
        category = notion.add(CATEGORIES, Map.of("Name", title("Groceries"), "Flow Type", select("Gasto"),
            "Parent", relation()));
        parentCategory = notion.add(CATEGORIES, Map.of("Name", title("Food"), "Flow Type", select("Expense"),
            "Parent", relation()));
        notion.set(category, "Parent", relation(parentCategory));
        expense = notion.add(TRANSACTIONS, transaction("Market", "Gasto", 34700, "2026-03-05"));
        notion.add(TRANSACTIONS, transaction("Old", "Gasto", 1, "2025-12-31"));
        notion.add(TRANSACTIONS, transaction("No type", null, 5, "2026-04-01"));
    }

    private Map<String, Object> transaction(String name, String type, long amount, String day) {
        return Map.of("Description", title(name), "Type", select(type), "Status", select(null),
            "Amount", number(amount), "Occurred At", date(day), "Origin Account", relation(account),
            "Destination Account", relation(), "Category", relation(category));
    }

    private Summary transactions() {
        return sync.reconcile().get(FinanceEntity.TRANSACTION);
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("SELECT * FROM fin_transaction");
    }

    @Test
    @DisplayName("imports from 2026 with relations, and then settles without writing anything")
    void imports_then_stays_still() {
        Map<FinanceEntity, Summary> first = sync.reconcile();
        assertThat(first.get(FinanceEntity.TRANSACTION).imported).isEqualTo(1);
        assertThat(first.get(FinanceEntity.TRANSACTION).skipped).isEqualTo(1);
        assertThat(row()).containsEntry("description", "Market").containsEntry("type", "EXPENSE")
            .containsEntry("status", "COMPLETED");
        assertThat(row().get("origin_account_id")).isNotNull();
        assertThat(row().get("category_id")).isNotNull();

        sync.reconcile();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fin_category WHERE parent_id IS NOT NULL",
            Integer.class)).isEqualTo(1);

        Map<FinanceEntity, Summary> third = sync.reconcile();
        assertThat(third.values()).allSatisfy(s -> {
            assertThat(s.changes()).isZero();
            assertThat(s.failed).isZero();
        });
        assertThat(notion.writes).isEmpty();
    }

    @Test
    @DisplayName("carries each side's edits to the other; Notion wins when both changed a field")
    void merges_field_by_field() {
        sync.reconcile();
        notion.set(expense, "Amount", number(40000));
        jdbc.update("UPDATE fin_transaction SET description = 'Fruit', amount = 1, status = 'PENDING'");

        Summary summary = transactions();

        assertThat(summary.pulled).isEqualTo(1);
        assertThat(summary.pushed).isEqualTo(1);
        assertThat((java.math.BigDecimal) row().get("amount")).isEqualByComparingTo("40000");
        assertThat(notion.property(expense, "Description").path("title").get(0).path("text").path("content")
            .asText()).isEqualTo("Fruit");
        assertThat(notion.property(expense, "Status").path("select").path("name").asText()).isEqualTo("Pending");
        assertThat(notion.property(expense, "Amount").path("number").asLong()).isEqualTo(40000);
        assertThat(transactions().changes()).isZero();
    }

    @Test
    @DisplayName("a row born in the database gets a page, with the option names Notion has")
    void exports_new_rows() {
        sync.reconcile();
        jdbc.update("""
            INSERT INTO fin_transaction (description, type, amount, occurred_at, origin_account_id, source)
            SELECT 'From app', 'EXPENSE', 500, '2026-05-01T14:30:00-05:00', id, 'APP' FROM fin_account""");

        assertThat(transactions().exported).isEqualTo(1);

        String page = notion.pages.keySet().stream().reduce((a, b) -> b).orElseThrow();
        assertThat(notion.property(page, "Type").path("select").path("name").asText()).isEqualTo("Gasto");
        assertThat(notion.property(page, "Occurred At").path("date").path("start").asText())
            .isEqualTo("2026-05-01T14:30:00-05:00");
        assertThat(notion.property(page, "Origin Account").path("relation").get(0).path("id").asText())
            .isEqualTo(account);
        assertThat(transactions().changes()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fin_transaction", Integer.class)).isEqualTo(2);
    }

    @Test
    @DisplayName("deletes on one side are hard deletes on the other")
    void deletes_both_ways() {
        sync.reconcile();
        notion.pages.get(expense).put("archived", true);
        assertThat(transactions().deletedLocal).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fin_transaction", Integer.class)).isZero();

        jdbc.update("DELETE FROM fin_account");
        sync.reconcile();
        assertThat(notion.pages.get(account).path("archived").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("an outage or a mass disappearance deletes nothing")
    void refuses_to_wipe() {
        for (int i = 0; i < 4; i++) {
            notion.add(TRANSACTIONS, transaction("t" + i, "Gasto", 10 + i, "2026-06-01"));
        }
        sync.reconcile();

        notion.failQueries = true;
        sync.reconcile();
        notion.failQueries = false;
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fin_transaction", Integer.class)).isEqualTo(5);

        jdbc.update("DELETE FROM fin_transaction");
        Summary summary = transactions();
        assertThat(summary.deletesBlocked).isEqualTo(5);
        assertThat(notion.writes).doesNotContain("archive");
    }

    @Test
    @DisplayName("a failed write is retried on the next pass")
    void retries_failed_writes() {
        sync.reconcile();
        jdbc.update("UPDATE fin_transaction SET amount = 99");
        notion.failWrites = true;
        assertThat(transactions().failed).isEqualTo(1);
        notion.failWrites = false;
        assertThat(transactions().pushed).isEqualTo(1);
        assertThat(notion.property(expense, "Amount").path("number").asLong()).isEqualTo(99);
    }

    @Test
    @DisplayName("moves pages to the preferred option name once the database offers it, keeping the value")
    void adopts_preferred_option_names() {
        sync.reconcile();
        notion.typeOptions = List.of("Gasto", "Expense", "Activo", "Asset");

        transactions();

        assertThat(notion.property(expense, "Type").path("select").path("name").asText()).isEqualTo("Expense");
        assertThat(row()).containsEntry("type", "EXPENSE");
        assertThat(transactions().changes()).isZero();
    }

    @Test
    @DisplayName("resolves relations from the links read once, never one query per relation")
    void reads_the_links_once_per_pass() {
        sync.reconcile();
        sync.reconcile();

        verify(mappings, never()).findByExternalSystemAndId(anyString(), anyString());
        verify(mappings, never()).findByExternalSystemAndLocalId(anyString(), any());
    }

    @Test
    @DisplayName("a renamed or missing property never empties a column")
    void ignores_missing_properties() {
        sync.reconcile();
        ((ObjectNode) notion.pages.get(expense).path("properties")).remove("Description");
        transactions();
        assertThat(row()).containsEntry("description", "Market");
    }
}
