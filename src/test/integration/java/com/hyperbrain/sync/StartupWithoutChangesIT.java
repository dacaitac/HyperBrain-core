package com.hyperbrain.sync;

import com.hyperbrain.HyperBrainApplication;
import com.hyperbrain.support.ContainersConfiguration;
import com.hyperbrain.support.DataFixture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Boots the application as production would, with {@code features.yml} as shipped and the schedulers and
 * listeners running, over data that any of the switched-off automations would rewrite.
 */
@SpringBootTest(properties = {
    "spring.cloud.aws.region.static=us-east-1",
    "spring.cloud.aws.credentials.access-key=test",
    "spring.cloud.aws.credentials.secret-key=test",
    "spring.flyway.enabled=true",
    "app.runtime.scheduling-enabled=false",
    "app.runtime.listeners-enabled=false",
    "app.features.sync.outbox-relay.listen-enabled=false"
})
@ImportTestcontainers(ContainersConfiguration.class)
@DisplayName("Startup — booting the shipped configuration changes no row")
class StartupWithoutChangesIT {

    private static final Duration SETTLE = Duration.ofSeconds(5);

    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("an overdue, unscored, recurring backlog is exactly as it was after the boot")
    void boot_changes_no_row() throws Exception {
        // Given
        jdbcTemplate.update("DELETE FROM outbox_events");
        jdbcTemplate.update("DELETE FROM sync_mappings");
        jdbcTemplate.update("DELETE FROM core_execution_profile");
        jdbcTemplate.update("DELETE FROM core_executable");
        try (var conn = jdbcTemplate.getDataSource().getConnection()) {
            DataFixture.insertSystemUser(conn);
        }
        jdbcTemplate.update("""
            INSERT INTO core_executable (id, user_id, name, type, status, start_time, frequency)
            SELECT gen_random_uuid(), id, 'Overdue habit', 'HABIT', 'TODO', now() - interval '10 days', 1
            FROM sys_user
            """);
        String before = rows();

        // When
        try (ConfigurableApplicationContext application = boot()) {
            Thread.sleep(SETTLE);

            // Then
            assertThat(application.isRunning()).isTrue();
            assertThat(rows()).isEqualTo(before);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class))
                .isZero();
        }
    }

    private static ConfigurableApplicationContext boot() {
        var postgres = ContainersConfiguration.POSTGRES;
        var localstack = ContainersConfiguration.LOCALSTACK;
        return new SpringApplicationBuilder(HyperBrainApplication.class)
            .web(WebApplicationType.NONE)
            .run(
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.cloud.aws.sqs.endpoint=" + localstack.getEndpoint(),
                "--spring.cloud.aws.region.static=us-east-1",
                "--spring.cloud.aws.credentials.access-key=test",
                "--spring.cloud.aws.credentials.secret-key=test");
    }

    private String rows() {
        return jdbcTemplate.queryForObject(
            "SELECT string_agg(to_jsonb(e)::text, chr(10) ORDER BY e.id) FROM core_executable e", String.class);
    }
}
