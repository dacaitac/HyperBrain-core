package com.hyperbrain.shared.features;

import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Arrays;

/**
 * Registers a bean that several features share while at least one of them is on. A bean that belongs to
 * a single feature uses {@code @ConditionalOnProperty} with that feature's property.
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Conditional(ConditionalOnAnyFeature.AnyFeatureEnabled.class)
public @interface ConditionalOnAnyFeature {

    Feature[] value();

    /** Matches when the property of any listed feature is true. */
    class AnyFeatureEnabled extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Feature[] features = metadata.getAnnotations().get(ConditionalOnAnyFeature.class)
                .getEnumArray("value", Feature.class);
            boolean anyEnabled = Arrays.stream(features).anyMatch(feature ->
                context.getEnvironment().getProperty(feature.property(), Boolean.class, false));
            String detail = (anyEnabled ? "an enabled" : "no enabled") + " feature among " + Arrays.toString(features);
            return new ConditionOutcome(anyEnabled, detail);
        }
    }
}
