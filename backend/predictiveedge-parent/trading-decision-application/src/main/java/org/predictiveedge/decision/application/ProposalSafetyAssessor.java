package org.predictiveedge.decision.application;

import java.time.Instant;
import java.util.Objects;
import org.predictiveedge.broker.domain.Instrument;
import org.predictiveedge.decision.domain.ShadowScope;
import org.predictiveedge.decision.domain.ShadowTradeProposal;

/** Binds the shadow scope and its broker account to {@link SafetySnapshotProducer}. */
public final class ProposalSafetyAssessor implements ShadowSafetyAssessor {
    private final SafetySnapshotProducer producer;
    private final String brokerAccountId;
    private final Instrument marketInstrument;

    public ProposalSafetyAssessor(SafetySnapshotProducer producer, String brokerAccountId,
            Instrument marketInstrument) {
        this.producer = Objects.requireNonNull(producer, "Safety snapshot producer is required");
        if (brokerAccountId == null || brokerAccountId.isBlank())
            throw new IllegalArgumentException("Broker account id is required");
        this.brokerAccountId = brokerAccountId.trim();
        this.marketInstrument = Objects.requireNonNull(marketInstrument, "Market instrument is required");
    }

    @Override
    public SafetyAssessmentResult assess(ShadowScope scope, ShadowTradeProposal proposal, Instant cutoff) {
        Objects.requireNonNull(scope, "Shadow scope is required");
        Objects.requireNonNull(proposal, "Trade proposal is required");
        Objects.requireNonNull(cutoff, "Evaluation cutoff is required");
        return producer.assess(new SafetyAssessmentRequest(scope.userId(), brokerAccountId, scope.instrument(),
                marketInstrument, proposal.direction(), proposal.quantity(), proposal.stopLossPrice(),
                cutoff, cutoff));
    }
}
