package com.hyperbrain.planner.infrastructure;

import com.hyperbrain.planner.domain.model.HumanizationSettings;
import com.hyperbrain.planner.domain.model.MealWindow;
import com.hyperbrain.shared.features.FeaturesProperties;
import com.hyperbrain.support.TestFeatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalTime;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("PlannerConfig: the meal anchors and their plausible bands, as configured")
class PlannerConfigTest {

    private final PlannerConfig config = new PlannerConfig();

    @Test
    @DisplayName("the shipped floor is the calibration the domain sanctions")
    void shipped_floor_matches_the_domain_defaults() {
        assertThat(config.humanizationSettings(TestFeatures.shipped()))
            .usingRecursiveComparison()
            .isEqualTo(HumanizationSettings.DEFAULT);
    }

    @Test
    @DisplayName("a configured meal is carried through with its band")
    void configured_meal_reaches_the_domain() {
        FeaturesProperties features = TestFeatures.with(meal(0, "breakfast", "07:00", "07:30", "05:30", "10:00"));

        assertThat(config.humanizationSettings(features).mealWindows())
            .containsExactly(new MealWindow("breakfast", LocalTime.of(7, 0), LocalTime.of(7, 30),
                LocalTime.of(5, 30), LocalTime.of(10, 0)));
    }

    @Test
    @DisplayName("the configured order is kept: it decides which meal widens a band that holds two")
    void configured_order_is_kept() {
        FeaturesProperties features = TestFeatures.with(concat(
            meal(0, "dinner", "19:00", "20:00", "18:00", "21:30"),
            meal(1, "breakfast", "07:00", "07:30", "05:30", "10:00")));

        assertThat(config.humanizationSettings(features).mealWindows())
            .extracting(MealWindow::label)
            .containsExactly("dinner", "breakfast");
    }

    @Test
    @DisplayName("an empty list of meals means no meals, not the default ones")
    void no_meals_means_no_meals() {
        assertThat(config.humanizationSettings(TestFeatures.with("planner.floor.meals=")).mealWindows())
            .isEmpty();
    }

    @Test
    @DisplayName("a band that does not enclose its own meal fails while the settings are mapped")
    void impossible_band_fails() {
        FeaturesProperties features = TestFeatures.with(meal(0, "lunch", "12:30", "13:30", "13:00", "14:30"));

        assertThatThrownBy(() -> config.humanizationSettings(features))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("plausible band must enclose the meal window");
    }

    @Test
    @DisplayName("a meal without one of its hours does not bind")
    void incomplete_meal_does_not_bind() {
        assertThatThrownBy(() -> TestFeatures.with("planner.floor.meals[0].label=lunch"))
            .rootCause()
            .hasMessageContaining("start is missing for lunch");
    }

    private static String[] meal(int index, String label, String start, String end,
                                 String bandStart, String bandEnd) {
        String meal = "planner.floor.meals[" + index + "].";
        return new String[] {
            meal + "label=" + label, meal + "start=" + start, meal + "end=" + end,
            meal + "band-start=" + bandStart, meal + "band-end=" + bandEnd};
    }

    private static String[] concat(String[] first, String[] second) {
        return Stream.of(first, second).flatMap(Arrays::stream).toArray(String[]::new);
    }
}
