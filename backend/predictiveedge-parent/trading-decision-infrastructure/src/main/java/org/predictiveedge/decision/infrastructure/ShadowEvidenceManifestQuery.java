package org.predictiveedge.decision.infrastructure;

import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import org.predictiveedge.decision.application.EvidenceManifestQuery;
import org.predictiveedge.decision.domain.AssessmentReadiness;
import org.predictiveedge.decision.domain.DecisionResource;
import org.predictiveedge.decision.domain.DecisionResourceType;
import org.predictiveedge.decision.domain.PointInTimeEvidenceManifest;
import org.predictiveedge.decision.domain.ShadowScope;

/**
 * Builds the causal manifest over the resolved resources. Completeness requires every resource to be ready, and
 * freshness requires every resource to be unexpired at the cutoff. The version labels name the shadow contract.
 */
public final class ShadowEvidenceManifestQuery implements EvidenceManifestQuery {
    static final String SOURCE_VERSION = "shadow-evidence-v1";
    static final String FEATURE_VERSION = "features-v1";
    static final String ADJUSTMENT_VERSION = "unadjusted-v1";
    static final String INSTRUMENT_IDENTITY_VERSION = "nse-instrument-id-v1";

    @Override
    public PointInTimeEvidenceManifest create(ShadowScope scope, Instant cutoff, Map<DecisionResourceType, DecisionResource> resources) {
        Objects.requireNonNull(scope, "Shadow scope is required");
        Objects.requireNonNull(cutoff, "Evidence cutoff is required");
        Objects.requireNonNull(resources, "Decision resources are required");
        Instant analysisCutoff = resources.values().stream().map(DecisionResource::analysisCutoff)
                .min(Comparator.naturalOrder()).orElseThrow();
        Instant knowledgeCutoff = resources.values().stream().map(DecisionResource::knowledgeCutoff)
                .max(Comparator.naturalOrder()).orElseThrow();
        boolean complete = resources.values().stream().allMatch(resource -> resource.readiness() == AssessmentReadiness.READY);
        boolean fresh = resources.values().stream().allMatch(resource -> cutoff.isBefore(resource.validUntil()));
        boolean causal = resources.values().stream()
                .allMatch(resource -> !resource.availableAt().isAfter(cutoff) && !resource.knowledgeCutoff().isAfter(cutoff));

        var references = resources.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(entry -> entry.getValue().payloadRef()).toList();
        StringBuilder canonical = new StringBuilder("manifest|").append(scope.userId()).append('|')
                .append(scope.instrument().venue()).append('|').append(scope.instrument().instrumentId()).append('|')
                .append(cutoff).append('|').append(analysisCutoff).append('|').append(knowledgeCutoff);
        resources.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> canonical
                .append('|').append(entry.getKey()).append(':').append(entry.getValue().evidenceHash()));
        String manifestHash = EvidenceHashing.sha256(canonical.toString());

        return new PointInTimeEvidenceManifest("shadow-manifest:" + manifestHash, analysisCutoff, knowledgeCutoff,
                SOURCE_VERSION, FEATURE_VERSION, ADJUSTMENT_VERSION, INSTRUMENT_IDENTITY_VERSION,
                complete ? AssessmentReadiness.READY : AssessmentReadiness.UNAVAILABLE,
                fresh ? AssessmentReadiness.READY : AssessmentReadiness.STALE,
                causal, references, manifestHash);
    }
}
