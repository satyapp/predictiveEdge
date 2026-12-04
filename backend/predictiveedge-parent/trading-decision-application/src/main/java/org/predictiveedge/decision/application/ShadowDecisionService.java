package org.predictiveedge.decision.application;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import org.predictiveedge.decision.domain.AIRecommendation;
import org.predictiveedge.decision.domain.AITradingDecisionInputBundle;
import org.predictiveedge.decision.domain.AssessmentReadiness;
import org.predictiveedge.decision.domain.GateDisposition;
import org.predictiveedge.decision.domain.ShadowCaseStatus;
import org.predictiveedge.decision.domain.ShadowDecisionCase;
import org.predictiveedge.decision.domain.ShadowScope;
import org.predictiveedge.decision.domain.ShadowTradeProposal;
import org.predictiveedge.decision.domain.TraderIntent;

/**
 * Two-stage shadow orchestrator: first-level model proposal, then mandatory final intelligence.
 *
 * <p>When a trade proposal is supplied, the safety producers run for it before any AI call. A proposal whose
 * execution, risk or portfolio fact is not READY and PASS blocks the case with the reasons recorded, and the AI is
 * not called.</p>
 */
public final class ShadowDecisionService {
    private final ShadowScope configuredScope;
    private final ShadowDecisionInputQuery inputQuery;
    private final AiRecommendationGateway firstLevelGateway;
    private final FinalDecisionIntelligence finalIntelligence;
    private final ShadowDecisionCaseStore caseStore;
    private final Clock clock;
    private final Supplier<String> caseIds;
    private final ShadowSafetyAssessor safetyAssessor;

    public ShadowDecisionService(ShadowScope configuredScope, ShadowDecisionInputQuery inputQuery,
            AiRecommendationGateway firstLevelGateway, FinalDecisionIntelligence finalIntelligence,
            ShadowDecisionCaseStore caseStore, Clock clock, Supplier<String> caseIds) {
        this(configuredScope, inputQuery, firstLevelGateway, finalIntelligence, caseStore, clock, caseIds, null);
    }

    /** {@code safetyAssessor} may be {@code null}; evaluations then accept no trade proposal. */
    public ShadowDecisionService(ShadowScope configuredScope, ShadowDecisionInputQuery inputQuery,
            AiRecommendationGateway firstLevelGateway, FinalDecisionIntelligence finalIntelligence,
            ShadowDecisionCaseStore caseStore, Clock clock, Supplier<String> caseIds,
            ShadowSafetyAssessor safetyAssessor) {
        this.configuredScope = Objects.requireNonNull(configuredScope, "Configured shadow scope is required");
        this.inputQuery = Objects.requireNonNull(inputQuery, "Input query is required");
        this.firstLevelGateway = Objects.requireNonNull(firstLevelGateway, "First-level AI gateway is required");
        this.finalIntelligence = Objects.requireNonNull(finalIntelligence, "Final decision intelligence is required");
        this.caseStore = Objects.requireNonNull(caseStore, "Case store is required");
        this.clock = Objects.requireNonNull(clock, "Clock is required");
        this.caseIds = Objects.requireNonNull(caseIds, "Case id supplier is required");
        this.safetyAssessor = safetyAssessor;
    }

    public ShadowDecisionCase evaluate(TraderIntent traderIntent) {
        return evaluate(traderIntent, null);
    }

    public ShadowDecisionCase evaluate(TraderIntent traderIntent, ShadowTradeProposal proposal) {
        Objects.requireNonNull(traderIntent, "Trader intent is required");
        configuredScope.requireMatches(traderIntent.traderId(), traderIntent.instrument());
        Instant cutoff = clock.instant();
        if (!traderIntent.isActiveAt(cutoff)) throw new IllegalArgumentException("Trader intent is not active at cutoff");
        if (proposal != null) {
            if (!traderIntent.permittedActions().contains(proposal.direction())) {
                throw new IllegalArgumentException("Proposal direction is not permitted by the trader intent");
            }
            if (safetyAssessor == null) {
                throw new IllegalStateException("A trade proposal requires a configured safety assessor");
            }
        }
        AITradingDecisionInputBundle bundle = Objects.requireNonNull(
                inputQuery.assemble(configuredScope, traderIntent, cutoff), "Input query returned no bundle");
        if (!bundle.scope().equals(configuredScope) || !bundle.traderIntentId().equals(traderIntent.intentId())) {
            throw new IllegalArgumentException("Assembled bundle does not match configured scope and trader intent");
        }

        List<String> blocking = new ArrayList<>();
        if (!bundle.isReady()) blocking.add("INPUT_BUNDLE_NOT_READY");
        if (proposal != null) {
            blocking.addAll(safetyBlockingReasons(safetyAssessor.assess(configuredScope, proposal, cutoff)));
        }

        String caseId = required(caseIds.get(), "Case id");
        ShadowDecisionCase decisionCase;
        if (!blocking.isEmpty()) {
            decisionCase = new ShadowDecisionCase(caseId, bundle, null, ShadowCaseStatus.BLOCKED_INPUT,
                    List.copyOf(blocking), cutoff);
        } else {
            AIRecommendation recommendation = Objects.requireNonNull(
                    firstLevelGateway.recommend(bundle), "First-level AI gateway returned no proposal");
            RecommendationValidationResult validation = finalIntelligence.evaluate(bundle, recommendation);
            if (validation == null) throw new IllegalStateException("Final decision intelligence returned no result");
            decisionCase = new ShadowDecisionCase(caseId, bundle, recommendation,
                    validation.accepted() ? ShadowCaseStatus.RECORDED : ShadowCaseStatus.REJECTED_POLICY,
                    validation.reasons(), cutoff);
        }
        if (!caseStore.append(decisionCase)) throw new IllegalStateException("Shadow decision case already exists");
        return decisionCase;
    }

    /** Empty when every safety fact is READY and PASS; otherwise one stable reason per failing producer. */
    static List<String> safetyBlockingReasons(SafetyAssessmentResult result) {
        List<String> reasons = new ArrayList<>();
        if (!passed(result.execution().readiness(), result.execution().gateDisposition())) {
            reasons.add("SAFETY_EXECUTION_NOT_PASSED");
        }
        if (!passed(result.risk().readiness(), result.risk().gateDisposition())) {
            reasons.add("SAFETY_RISK_NOT_PASSED");
        }
        if (!passed(result.portfolio().readiness(), result.portfolio().gateDisposition())) {
            reasons.add("SAFETY_PORTFOLIO_NOT_PASSED");
        }
        return reasons;
    }

    private static boolean passed(AssessmentReadiness readiness, GateDisposition gate) {
        return readiness == AssessmentReadiness.READY && gate == GateDisposition.PASS;
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        return value.trim();
    }
}
