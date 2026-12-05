package org.predictiveedge.decision.infrastructure;

import java.time.Instant;
import java.util.Objects;
import org.predictiveedge.decision.application.DecisionResourceQuery;
import org.predictiveedge.decision.domain.AssessmentReadiness;
import org.predictiveedge.decision.domain.DecisionResource;
import org.predictiveedge.decision.domain.DecisionResourceType;
import org.predictiveedge.decision.domain.GateDisposition;
import org.predictiveedge.decision.domain.ShadowScope;

/**
 * Explicit contributor for a mandatory resource whose producer is not built yet. It is never ready, so any batch
 * containing it is blocked from the AI call. The batch service still requires one contributor per type.
 */
public final class UnavailableDecisionResourceQuery implements DecisionResourceQuery {
    private final DecisionResourceType type;

    public UnavailableDecisionResourceQuery(DecisionResourceType type) {
        this.type = Objects.requireNonNull(type, "Resource type is required");
    }

    @Override
    public DecisionResourceType type() {
        return type;
    }

    @Override
    public DecisionResource findLatest(ShadowScope scope, Instant cutoff) {
        Objects.requireNonNull(scope, "Shadow scope is required");
        Objects.requireNonNull(cutoff, "Evidence cutoff is required");
        String reference = "unavailable:" + type.name().toLowerCase() + ":" + scope.instrument().venue() + ":"
                + scope.instrument().instrumentId() + ":" + cutoff;
        return new DecisionResource(type.name().toLowerCase() + ":unavailable:" + cutoff, type, scope.userId(),
                scope.instrument(), AssessmentReadiness.UNAVAILABLE, GateDisposition.VETO, cutoff, cutoff, cutoff,
                cutoff.plusNanos(1), reference, EvidenceHashing.sha256(reference));
    }
}
