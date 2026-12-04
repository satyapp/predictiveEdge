package org.predictiveedge.decision.infrastructure;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.predictiveedge.chart.application.ChartSnapshotQueryPort;
import org.predictiveedge.chart.domain.ChartReadiness;
import org.predictiveedge.chart.domain.ChartSnapshot;
import org.predictiveedge.decision.application.DecisionResourceQuery;
import org.predictiveedge.decision.domain.AssessmentReadiness;
import org.predictiveedge.decision.domain.DecisionResource;
import org.predictiveedge.decision.domain.DecisionResourceType;
import org.predictiveedge.decision.domain.GateDisposition;
import org.predictiveedge.decision.domain.ShadowScope;

/**
 * Publishes the governed strategies approved for the configured equity and whether the current chart regime
 * permits a setup. Approval is configuration-sourced until strategy governance has a persistent store. With no
 * unexpired approval, or no ready chart to judge compatibility, the resource is unavailable and vetoed.
 */
public final class StrategyDecisionResourceQuery implements DecisionResourceQuery {
    private static final String VENUE = "NSE";

    private final ChartSnapshotQueryPort charts;
    private final List<StrategyApproval> approvals;
    private final ExactAiPayloadPublisher payloads;

    public StrategyDecisionResourceQuery(ChartSnapshotQueryPort charts, List<StrategyApproval> approvals,
            ExactAiPayloadPublisher payloads) {
        this.charts = Objects.requireNonNull(charts, "Chart snapshot query is required");
        this.approvals = List.copyOf(Objects.requireNonNull(approvals, "Strategy approvals are required"));
        this.payloads = Objects.requireNonNull(payloads, "AI payload publisher is required");
    }

    @Override
    public DecisionResourceType type() {
        return DecisionResourceType.STRATEGY;
    }

    @Override
    public DecisionResource findLatest(ShadowScope scope, Instant cutoff) {
        Objects.requireNonNull(scope, "Shadow scope is required");
        Objects.requireNonNull(cutoff, "Evidence cutoff is required");
        List<StrategyApproval> active = approvals.stream()
                .filter(approval -> approval.approvedUntil().isAfter(cutoff))
                .sorted(Comparator.comparing(StrategyApproval::strategyId))
                .toList();
        if (active.isEmpty() || !VENUE.equals(scope.instrument().venue())) return unavailable(scope, cutoff);
        Optional<ChartSnapshot> chart = charts.findLatest(scope.userId(), scope.instrument().venue(),
                scope.instrument().instrumentId(), cutoff);
        if (chart.isEmpty() || chart.get().readiness() != ChartReadiness.READY) return unavailable(scope, cutoff);
        return publish(scope, cutoff, active, chart.get());
    }

    private DecisionResource publish(ShadowScope scope, Instant cutoff, List<StrategyApproval> active,
            ChartSnapshot chart) {
        Instant validUntil = chart.validUntil();
        for (StrategyApproval approval : active) {
            if (approval.approvedUntil().isBefore(validUntil)) validUntil = approval.approvedUntil();
        }
        StrategyApplicability applicability = new StrategyApplicability(scope.instrument().venue(),
                scope.instrument().instrumentId(), chart.snapshotId(), chart.trigger().name(),
                chart.regimePermitsSetup(), active);
        String hash = EvidenceHashing.sha256(canonical(scope, applicability));
        AssessmentReadiness readiness = cutoff.isBefore(validUntil) ? AssessmentReadiness.READY : AssessmentReadiness.STALE;
        GateDisposition gate = chart.regimePermitsSetup() ? GateDisposition.PASS : GateDisposition.VETO;
        DecisionResource resource = new DecisionResource("strategy:" + hash, DecisionResourceType.STRATEGY,
                scope.userId(), scope.instrument(), readiness, gate, chart.analysisCutoff(), chart.knowledgeCutoff(),
                chart.availableAt(), validUntil, "strategy-applicability:" + hash, hash);
        return payloads.publish(scope, type(), resource, applicability);
    }

    private DecisionResource unavailable(ShadowScope scope, Instant cutoff) {
        String reference = "unavailable:strategy-applicability:" + scope.instrument().venue() + ":"
                + scope.instrument().instrumentId() + ":" + cutoff;
        return new DecisionResource("strategy:unavailable:" + cutoff, DecisionResourceType.STRATEGY,
                scope.userId(), scope.instrument(), AssessmentReadiness.UNAVAILABLE, GateDisposition.VETO,
                cutoff, cutoff, cutoff, cutoff.plusNanos(1), reference, EvidenceHashing.sha256(reference));
    }

    private static String canonical(ShadowScope scope, StrategyApplicability applicability) {
        StringBuilder value = new StringBuilder("strategy|").append(scope.userId()).append('|')
                .append(applicability.venue()).append('|').append(applicability.instrumentId()).append('|')
                .append(applicability.chartSnapshotId()).append('|').append(applicability.chartTrigger()).append('|')
                .append(applicability.regimePermitsSetup());
        for (StrategyApproval approval : applicability.approvedStrategies()) {
            value.append('|').append(approval.strategyId()).append(':').append(approval.version()).append(':')
                    .append(approval.validationReference()).append(':').append(approval.approvedUntil());
        }
        return value.toString();
    }

    /** One governed strategy approved for use, with its historical validation reference and expiry. */
    public record StrategyApproval(String strategyId, String version, String validationReference, Instant approvedUntil) {
        public StrategyApproval {
            strategyId = required(strategyId, "Strategy id");
            version = required(version, "Strategy version");
            validationReference = required(validationReference, "Validation reference");
            Objects.requireNonNull(approvedUntil, "Approval expiry is required");
        }

        private static String required(String value, String name) {
            if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
            return value.trim();
        }
    }

    /** Exact payload published for the strategy resource. It contains facts and approvals, never a direction. */
    public record StrategyApplicability(String venue, String instrumentId, String chartSnapshotId,
            String chartTrigger, boolean regimePermitsSetup, List<StrategyApproval> approvedStrategies) {
    }
}
