package com.hyperbrain.cognitive.infrastructure;

import com.hyperbrain.shared.features.FeaturesProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Translates the cognitive module's configuration into its own types. */
@Configuration
class CognitiveConfig {

    @Bean
    CommitteePromptProperties committeePromptProperties(FeaturesProperties features) {
        FeaturesProperties.Committee committee = features.cognitive().llmProposal().committee();
        return new CommitteePromptProperties(
            committee.intensity(),
            CommitteePromptProperties.SpecialContext.valueOf(committee.specialContext()));
    }
}
