package com.hyperbrain.sync.infrastructure;

import com.hyperbrain.shared.features.FeaturesProperties;
import com.hyperbrain.sync.domain.model.AppleRouting;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Translates the Apple configuration into the sync domain. */
@Configuration
public class AppleSyncConfig {

    @Bean
    AppleRouting appleRouting(FeaturesProperties features) {
        FeaturesProperties.AppleScope scope = features.sync().appleScope();
        FeaturesProperties.AppleOutbound outbound = features.sync().appleOutbound();
        return new AppleRouting(
            scope.reminderLists(), scope.calendars(),
            outbound.defaultReminderList(), outbound.shoppingList(), outbound.calendarNames(),
            scope.calendarsWriteOnly());
    }
}
