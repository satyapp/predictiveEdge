package org.predictiveedge.decision.infrastructure;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.Objects;
import org.predictiveedge.decision.application.DecisionResourceQuery;
import org.predictiveedge.decision.application.ScannerCandidatePort;
import org.predictiveedge.decision.application.ScannerCandidatePort.CandidateEvidence;
import org.predictiveedge.decision.application.ScannerCandidatePort.Membership;
import org.predictiveedge.decision.domain.AssessmentReadiness;
import org.predictiveedge.decision.domain.DecisionResource;
import org.predictiveedge.decision.domain.DecisionResourceType;
import org.predictiveedge.decision.domain.GateDisposition;
import org.predictiveedge.decision.domain.ShadowScope;

/**
 * Publishes the screener memberships that made the configured NSE equity a candidate. The resource records
 * discovery rank and the searches that produced it. Liquidity and eligibility are not yet sourced, so this
 * resource does not claim them.
 */
public final class ScannerDecisionResourceQuery implements DecisionResourceQuery {
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    private static final String VENUE = "NSE";

    private final ScannerCandidatePort candidates;
    private final ExactAiPayloadPublisher payloads;
    private final Duration validity;

    public ScannerDecisionResourceQuery(ScannerCandidatePort candidates, ExactAiPayloadPublisher payloads,
            Duration validity) {
        this.candidates = Objects.requireNonNull(candidates, "Scanner candidate port is required");
        this.payloads = Objects.requireNonNull(payloads, "AI payload publisher is required");
        this.validity = Objects.requireNonNull(validity, "Scanner validity is required");
        if (validity.isNegative() || validity.isZero()) throw new IllegalArgumentException("Scanner validity must be positive");
    }

    @Override
    public DecisionResourceType type() {
        return DecisionResourceType.SCANNER;
    }

    @Override
    public DecisionResource findLatest(ShadowScope scope, Instant cutoff) {
        Objects.requireNonNull(scope, "Shadow scope is required");
        Objects.requireNonNull(cutoff, "Evidence cutoff is required");
        if (!VENUE.equals(scope.instrument().venue())) return unavailable(scope, cutoff);
        LocalDate tradingDate = cutoff.atZone(MARKET_ZONE).toLocalDate();
        return candidates.findLatest(scope.userId(), scope.instrument().instrumentId(), tradingDate, cutoff)
                .map(evidence -> publish(scope, cutoff, evidence))
                .orElseGet(() -> unavailable(scope, cutoff));
    }

    private DecisionResource publish(ShadowScope scope, Instant cutoff, CandidateEvidence evidence) {
        Instant observedAt = evidence.memberships().stream().map(Membership::searchedAt)
                .max(Comparator.naturalOrder()).orElseThrow();
        if (observedAt.isAfter(cutoff)) {
            throw new IllegalArgumentException("Scanner evidence was observed after the evidence cutoff");
        }
        String hash = EvidenceHashing.sha256(canonical(scope, evidence));
        Instant validUntil = observedAt.plus(validity);
        AssessmentReadiness readiness = cutoff.isBefore(validUntil) ? AssessmentReadiness.READY : AssessmentReadiness.STALE;
        DecisionResource resource = new DecisionResource("scanner:" + hash, DecisionResourceType.SCANNER,
                scope.userId(), scope.instrument(), readiness, GateDisposition.PASS,
                observedAt, observedAt, observedAt, validUntil, "scanner-candidate:" + hash, hash);
        return payloads.publish(scope, type(), resource, evidence);
    }

    private DecisionResource unavailable(ShadowScope scope, Instant cutoff) {
        String reference = "unavailable:scanner-candidate:" + scope.instrument().venue() + ":"
                + scope.instrument().instrumentId() + ":" + cutoff;
        return new DecisionResource("scanner:unavailable:" + cutoff, DecisionResourceType.SCANNER,
                scope.userId(), scope.instrument(), AssessmentReadiness.UNAVAILABLE, GateDisposition.NOT_APPLICABLE,
                cutoff, cutoff, cutoff, cutoff.plusNanos(1), reference, EvidenceHashing.sha256(reference));
    }

    private static String canonical(ShadowScope scope, CandidateEvidence evidence) {
        StringBuilder value = new StringBuilder("scanner|").append(scope.userId()).append('|')
                .append(scope.instrument().venue()).append('|').append(scope.instrument().instrumentId()).append('|')
                .append(evidence.symbol()).append('|').append(evidence.tradingDate());
        evidence.memberships().stream()
                .sorted(Comparator.comparing(Membership::category).thenComparing(Membership::searchId))
                .forEach(membership -> value.append('|').append(membership.category()).append(':')
                        .append(membership.searchId()).append(':').append(membership.screenRank()).append(':')
                        .append(membership.searchedAt()));
        return value.toString();
    }
}
