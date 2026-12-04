package org.predictiveedge.decision.infrastructure;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.predictiveedge.chart.application.ChartSnapshotQueryPort;
import org.predictiveedge.decision.application.AiRecommendationGateway;
import org.predictiveedge.decision.application.DecisionResourceQuery;
import org.predictiveedge.decision.application.EvidenceManifestQuery;
import org.predictiveedge.decision.application.ExecutionContextQuery;
import org.predictiveedge.decision.application.ShadowEvidenceBatchService;
import org.predictiveedge.decision.application.ShadowEvidenceBatchStore;
import org.predictiveedge.decision.application.FinalDecisionIntelligence;
import org.predictiveedge.decision.application.GovernedFinalDecisionIntelligence;
import org.predictiveedge.decision.application.ShadowDecisionCaseStore;
import org.predictiveedge.decision.application.ShadowDecisionInputQuery;
import org.predictiveedge.decision.application.ShadowDecisionService;
import org.predictiveedge.decision.application.ShadowOutcomeService;
import org.predictiveedge.decision.application.ShadowOutcomeStore;
import org.predictiveedge.decision.application.ShadowRecommendationValidator;
import org.predictiveedge.decision.domain.InstrumentRef;
import org.predictiveedge.decision.domain.RecommendationOutcomeResolver;
import org.predictiveedge.decision.domain.ShadowScope;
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
            ShadowDecisionCaseStore caseStore) {
        return new ShadowDecisionService(scope, inputQuery, aiGateway, finalIntelligence, caseStore,
                Clock.systemUTC(), () -> UUID.randomUUID().toString());
    }

    @Bean
    ShadowOutcomeService shadowOutcomeService(ShadowOutcomeStore outcomeStore) {
        return new ShadowOutcomeService(new RecommendationOutcomeResolver(), outcomeStore);
    }

    @Bean
    StrategyDecisionResourceQuery strategyDecisionResourceQuery(ShadowDecisionProperties properties,
            ChartSnapshotQueryPort charts, ExactAiPayloadPublisher payloads) {
        List<StrategyDecisionResourceQuery.StrategyApproval> approvals = properties.getStrategies().stream()
                .map(approval -> new StrategyDecisionResourceQuery.StrategyApproval(approval.getStrategyId(),
                        approval.getVersion(), approval.getValidationReference(), approval.getApprovedUntil()))
                .toList();
        return new StrategyDecisionResourceQuery(charts, approvals, payloads);
    }

    @Bean
    @ConditionalOnProperty(prefix = "predictiveedge.shadow-decision.evidence-capture", name = "enabled", havingValue = "true")
    ShadowEvidenceBatchService shadowEvidenceBatchService(ShadowScope scope, List<DecisionResourceQuery> resourceQueries,
            EvidenceManifestQuery manifestQuery, ExecutionContextQuery executionContextQuery,
            ShadowEvidenceBatchStore batchStore) {
        return new ShadowEvidenceBatchService(scope, resourceQueries, manifestQuery, executionContextQuery, batchStore,
                Clock.systemUTC(), () -> UUID.randomUUID().toString());
    }

    @Bean
    @ConditionalOnProperty(prefix = "predictiveedge.shadow-decision.evidence-capture", name = "enabled", havingValue = "true")
    ShadowEvidenceBatchScheduler shadowEvidenceBatchScheduler(ShadowEvidenceBatchService captures) {
        return new ShadowEvidenceBatchScheduler(captures, Clock.systemUTC());
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        return value.trim();
    }
}
