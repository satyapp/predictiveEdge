package org.predictiveedge.decision.infrastructure;

import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import org.predictiveedge.decision.application.AiRecommendationGateway;
import org.predictiveedge.decision.application.FinalDecisionIntelligence;
import org.predictiveedge.decision.application.GovernedFinalDecisionIntelligence;
import org.predictiveedge.decision.application.ShadowDecisionCaseStore;
import org.predictiveedge.decision.application.ShadowDecisionInputQuery;
import org.predictiveedge.decision.application.ShadowDecisionService;
import org.predictiveedge.decision.application.ShadowOutcomeService;
import org.predictiveedge.decision.application.ShadowOutcomeStore;
import org.predictiveedge.decision.application.ShadowRecommendationValidator;
import org.predictiveedge.decision.application.ProposalSafetyAssessor;
import org.predictiveedge.decision.application.SafetySnapshotProducer;
import org.predictiveedge.decision.application.ShadowSafetyAssessor;
import org.predictiveedge.broker.domain.Instrument;
import org.predictiveedge.decision.domain.InstrumentRef;
import org.predictiveedge.decision.domain.RecommendationOutcomeResolver;
import org.predictiveedge.decision.domain.ShadowScope;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Activates the shadow runtime only after an AI gateway is deliberately supplied. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ShadowDecisionProperties.class)
@ConditionalOnProperty(prefix = "predictiveedge.shadow-decision", name = "enabled", havingValue = "true")
@ConditionalOnBean(AiRecommendationGateway.class)
public class ShadowDecisionRuntimeConfiguration {
    @Bean
    ShadowScope shadowScope(ShadowDecisionProperties properties) {
        return new ShadowScope(Objects.requireNonNull(properties.getUserId(), "Shadow user id is required"),
                new InstrumentRef(required(properties.getVenue(), "Shadow venue"),
                        required(properties.getInstrumentId(), "Shadow instrument id")));
    }

    @Bean
    ShadowRecommendationValidator shadowRecommendationValidator(ShadowDecisionProperties properties) {
        return new ShadowRecommendationValidator(Objects.requireNonNull(
                properties.getMinimumDirectionalProbability(), "Minimum probability is required"));
    }

    @Bean
    FinalDecisionIntelligence finalDecisionIntelligence(
            ShadowRecommendationValidator validator,
            @org.springframework.beans.factory.annotation.Value(
                    "${predictiveedge.shadow-decision.first-level-provider:ollama}") String provider) {
        return new GovernedFinalDecisionIntelligence(validator, provider);
    }

    @Bean
    ShadowDecisionService shadowDecisionService(ShadowScope scope, ShadowDecisionInputQuery inputQuery,
            AiRecommendationGateway aiGateway, FinalDecisionIntelligence finalIntelligence,
            ShadowDecisionCaseStore caseStore, ShadowDecisionProperties properties,
            ObjectProvider<SafetySnapshotProducer> safety) {
        return new ShadowDecisionService(scope, inputQuery, aiGateway, finalIntelligence, caseStore,
                Clock.systemUTC(), () -> UUID.randomUUID().toString(),
                safetyAssessor(properties, safety.getIfAvailable()));
    }

    /** Null unless the safety producer and the shadow broker account and market symbol are all configured. */
    static ShadowSafetyAssessor safetyAssessor(ShadowDecisionProperties properties, SafetySnapshotProducer producer) {
        if (producer == null || properties.getBrokerAccountId() == null || properties.getBrokerAccountId().isBlank()
                || properties.getMarketSymbol() == null || properties.getMarketSymbol().isBlank()) {
            return null;
        }
        return new ProposalSafetyAssessor(producer, properties.getBrokerAccountId(),
                new Instrument(properties.getVenue(), properties.getMarketSymbol()));
    }

    @Bean
    ShadowOutcomeService shadowOutcomeService(ShadowOutcomeStore outcomeStore) {
        return new ShadowOutcomeService(new RecommendationOutcomeResolver(), outcomeStore);
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        return value.trim();
    }
}
