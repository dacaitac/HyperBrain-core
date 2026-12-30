package com.hyperbrain.sync.domain.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The finance tables mirrored both ways with a Notion database, and how each column maps to a
 * property. Declaration order is the sync order: a relation's target comes before whoever points at it.
 */
public enum FinanceEntity {

    ACCOUNT("fin_account", true, List.of(
        Field.of("Name", "name", Type.TITLE).mandatory(),
        Field.of("Type", "type", Type.ACCOUNT_TYPE).defaultsTo("ASSET")
            .options("ASSET", "Asset", "Activo", "Bank", "Ahorro", "Debito")
            .options("LIABILITY", "Liability", "Pasivo", "Loan", "Crédito"),
        Field.of("Kind", "kind", Type.SELECT)
            .options("LIQUIDITY", "Liquidity").options("INVESTMENT", "Investment").options("CARD", "Card")
            .options("LOAN", "Loan").options("MORTGAGE", "Mortgage").options("OTHER", "Other"),
        Field.of("Balance", "balance", Type.NUMBER),
        Field.of("Balance As Of", "balance_as_of", Type.DATE),
        Field.of("Rate EA", "rate_ea", Type.NUMBER),
        Field.of("Monthly Payment", "monthly_payment", Type.NUMBER),
        Field.of("In Zero Debt Goal", "in_zero_debt_goal", Type.CHECKBOX),
        Field.of("In Budget", "in_budget", Type.CHECKBOX),
        Field.of("Note", "note", Type.TEXT))),

    CATEGORY("fin_category", true, List.of(
        Field.of("Name", "name", Type.TITLE).mandatory(),
        Field.of("Flow Type", "flow_type", Type.SELECT).defaultsTo("EXPENSE")
            .options("EXPENSE", "Expense", "Gasto").options("INCOME", "Income", "Ingreso"),
        Field.of("Panel Group", "panel_group", Type.SELECT).anyOption(),
        Field.relation("Parent", "parent_id", "fin_category"))),

    GOAL("fin_goal", true, List.of(
        Field.of("Name", "name", Type.TITLE).mandatory(),
        Field.of("Target Amount", "target_amount", Type.NUMBER),
        Field.of("Accumulated Amount", "accumulated_amount", Type.NUMBER).defaultsTo("0"),
        Field.of("Status", "status", Type.STATUS).defaultsTo("SAVING")
            .options("SAVING", "In progress", "Saving", "Not started")
            .options("FUNDED", "Funded")
            .options("COMPLETED", "Done", "Completed"),
        Field.relation("Cycles", "cycle_id", "core_cycle"))),

    BUDGET("fin_budget", true, List.of(
        Field.of("Name", "name", Type.TITLE).mandatory(),
        Field.of("Panel Group", "panel_group", Type.SELECT).anyOption().mandatory(),
        Field.of("Limit Amount", "limit_amount", Type.NUMBER).mandatory(),
        Field.of("Start Date", "start_date", Type.DATE).mandatory(),
        Field.of("End Date", "end_date", Type.DATE).mandatory())),

    NETWORTH("fin_networth_snapshot", true, List.of(
        Field.of("Date", "snapshot_date", Type.DATE).mandatory(),
        Field.of("Total Assets", "total_assets", Type.NUMBER).mandatory(),
        Field.of("Total Liabilities", "total_liabilities", Type.NUMBER).mandatory(),
        Field.of("Net Worth", "net_worth", Type.NUMBER).mandatory())),

    TRANSACTION("fin_transaction", false, List.of(
        Field.of("Description", "description", Type.TITLE),
        Field.of("Type", "type", Type.SELECT).mandatory()
            .options("EXPENSE", "Expense", "Gasto").options("INCOME", "Income", "Ingreso")
            .options("TRANSFER", "Transfer", "Transferencia"),
        Field.of("Status", "status", Type.SELECT).defaultsTo("COMPLETED")
            .options("COMPLETED", "Completed", "Completado").options("PENDING", "Pending", "Pendiente")
            .options("PLANNED", "Planned", "Planificado"),
        Field.of("Amount", "amount", Type.NUMBER).mandatory(),
        Field.of("Occurred At", "occurred_at", Type.DATETIME).mandatory(),
        Field.relation("Origin Account", "origin_account_id", "fin_account"),
        Field.relation("Destination Account", "destination_account_id", "fin_account"),
        Field.relation("Category", "category_id", "fin_category"),
        Field.relation("Activity", "executable_id", "core_executable"),
        Field.relation("Cycles", "cycle_id", "core_cycle")));

    /** How a property is read from and written to Notion. */
    public enum Type { TITLE, TEXT, NUMBER, DATE, DATETIME, CHECKBOX, SELECT, STATUS, ACCOUNT_TYPE, RELATION }

    /**
     * One property/column pair.
     *
     * @param property     Notion property name
     * @param column       table column
     * @param type         conversion
     * @param options      database value to accepted option names; the first name is preferred
     * @param target       table a relation points at
     * @param required     a row cannot exist without it
     * @param defaultValue value of a new row when the page leaves it empty
     * @param free         a select whose option names are stored as they are
     */
    public record Field(String property, String column, Type type, Map<String, List<String>> options,
                        String target, boolean required, String defaultValue, boolean free) {

        static Field of(String property, String column, Type type) {
            return new Field(property, column, type, Map.of(), null, false, null, false);
        }

        static Field relation(String property, String column, String target) {
            return new Field(property, column, Type.RELATION, Map.of(), target, false, null, false);
        }

        Field mandatory() {
            return new Field(property, column, type, options, target, true, defaultValue, free);
        }

        Field defaultsTo(String value) {
            return new Field(property, column, type, options, target, required, value, free);
        }

        Field anyOption() {
            return new Field(property, column, type, options, target, required, defaultValue, true);
        }

        Field options(String value, String... names) {
            Map<String, List<String>> merged = new LinkedHashMap<>(options);
            merged.put(value, List.of(names));
            return new Field(property, column, type, merged, target, required, defaultValue, free);
        }

        /** An empty page property says nothing about a column that cannot be empty. */
        public boolean emptyMeansUnknown() {
            return required || defaultValue != null;
        }
    }

    private final String table;
    private final boolean ownedByUser;
    private final List<Field> fields;

    FinanceEntity(String table, boolean ownedByUser, List<Field> fields) {
        this.table = table;
        this.ownedByUser = ownedByUser;
        this.fields = fields;
    }

    public String table() {
        return table;
    }

    /** Whether the table has its own {@code user_id} column. */
    public boolean ownedByUser() {
        return ownedByUser;
    }

    public List<Field> fields() {
        return fields;
    }
}
