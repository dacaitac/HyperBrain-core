package com.hyperbrain.shared.features;

import com.hyperbrain.support.TestFeatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("FeatureEnvironmentGuard: an ambiguous feature configuration does not start")
class FeatureEnvironmentGuardTest {

    @Test
    @DisplayName("features.yml as shipped is valid, with only the synchronization on")
    void shipped_configuration_is_valid() {
        assertThatCode(() -> FeatureEnvironmentGuard.verify(TestFeatures.environment()))
            .doesNotThrowAnyException();

        FeaturesProperties shipped = TestFeatures.shipped();
        assertThat(Arrays.stream(Feature.values()).filter(shipped::isEnabled))
            .containsExactlyInAnyOrder(Feature.NOTION_INBOUND, Feature.NOTION_OUTBOUND,
                Feature.APPLE_INBOUND, Feature.APPLE_OUTBOUND, Feature.OUTBOX_RELAY);
    }

    @Test
    @DisplayName("every switch of the tree is a Feature, and the other way around")
    void switches_and_features_match() {
        assertThat(FeatureKeys.EXPECTED.stream()
            .filter(key -> key.endsWith(".enabled")))
            .containsExactlyInAnyOrderElementsOf(Arrays.stream(Feature.values()).map(Feature::property).toList());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("features")
    @DisplayName("each feature reads its own switch")
    void each_feature_reads_its_switch(Feature feature) {
        FeaturesProperties shipped = TestFeatures.shipped();
        boolean flipped = !shipped.isEnabled(feature);

        FeaturesProperties changed = TestFeatures.with(feature.path() + ".enabled=" + flipped);

        assertThat(Arrays.stream(Feature.values())
            .filter(other -> changed.isEnabled(other) != shipped.isEnabled(other)))
            .containsExactly(feature);
    }

    @ParameterizedTest(name = "without {0}")
    @MethodSource("keys")
    @DisplayName("a missing key stops the startup and is named")
    void missing_key_is_rejected(String key) {
        StandardEnvironment environment = without(key);

        assertThatThrownBy(() -> FeatureEnvironmentGuard.verify(environment))
            .isInstanceOf(FeatureConfigurationException.class)
            .hasMessageContaining(key + " is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"planner.replan.enabeld", "planner.replna.enabled", "rules.overdue-sweep.crn"})
    @DisplayName("an unknown key, such as a typo, stops the startup")
    void unknown_key_is_rejected(String key) {
        assertThatThrownBy(() -> FeatureEnvironmentGuard.verify(TestFeatures.environment(key + "=true")))
            .isInstanceOf(FeatureConfigurationException.class)
            .hasMessageContaining(key + " is not a known feature setting");
    }

    @ParameterizedTest(name = "{0}={1}")
    @CsvSource({
        "sync.outbox-relay.batch-size, 0",
        "sync.apple-outbound.on-completion, archive",
        "planner.replan.enabled, maybe",
        "rules.overdue-sweep.zone, Nowhere/City"})
    @DisplayName("an invalid value stops the startup")
    void invalid_value_is_rejected(String key, String value) {
        assertThatThrownBy(() -> FeatureEnvironmentGuard.verify(TestFeatures.environment(key + "=" + value)))
            .isInstanceOf(FeatureConfigurationException.class)
            .hasMessageContaining("invalid value");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        "app.core.overdue-sweep.enabled", "app.cognitive.llm-propose.enabled", "app.sync.consumer.enabled",
        "app.sync.notion.writes-enabled", "app.outbox.scheduling-enabled", "app.telemetry.consumer.enabled",
        "app.planner.humanize.batch-band-width"})
    @DisplayName("a setting from before features.yml stops the startup")
    void legacy_property_is_rejected(String name) {
        StandardEnvironment environment = TestFeatures.environment();
        environment.getPropertySources().addFirst(new MapPropertySource("some file", Map.of(name, "true")));

        assertRejected(environment, name + " is no longer read");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        "APP_CORE_OVERDUE_SWEEP_ENABLED", "APP_COGNITIVE_LLM_PROPOSE_ENABLED",
        "APP_PLANNER_DELIVERY_SCHEDULING_ENABLED", "APP_TELEMETRY_ROLLUP_SCHEDULING_ENABLED",
        "USER_COMMANDS_CONSUMER_ENABLED", "SYNC_RESULTS_CONSUMER_ENABLED", "NOTION_SYNC_ENABLED",
        "NOTION_TIMEBLOCKS_INBOUND_ENABLED", "SYNC_APPLE_ECHO_WINDOW"})
    @DisplayName("an environment variable from before features.yml stops the startup")
    void legacy_variable_is_rejected(String name) {
        assertRejected(withVariable(name, "true"), name + " is no longer read");
    }

    @Test
    @DisplayName("connection settings that remain in the environment are accepted")
    void connection_settings_are_accepted() {
        assertThatCode(() -> FeatureEnvironmentGuard.verify(withVariable("APP_SYNC_NOTION_TOKEN", "x")))
            .doesNotThrowAnyException();
        assertThatCode(() -> FeatureEnvironmentGuard.verify(withVariable("NOTION_TASKS_DATABASE_ID", "x")))
            .doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "{0} in {1}")
    @CsvSource({
        "APP_FEATURES_PLANNER_REPLAN_ENABLED, systemEnvironment",
        "app.features.planner.replan.enabled, systemProperties",
        "app.features.planner.replan.enabled, commandLineArgs",
        "app.features.planner.replan.enabled, spring.application.json"})
    @DisplayName("a feature cannot be set from outside the files")
    void external_source_is_rejected(String name, String source) {
        StandardEnvironment environment = TestFeatures.environment();
        environment.getPropertySources().addFirst(new MapPropertySource(source, Map.of(name, "true")));

        assertRejected(environment, name + " comes from " + source);
    }

    @Test
    @DisplayName("the retired freeze profile stops the startup")
    void freeze_profile_is_rejected() {
        StandardEnvironment environment = TestFeatures.environment();
        environment.addActiveProfile("freeze");

        assertRejected(environment, "'freeze' profile no longer exists");
    }

    @ParameterizedTest(name = "{0} without {1}")
    @MethodSource("requirements")
    @DisplayName("a feature without the one it needs stops the startup, naming both")
    void unmet_dependency_is_rejected(Feature dependent, List<Feature> anyOf) {
        List<String> settings = new ArrayList<>();
        for (Feature feature : Feature.values()) {
            settings.add(feature.path() + ".enabled=" + !anyOf.contains(feature));
        }

        assertThatThrownBy(() -> FeatureEnvironmentGuard.verify(
            TestFeatures.environment(settings.toArray(String[]::new))))
            .isInstanceOf(FeatureConfigurationException.class)
            .hasMessageContaining(dependent.path() + " is enabled but requires ")
            .satisfies(ex -> anyOf.forEach(needed -> assertThat(ex).hasMessageContaining(needed.path())));
    }

    @Test
    @DisplayName("one of several alternatives is enough")
    void one_alternative_is_enough() {
        assertThatCode(() -> FeatureEnvironmentGuard.verify(TestFeatures.environment(
            "planner.morning-dispatch.enabled=true", "cognitive.llm-proposal.enabled=true")))
            .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a list the core writes to by default must be in scope")
    void default_list_must_be_in_scope() {
        assertRejected(TestFeatures.environment("sync.apple-outbound.default-reminder-list=Other"),
            "sync.apple-outbound.default-reminder-list is \"Other\"");
        assertRejected(TestFeatures.environment(
                "planner.replan.enabled=true", "planner.empty-agenda-notice.enabled=true"),
            "planner.empty-agenda-notice.reminder-list is \"HyperBrain\"");
    }

    private static void assertRejected(StandardEnvironment environment, String message) {
        assertThatThrownBy(() -> FeatureEnvironmentGuard.verify(environment))
            .isInstanceOf(FeatureConfigurationException.class)
            .hasMessageContaining(message);
    }

    private static Stream<Feature> features() {
        return Arrays.stream(Feature.values());
    }

    private static Stream<String> keys() {
        return FeatureKeys.EXPECTED.stream();
    }

    private static Stream<Arguments> requirements() {
        return FeatureDependencies.requirements().stream()
            .map(requirement -> Arguments.of(requirement.dependent(), requirement.anyOf()));
    }

    private static StandardEnvironment withVariable(String name, String value) {
        StandardEnvironment environment = TestFeatures.environment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(name, value)));
        return environment;
    }

    /** The shipped file without one key, or without every element of it when it is a list or a map. */
    private static StandardEnvironment without(String key) {
        MutablePropertySources sources = TestFeatures.environment().getPropertySources();
        Map<String, Object> remaining = new LinkedHashMap<>();
        for (PropertySource<?> source : sources) {
            EnumerablePropertySource<?> file = (EnumerablePropertySource<?>) source;
            for (String name : file.getPropertyNames()) {
                if (!key.equals(FeatureKeys.owner(name))) {
                    remaining.put(name, file.getProperty(name));
                }
            }
        }
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("features without " + key, remaining));
        return environment;
    }
}
