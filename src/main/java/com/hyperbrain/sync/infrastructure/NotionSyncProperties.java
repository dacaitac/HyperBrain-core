package com.hyperbrain.sync.infrastructure;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Connection to the Notion API, shared by both directions of the sync. Bound from the {@code app.sync.notion.*}
 * namespace; the token and database ids are provisioned via SOPS in HyperBrain-Infra (CA-12).
 */
@ConfigurationProperties(prefix = "app.sync.notion")
public class NotionSyncProperties {

    /** Notion API root; overridden in integration tests to point at the WireMock stub. */
    private String baseUrl = "https://api.notion.com";

    /** Integration token (secret; never logged). */
    private String token = "";

    /** Notion API version header; data sources require 2025-09-03. */
    private String notionVersion = "2025-09-03";

    /** Data source id of the Tasks database. */
    private String tasksDataSourceId = "";

    /** Data source id of the Cycles database. */
    private String cyclesDataSourceId = "";

    /**
     * Notion user id of this integration's bot (the {@code last_edited_by} Notion stamps on the
     * Core's own writes). Drives the outbound staleness guard: a page whose last human editor is a
     * <em>person</em> (id ≠ this) has an edit in flight, so a full-mirror write-back that would
     * clobber it is discarded (the inbound webhook reconciles). Obtainable once via
     * {@code GET /v1/users/me}; provisioned via SOPS in HyperBrain-Infra. When blank the guard is
     * inert (the actor cannot be identified), so the write-back proceeds as before.
     */
    private String botUserId = "";

    /** Database id of the Tasks database (webhook parents may carry it instead of the data source id, HU-14). */
    private String tasksDatabaseId = "";

    /** Database id of the Cycles database (HU-14). */
    private String cyclesDatabaseId = "";

    /** Data source of the finance Accounts database; blank leaves that table out of the sync. */
    private String finAccountsDataSourceId = "";

    /** Data source of the finance Categories database; blank leaves that table out of the sync. */
    private String finCategoriesDataSourceId = "";

    /** Data source of the finance Goals database; blank leaves that table out of the sync. */
    private String finGoalsDataSourceId = "";

    /** Data source of the finance Budgets database; blank leaves that table out of the sync. */
    private String finBudgetsDataSourceId = "";

    /** Data source of the finance Networth database; blank leaves that table out of the sync. */
    private String finNetworthDataSourceId = "";

    /** Data source of the finance Transactions database; blank leaves that table out of the sync. */
    private String finTransactionsDataSourceId = "";

    /** Attempts per request before the failure escalates (429/5xx/IO, CA-8/CA-13). */
    private int maxAttempts = 3;

    /** Minimum spacing between requests, ms (~3 rps Notion rate limit, RNF-01). */
    private long minRequestIntervalMs = 350;

    /** Base delay of the exponential backoff, ms (doubles per attempt). */
    private long backoffBaseMs = 500;

    /** HTTP connect timeout, ms. */
    private long connectTimeoutMs = 5000;

    /** HTTP read timeout, ms. */
    private long readTimeoutMs = 15000;

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }

    public String getNotionVersion() {
        return notionVersion;
    }

    public void setNotionVersion(String notionVersion) {
        this.notionVersion = notionVersion;
    }

    public String getTasksDataSourceId() {
        return tasksDataSourceId;
    }

    public void setTasksDataSourceId(String tasksDataSourceId) {
        this.tasksDataSourceId = tasksDataSourceId;
    }

    public String getCyclesDataSourceId() {
        return cyclesDataSourceId;
    }

    public void setCyclesDataSourceId(String cyclesDataSourceId) {
        this.cyclesDataSourceId = cyclesDataSourceId;
    }

    public String getBotUserId() {
        return botUserId;
    }

    public void setBotUserId(String botUserId) {
        this.botUserId = botUserId;
    }

    public String getTasksDatabaseId() {
        return tasksDatabaseId;
    }

    public void setTasksDatabaseId(String tasksDatabaseId) {
        this.tasksDatabaseId = tasksDatabaseId;
    }

    public String getCyclesDatabaseId() {
        return cyclesDatabaseId;
    }

    public void setCyclesDatabaseId(String cyclesDatabaseId) {
        this.cyclesDatabaseId = cyclesDatabaseId;
    }

    public String getFinAccountsDataSourceId() {
        return finAccountsDataSourceId;
    }

    public void setFinAccountsDataSourceId(String id) {
        this.finAccountsDataSourceId = id;
    }

    public String getFinCategoriesDataSourceId() {
        return finCategoriesDataSourceId;
    }

    public void setFinCategoriesDataSourceId(String id) {
        this.finCategoriesDataSourceId = id;
    }

    public String getFinGoalsDataSourceId() {
        return finGoalsDataSourceId;
    }

    public void setFinGoalsDataSourceId(String id) {
        this.finGoalsDataSourceId = id;
    }

    public String getFinBudgetsDataSourceId() {
        return finBudgetsDataSourceId;
    }

    public void setFinBudgetsDataSourceId(String id) {
        this.finBudgetsDataSourceId = id;
    }

    public String getFinNetworthDataSourceId() {
        return finNetworthDataSourceId;
    }

    public void setFinNetworthDataSourceId(String id) {
        this.finNetworthDataSourceId = id;
    }

    public String getFinTransactionsDataSourceId() {
        return finTransactionsDataSourceId;
    }

    public void setFinTransactionsDataSourceId(String id) {
        this.finTransactionsDataSourceId = id;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(int maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public long getMinRequestIntervalMs() {
        return minRequestIntervalMs;
    }

    public void setMinRequestIntervalMs(long minRequestIntervalMs) {
        this.minRequestIntervalMs = minRequestIntervalMs;
    }

    public long getBackoffBaseMs() {
        return backoffBaseMs;
    }

    public void setBackoffBaseMs(long backoffBaseMs) {
        this.backoffBaseMs = backoffBaseMs;
    }

    public long getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(long connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public long getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public void setReadTimeoutMs(long readTimeoutMs) {
        this.readTimeoutMs = readTimeoutMs;
    }
}
