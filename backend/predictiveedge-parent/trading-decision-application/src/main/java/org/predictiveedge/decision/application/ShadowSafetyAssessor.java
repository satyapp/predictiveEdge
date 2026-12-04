package org.predictiveedge.decision.application;

import java.time.Instant;
import org.predictiveedge.decision.domain.ShadowScope;
import org.predictiveedge.decision.domain.ShadowTradeProposal;

/** Persists the execution, risk and portfolio facts for one trade proposal at the evaluation cutoff. */
@FunctionalInterface
public interface ShadowSafetyAssessor {
    SafetyAssessmentResult assess(ShadowScope scope, ShadowTradeProposal proposal, Instant cutoff);
}
