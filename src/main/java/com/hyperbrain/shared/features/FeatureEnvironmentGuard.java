package com.hyperbrain.shared.features;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.CommandLinePropertySource;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Stops the startup when the feature configuration is not exactly what {@code features.yml} promises,
 * before any bean exists and therefore before anything can touch a queue or a row. It rejects:
 *
 * <ul>
 *   <li>switches from before {@code features.yml} existed: ignoring them would leave a deployment
 *       believing it turned something on or off;</li>
 *   <li>feature values that come from outside the configuration files;</li>
 *   <li>missing keys, and unknown ones (a typo would otherwise silently keep the default);</li>
 *   <li>values that do not bind, and features that need another one that is off.</li>
 * </ul>
 */
public class FeatureEnvironmentGuard implements EnvironmentPostProcessor, Ordered {

    /** Property prefixes that held feature configuration; matched in any spelling, env vars included. */
    static final List<String> LEGACY_PROPERTIES = List.of(
        "app.core.overdue-sweep",
        "app.cognitive",
        "app.sync.consumer",
        "app.sync.results-consumer",
        "app.sync.apple",
        "app.sync.notion.enabled",
        "app.sync.notion.writes-enabled",
        "app.user-commands",
        "app.outbox",
        "app.timeblock",
        "app.telemetry",
        "app.prioritizer",
        "app.planner");

    /** Environment variables the old configuration read through a placeholder. */
    static final List<String> LEGACY_VARIABLES = List.of(
        "SYNC_RESULTS_CONSUMER_ENABLED",
        "SYNC_APPLE_ECHO_WINDOW",
        "USER_COMMANDS_CONSUMER_ENABLED",
        "NOTION_SYNC_ENABLED",
        "NOTION_TIMEBLOCKS_INBOUND_ENABLED");

    private static final String LEGACY_PROFILE = "freeze";

    private static final Set<String> EXTERNAL_SOURCES = Set.of(
        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
        StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME,
        CommandLinePropertySource.COMMAND_LINE_PROPERTY_SOURCE_NAME,
        "spring.application.json");

    /** Last, once the configuration files have been loaded. */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        verify(environment);
    }

    static void verify(ConfigurableEnvironment environment) {
        List<String> problems = new ArrayList<>(sourceProblems(environment));
        problems.addAll(keyProblems(environment));
        if (problems.isEmpty()) {
            problems.addAll(valueProblems(environment));
        }
        if (!problems.isEmpty()) {
            throw new FeatureConfigurationException(problems);
        }
    }

    private static List<String> sourceProblems(ConfigurableEnvironment environment) {
        Set<String> problems = new TreeSet<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            for (String name : namesIn(source)) {
                if (isLegacy(name)) {
                    problems.add(name + " is no longer read: remove it and set the feature in features.yml");
                } else if (EXTERNAL_SOURCES.contains(source.getName())
                    && canonical(name).startsWith(canonical(FeaturesProperties.PREFIX))) {
                    problems.add(name + " comes from " + source.getName()
                        + ": features are configured only in features.yml or /config/features.yml");
                }
            }
        }
        if (Arrays.asList(environment.getActiveProfiles()).contains(LEGACY_PROFILE)) {
            problems.add("the '" + LEGACY_PROFILE + "' profile no longer exists: disable the features in features.yml");
        }
        return new ArrayList<>(problems);
    }

    private static List<String> keyProblems(ConfigurableEnvironment environment) {
        Set<String> missing = new TreeSet<>(FeatureKeys.EXPECTED);
        Set<String> problems = new TreeSet<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            for (String name : namesIn(source)) {
                if (EXTERNAL_SOURCES.contains(source.getName())
                    || !name.startsWith(FeaturesProperties.PREFIX + ".")) {
                    continue;
                }
                String key = FeatureKeys.owner(name);
                if (key == null) {
                    problems.add(name + " is not a known feature setting");
                } else {
                    missing.remove(key);
                }
            }
        }
        missing.forEach(key -> problems.add(key + " is missing"));
        return new ArrayList<>(problems);
    }

    private static List<String> valueProblems(ConfigurableEnvironment environment) {
        FeaturesProperties features;
        try {
            features = Binder.get(environment)
                .bind(FeaturesProperties.PREFIX, FeaturesProperties.class).get();
        } catch (BindException ex) {
            return List.of(rootMessage(ex));
        }
        List<String> problems = new ArrayList<>(FeatureDependencies.violations(features));
        FeaturesProperties.AppleScope scope = features.sync().appleScope();
        FeaturesProperties.AppleOutbound outbound = features.sync().appleOutbound();
        if (outbound.enabled() && !scope.allowsReminderList(outbound.defaultReminderList())) {
            problems.add(outOfScope("sync.apple-outbound.default-reminder-list", outbound.defaultReminderList()));
        }
        FeaturesProperties.EmptyAgendaNotice notice = features.planner().emptyAgendaNotice();
        if (notice.enabled() && !scope.allowsReminderList(notice.reminderList())) {
            problems.add(outOfScope("planner.empty-agenda-notice.reminder-list", notice.reminderList()));
        }
        return problems;
    }

    private static String outOfScope(String key, String list) {
        return key + " is \"" + list + "\", which is not in sync.apple-scope.reminder-lists";
    }

    private static boolean isLegacy(String name) {
        String canonical = canonical(name);
        return LEGACY_VARIABLES.contains(name)
            || LEGACY_PROPERTIES.stream().map(FeatureEnvironmentGuard::canonical).anyMatch(canonical::startsWith);
    }

    /** One spelling for {@code app.core.overdue-sweep}, {@code APP_CORE_OVERDUE_SWEEP} and the like. */
    private static String canonical(String name) {
        return name.replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);
    }

    private static String[] namesIn(PropertySource<?> source) {
        return source instanceof EnumerablePropertySource<?> enumerable
            ? enumerable.getPropertyNames()
            : new String[0];
    }

    private static String rootMessage(BindException ex) {
        Throwable root = ex;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return ex.getName() + " has an invalid value: " + root.getMessage();
    }
}
