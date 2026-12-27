package com.hyperbrain.shared.features;

import java.lang.reflect.RecordComponent;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * The property names {@link FeaturesProperties} expects, derived from the records themselves so the
 * list can never fall behind the code. A list or a map is a single key: its content is free.
 */
final class FeatureKeys {

    /** The full name of every key, e.g. {@code app.features.planner.replan.staleness-hours}. */
    static final Set<String> EXPECTED = collect(FeaturesProperties.class, FeaturesProperties.PREFIX);

    private FeatureKeys() {
    }

    /**
     * The expected key a property name belongs to: itself, or the list or map it is an element of.
     *
     * @return the key, or null when the name belongs to none
     */
    static String owner(String propertyName) {
        String name = propertyName.toLowerCase(Locale.ROOT);
        for (String key : EXPECTED) {
            if (name.equals(key) || name.startsWith(key + "[") || name.startsWith(key + ".")) {
                return key;
            }
        }
        return null;
    }

    private static Set<String> collect(Class<?> type, String prefix) {
        Set<String> keys = new LinkedHashSet<>();
        for (RecordComponent component : type.getRecordComponents()) {
            String key = prefix + "." + kebabCase(component.getName());
            if (component.getType().isRecord()) {
                keys.addAll(collect(component.getType(), key));
            } else {
                keys.add(key);
            }
        }
        return keys;
    }

    private static String kebabCase(String name) {
        return name.replaceAll("([A-Z])", "-$1").toLowerCase(Locale.ROOT);
    }
}
