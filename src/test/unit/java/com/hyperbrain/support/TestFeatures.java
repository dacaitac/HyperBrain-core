package com.hyperbrain.support;

import com.hyperbrain.shared.features.Feature;
import com.hyperbrain.shared.features.FeatureFlags;
import com.hyperbrain.shared.features.FeaturesProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** The real {@code features.yml}, with the changes a test needs on top. */
public final class TestFeatures {

    /** Every feature on, for tests of behavior that is not about the switches. */
    public static final FeatureFlags ALL_ON = feature -> true;

    private TestFeatures() {
    }

    /** The configuration exactly as shipped. */
    public static FeaturesProperties shipped() {
        return with();
    }

    /** The shipped values with every feature on. */
    public static FeaturesProperties allOn(String... settings) {
        String[] enabled = Arrays.stream(Feature.values())
            .map(feature -> feature.path() + ".enabled=true")
            .toArray(String[]::new);
        String[] all = Arrays.copyOf(enabled, enabled.length + settings.length);
        System.arraycopy(settings, 0, all, enabled.length, settings.length);
        return with(all);
    }

    /**
     * The shipped configuration with some settings replaced. Dependencies between features are not checked.
     *
     * @param settings {@code path=value} pairs, relative to {@code app.features}
     */
    public static FeaturesProperties with(String... settings) {
        return Binder.get(environment(settings))
            .bind(FeaturesProperties.PREFIX, FeaturesProperties.class).get();
    }

    /** The environment of {@link #with}: only {@code features.yml} and the replaced settings. */
    public static StandardEnvironment environment(String... settings) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().forEach(source ->
            environment.getPropertySources().remove(source.getName()));
        Map<String, Object> replaced = new LinkedHashMap<>();
        for (String setting : settings) {
            String[] pair = setting.split("=", 2);
            replaced.put(FeaturesProperties.PREFIX + "." + pair[0], pair[1]);
        }
        environment.getPropertySources().addLast(new MapPropertySource("replaced settings", replaced));
        try {
            new YamlPropertySourceLoader().load("features.yml", new ClassPathResource("features.yml"))
                .forEach(environment.getPropertySources()::addLast);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return environment;
    }
}
