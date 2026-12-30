package com.hyperbrain.arch;

import com.hyperbrain.core.application.rule.DomainRule;
import com.hyperbrain.core.application.rule.SwitchableRule;
import com.hyperbrain.shared.features.ConditionalOnAnyFeature;
import com.hyperbrain.shared.features.Feature;
import com.hyperbrain.shared.messaging.IEventPropagator;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.awspring.cloud.sqs.annotation.SqsListener;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.hyperbrain.shared.features.Feature.ADHERENCE_ROLLUP;
import static com.hyperbrain.shared.features.Feature.APPLE_INBOUND;
import static com.hyperbrain.shared.features.Feature.APPLE_OUTBOUND;
import static com.hyperbrain.shared.features.Feature.ASYNC_MATERIALIZATION;
import static com.hyperbrain.shared.features.Feature.COACH_VOICE;
import static com.hyperbrain.shared.features.Feature.DEVICE_SLEEP;
import static com.hyperbrain.shared.features.Feature.EMPTY_AGENDA_NOTICE;
import static com.hyperbrain.shared.features.Feature.LLM_PROPOSAL;
import static com.hyperbrain.shared.features.Feature.MANUAL_SLEEP_SCORE;
import static com.hyperbrain.shared.features.Feature.MORNING_DISPATCH;
import static com.hyperbrain.shared.features.Feature.APPLE_LINK_TOOL;
import static com.hyperbrain.shared.features.Feature.FINANCE_NOTION_SYNC;
import static com.hyperbrain.shared.features.Feature.NOTION_BACKFILL_ENDPOINT;
import static com.hyperbrain.shared.features.Feature.NOTION_FINGERPRINT_TOOL;
import static com.hyperbrain.shared.features.Feature.NOTION_INBOUND;
import static com.hyperbrain.shared.features.Feature.NOTION_OUTBOUND;
import static com.hyperbrain.shared.features.Feature.OUTBOX_PURGE;
import static com.hyperbrain.shared.features.Feature.OUTBOX_RELAY;
import static com.hyperbrain.shared.features.Feature.OVERDUE_SWEEP;
import static com.hyperbrain.shared.features.Feature.PRIORITY_HOURLY_TICK;
import static com.hyperbrain.shared.features.Feature.REPLAN;
import static com.hyperbrain.shared.features.Feature.TELEMETRY_INGESTION;
import static com.hyperbrain.shared.features.Feature.TELEMETRY_RETENTION;
import static com.hyperbrain.shared.features.Feature.TIME_BLOCK_EXPIRY;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Whatever starts work on its own — a schedule, a queue, an HTTP call, a domain rule or an outbound
 * propagation — must belong to a feature that can be switched off, and actually obey that switch.
 */
@DisplayName("Every entry point of the core belongs to a feature")
class FeatureCoverageTest {

    /** Entry points without a switch, each with the reason why it must always run. None so far. */
    private static final Map<String, String> ALWAYS_ON = Map.of();

    /** Which features register each conditional class; any of them is enough. */
    private static final Map<String, Set<Feature>> SWITCHED_BEANS = Map.ofEntries(
        Map.entry("OutboxScheduler", Set.of(OUTBOX_RELAY)),
        Map.entry("OutboxListenConnection", Set.of(OUTBOX_RELAY)),
        Map.entry("OutboxPurgeScheduler", Set.of(OUTBOX_PURGE)),
        Map.entry("SqsConsumer", Set.of(NOTION_INBOUND, APPLE_INBOUND)),
        Map.entry("ReminderEventHandler", Set.of(APPLE_INBOUND)),
        Map.entry("ReminderListEventHandler", Set.of(APPLE_INBOUND)),
        Map.entry("CalendarEventHandler", Set.of(APPLE_INBOUND)),
        Map.entry("CalendarEntityHandler", Set.of(APPLE_INBOUND)),
        Map.entry("AppleEventPropagator", Set.of(APPLE_OUTBOUND)),
        Map.entry("WriteCommandResultConsumer", Set.of(APPLE_OUTBOUND)),
        Map.entry("NotionRestClient", Set.of(NOTION_INBOUND, NOTION_OUTBOUND)),
        Map.entry("NotionWebhookPageResolver", Set.of(NOTION_INBOUND)),
        Map.entry("NotionTaskEventHandler", Set.of(NOTION_INBOUND)),
        Map.entry("NotionTaskSyncService", Set.of(NOTION_INBOUND)),
        Map.entry("NotionCycleEventHandler", Set.of(NOTION_INBOUND)),
        Map.entry("NotionCycleSyncService", Set.of(NOTION_INBOUND)),
        Map.entry("NotionEventPropagator", Set.of(NOTION_OUTBOUND)),
        Map.entry("NotionHumanEditGuard", Set.of(NOTION_OUTBOUND)),
        Map.entry("NotionBackfillService", Set.of(NOTION_BACKFILL_ENDPOINT)),
        Map.entry("NotionBackfillController", Set.of(NOTION_BACKFILL_ENDPOINT)),
        Map.entry("NotionFingerprintService", Set.of(NOTION_FINGERPRINT_TOOL)),
        Map.entry("NotionFingerprintController", Set.of(NOTION_FINGERPRINT_TOOL)),
        Map.entry("AppleLinkService", Set.of(APPLE_LINK_TOOL)),
        Map.entry("AppleLinkController", Set.of(APPLE_LINK_TOOL)),
        Map.entry("FinanceSyncService", Set.of(FINANCE_NOTION_SYNC)),
        Map.entry("FinanceSyncScheduler", Set.of(FINANCE_NOTION_SYNC)),
        Map.entry("TimeBlockExpiryScheduler", Set.of(TIME_BLOCK_EXPIRY)),
        Map.entry("OverdueSweepScheduler", Set.of(OVERDUE_SWEEP)),
        Map.entry("PriorityTickScheduler", Set.of(PRIORITY_HOURLY_TICK)),
        Map.entry("MorningAgendaScheduler", Set.of(MORNING_DISPATCH)),
        Map.entry("AgendaJobConsumer", Set.of(ASYNC_MATERIALIZATION)),
        Map.entry("EmptyAgendaPropagator", Set.of(EMPTY_AGENDA_NOTICE)),
        Map.entry("DailyAdherenceRollupScheduler", Set.of(ADHERENCE_ROLLUP)),
        Map.entry("UserCommandConsumer", Set.of(REPLAN, DEVICE_SLEEP, MANUAL_SLEEP_SCORE)),
        Map.entry("TelemetryConsumer", Set.of(TELEMETRY_INGESTION)),
        Map.entry("TelemetryRetentionScheduler", Set.of(TELEMETRY_RETENTION)),
        Map.entry("CognitiveLlmAutoConfiguration", Set.of(LLM_PROPOSAL, COACH_VOICE)));

    private static final JavaClasses CORE = new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .importPackages("com.hyperbrain");

    @Test
    @DisplayName("no schedule, listener, rule, propagator or controller lacks a switch")
    void entry_points_have_a_switch() {
        Set<String> withoutSwitch = CORE.stream()
            .filter(FeatureCoverageTest::isEntryPoint)
            .filter(type -> !type.isAssignableTo(SwitchableRule.class))
            .map(JavaClass::getSimpleName)
            .filter(name -> !SWITCHED_BEANS.containsKey(name) && !ALWAYS_ON.containsKey(name))
            .collect(Collectors.toSet());

        assertThat(withoutSwitch)
            .as("give it a feature in features.yml and list it here, or justify it in ALWAYS_ON")
            .isEmpty();
    }

    @Test
    @DisplayName("the table above covers every class with a feature condition")
    void the_table_is_complete() {
        assertThat(conditionalClasses().map(Class::getSimpleName))
            .containsExactlyInAnyOrderElementsOf(SWITCHED_BEANS.keySet());
    }

    @ParameterizedTest(name = "{0} with only {1} on")
    @MethodSource("beansByFeature")
    @DisplayName("a class is registered while one of its features is on")
    void registered_when_its_feature_is_on(Class<?> type, Feature feature) {
        assertThat(isRegistered(type, feature.property() + "=true")).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conditionalClasses")
    @DisplayName("a class is not registered while its features are off, whatever else is on")
    void absent_when_its_features_are_off(Class<?> type) {
        Set<Feature> own = SWITCHED_BEANS.get(type.getSimpleName());
        String[] others = Arrays.stream(Feature.values())
            .map(feature -> feature.property() + "=" + !own.contains(feature))
            .toArray(String[]::new);

        assertThat(isRegistered(type, others)).isFalse();
        // Nor when nothing is said about them.
        assertThat(isRegistered(type)).isFalse();
    }

    private static Stream<Arguments> beansByFeature() {
        return conditionalClasses().flatMap(type -> SWITCHED_BEANS.get(type.getSimpleName()).stream()
            .map(feature -> Arguments.of(type, feature)));
    }

    private static Stream<Class<?>> conditionalClasses() {
        return CORE.stream().filter(FeatureCoverageTest::hasFeatureCondition).map(JavaClass::reflect);
    }

    private static boolean hasFeatureCondition(JavaClass type) {
        return type.isAnnotatedWith(ConditionalOnAnyFeature.class)
            || type.tryGetAnnotationOfType(ConditionalOnProperty.class)
                .filter(condition -> Arrays.stream(condition.name())
                    .anyMatch(name -> name.startsWith("app.features.")))
                .isPresent();
    }

    private static boolean isEntryPoint(JavaClass type) {
        if (type.isInterface() || type.getModifiers().contains(JavaModifier.ABSTRACT)) {
            return false;
        }
        return type.isAnnotatedWith(RestController.class)
            || type.isAssignableTo(DomainRule.class)
            || type.isAssignableTo(IEventPropagator.class)
            || type.getMethods().stream().anyMatch(method ->
                method.isAnnotatedWith(Scheduled.class) || method.isAnnotatedWith(SqsListener.class));
    }

    /** Evaluates the conditions of the class without starting a context, which would need its collaborators. */
    private static boolean isRegistered(Class<?> type, String... properties) {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            TestPropertyValues.of("app.features.sync.outbox-relay.listen-enabled=true").and(properties)
                .applyTo(context);
            context.register(type);
            return Arrays.stream(context.getBeanDefinitionNames())
                .anyMatch(name -> type.getName().equals(context.getBeanDefinition(name).getBeanClassName()));
        }
    }
}
