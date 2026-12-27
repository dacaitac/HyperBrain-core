package com.hyperbrain.core.application.rule;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.hyperbrain.core.application.OverdueSweepService;
import com.hyperbrain.core.domain.port.out.ExecutableStateRepository;
import com.hyperbrain.core.domain.model.SubtaskCounts;
import com.hyperbrain.shared.features.FeatureFlags;
import com.hyperbrain.shared.messaging.ExternalSystem;
import com.hyperbrain.shared.outbox.OutboxRepository;
import com.hyperbrain.sync.domain.model.ExecutableSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import static com.hyperbrain.sync.support.ExecutableSnapshotBuilder.snapshot;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

@DisplayName("Domain rules: the same change with the rule on and off")
class RuleSwitchTest {

    private static final UUID OTHER_ROW = UUID.fromString("99999999-9999-9999-9999-999999999999");
    private static final OffsetDateTime START = OffsetDateTime.of(2026, 12, 10, 14, 0, 0, 0, ZoneOffset.UTC);

    /** What the rules act through; a rule that is off must not touch any of it. */
    private record Collaborators(ExecutableStateRepository state, OutboxRepository outbox,
                                 OverdueSweepService sweep) {

        boolean untouched() {
            return Stream.of(state, outbox, sweep)
                .allMatch(mock -> mockingDetails(mock).getInvocations().isEmpty());
        }
    }

    private Collaborators collaborators;

    @BeforeEach
    void setUp() {
        collaborators = new Collaborators(mock(ExecutableStateRepository.class),
            mock(OutboxRepository.class), mock(OverdueSweepService.class));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rules")
    @DisplayName("off: the change goes through untouched and nothing is read or written")
    void a_rule_that_is_off_does_nothing(String name, BiFunction<Collaborators, FeatureFlags, SwitchableRule> rule,
                                         ExecutableSnapshot previous, ExecutableSnapshot merged) {
        SwitchableRule[] built = new SwitchableRule[1];
        // Everything else is on: only its own switch may stop it.
        built[0] = rule.apply(collaborators, feature -> feature != built[0].feature());

        ExecutableSnapshot result = built[0].apply(previous, merged, ExternalSystem.NOTION);

        assertThat(result).isSameAs(merged);
        assertThat(collaborators.untouched()).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rules")
    @DisplayName("on: the same change makes the rule act")
    void a_rule_that_is_on_acts(String name, BiFunction<Collaborators, FeatureFlags, SwitchableRule> rule,
                                ExecutableSnapshot previous, ExecutableSnapshot merged) {
        SwitchableRule[] built = new SwitchableRule[1];
        built[0] = rule.apply(collaborators, feature -> feature == built[0].feature());
        if (name.equals("progress-recalculation")) {
            when(collaborators.state().countUserSubtasks(any(), any())).thenReturn(new SubtaskCounts(1, 0));
        }

        ExecutableSnapshot result = built[0].apply(previous, merged, ExternalSystem.NOTION);

        assertThat(result != merged || !collaborators.untouched()).isTrue();
    }

    private static Stream<Arguments> rules() {
        ExecutableSnapshot open = snapshot().build();
        ExecutableSnapshot done = snapshot().status("DONE").build();
        return Stream.of(
            rule("end-time-invariant", (c, f) -> new EndTimeInvariantRule(f),
                open, snapshot().startTime(START).endTime(START.plusHours(1)).build()),
            rule("completion-reactivation", (c, f) -> new CompletionReactivationRule(f), done, open),
            rule("completion-outcome", (c, f) -> new CompletionOutcomeRule(c.state(), f), open, done),
            rule("progress-recalculation",
                (c, f) -> new ProgressRecalculationRule(c.state(), c.outbox(),
                    new ObjectMapper().registerModule(new JavaTimeModule()), f),
                snapshot().parentId(OTHER_ROW).build(), snapshot().parentId(OTHER_ROW).status("DONE").build()),
            rule("recurrence-clone", (c, f) -> new RecurrenceCloneRule(c.state(), c.outbox(), f),
                snapshot().frequency(1.0).build(), snapshot().frequency(1.0).status("DONE").build()),
            rule("containment (authority)", (c, f) -> new ContainmentAuthorityRule(c.state(), f),
                open, snapshot().containerBlockId(OTHER_ROW).build()),
            rule("containment (eligibility)", (c, f) -> new ContainmentEligibilityRule(f),
                open, snapshot().type("ACTIVITY").containerBlockId(OTHER_ROW).build()),
            rule("containment (copy)", (c, f) -> new ContainmentCopyRule(c.state(), c.outbox(), f),
                open, snapshot().startTime(START).build()),
            rule("block-closure-release", (c, f) -> new BlockClosureReleaseRule(c.sweep(), c.state(), f),
                snapshot().type("TIME_BLOCK").build(), snapshot().type("TIME_BLOCK").status("DONE").build()));
    }

    private static Arguments rule(String name, BiFunction<Collaborators, FeatureFlags, SwitchableRule> rule,
                                  ExecutableSnapshot previous, ExecutableSnapshot merged) {
        return arguments(name, rule, previous, merged);
    }
}
