package org.predictiveedge.decision.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.predictiveedge.decision.application.DecisionResourceQuery;
import org.predictiveedge.decision.application.ExecutionContextQuery;
import org.predictiveedge.decision.application.ShadowEvidenceBatchService;
import org.predictiveedge.decision.application.ShadowEvidenceBatchStore;
import org.predictiveedge.decision.domain.AssessmentReadiness;
import org.predictiveedge.decision.domain.DecisionResource;
import org.predictiveedge.decision.domain.DecisionResourceType;
import org.predictiveedge.decision.domain.ExecutionContext;
import org.predictiveedge.decision.domain.GateDisposition;
import org.predictiveedge.decision.domain.InstrumentRef;
import org.predictiveedge.decision.domain.RecommendationAction;
import org.predictiveedge.decision.domain.ShadowEvidenceBatch;
import org.predictiveedge.decision.domain.ShadowScope;

class ShadowEvidenceManifestAndSchedulerTest {
    private static final Instant NOW = Instant.parse("2026-08-15T05:00:00Z");
    private static final UUID USER = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final ShadowScope SCOPE = new ShadowScope(USER, new InstrumentRef("NSE", "RELIANCE"));

    @Test
    void manifestIsReadyOnlyWhenEveryResourceIsReadyAndCausal() {
        var manifests = new ShadowEvidenceManifestQuery();
        Map<DecisionResourceType, DecisionResource> ready = new EnumMap<>(DecisionResourceType.class);
        for (DecisionResourceType type : DecisionResourceType.values()) ready.put(type, ready(type));

        var manifest = manifests.create(SCOPE, NOW, ready);

        assertThat(manifest.isReady()).isTrue();
        assertThat(manifest.knowledgeCutoff()).isBeforeOrEqualTo(NOW);
        assertThat(manifest.evidenceReferences()).hasSize(12);
        assertThat(manifest.manifestHash()).matches("[0-9a-f]{64}");

        Map<DecisionResourceType, DecisionResource> withGap = new EnumMap<>(ready);
        withGap.put(DecisionResourceType.LEARNING, unavailable(DecisionResourceType.LEARNING));
        assertThat(manifests.create(SCOPE, NOW, withGap).isReady()).isFalse();
    }

    @Test
    void schedulerCapturesAndSwallowsFailuresWithoutCallingAnAi() {
        List<ShadowEvidenceBatch> stored = new ArrayList<>();
        ShadowEvidenceBatchStore rejecting = batch -> false;
        ShadowEvidenceBatchStore accepting = batch -> {
            stored.add(batch);
            return true;
        };
        List<DecisionResourceQuery> queries = new ArrayList<>();
        for (DecisionResourceType type : DecisionResourceType.values()) {
            queries.add(new UnavailableDecisionResourceQuery(type));
        }
        ExecutionContextQuery execution = (scope, cutoff) -> new ExecutionContext(NOW, java.math.BigDecimal.ONE,
                java.math.BigDecimal.ONE.add(java.math.BigDecimal.ONE), "depth:1", RecommendationAction.BUY, 1, 1, 1,
                java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO,
                java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, 0, true, true, NOW.plusSeconds(2));
        Clock clock = Clock.fixed(NOW.plusMillis(5), java.time.ZoneOffset.UTC);

        var accepted = new ShadowEvidenceBatchScheduler(new ShadowEvidenceBatchService(SCOPE, queries,
                new ShadowEvidenceManifestQuery(), execution, accepting, clock, () -> "batch-1"), clock);
        accepted.captureBatch();
        assertThat(stored).extracting(ShadowEvidenceBatch::batchId).containsExactly("batch-1");

        var rejected = new ShadowEvidenceBatchScheduler(new ShadowEvidenceBatchService(SCOPE, queries,
                new ShadowEvidenceManifestQuery(), execution, rejecting, clock, () -> "batch-2"), clock);
        rejected.captureBatch();
        assertThat(stored).hasSize(1);
    }

    private static DecisionResource ready(DecisionResourceType type) {
        String hash = EvidenceHashing.sha256(type.name());
        return new DecisionResource(type.name().toLowerCase() + ":1", type, USER, SCOPE.instrument(),
                AssessmentReadiness.READY, GateDisposition.PASS, NOW.minusSeconds(30), NOW.minusSeconds(20),
                NOW.minusSeconds(10), NOW.plusSeconds(30), "ref:" + type.name().toLowerCase(), hash);
    }

    private static DecisionResource unavailable(DecisionResourceType type) {
        return new UnavailableDecisionResourceQuery(type).findLatest(SCOPE, NOW);
    }
}
