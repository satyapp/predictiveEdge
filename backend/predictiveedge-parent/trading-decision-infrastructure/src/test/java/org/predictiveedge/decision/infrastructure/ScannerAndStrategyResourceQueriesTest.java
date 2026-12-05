package org.predictiveedge.decision.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.predictiveedge.chart.domain.ChartBias;
import org.predictiveedge.chart.domain.ChartReadiness;
import org.predictiveedge.chart.domain.ChartSnapshot;
import org.predictiveedge.chart.domain.ChartTrigger;
import org.predictiveedge.decision.application.AiResourcePayloadPublicationPort;
import org.predictiveedge.decision.application.ScannerCandidatePort;
import org.predictiveedge.decision.application.ScannerCandidatePort.CandidateEvidence;
import org.predictiveedge.decision.application.ScannerCandidatePort.Membership;
import org.predictiveedge.decision.domain.AssessmentReadiness;
import org.predictiveedge.decision.domain.DecisionResourceType;
import org.predictiveedge.decision.domain.GateDisposition;
import org.predictiveedge.decision.domain.InstrumentRef;
import org.predictiveedge.decision.domain.ShadowScope;

class ScannerAndStrategyResourceQueriesTest {
    private static final Instant NOW = Instant.parse("2026-08-15T05:00:00Z");
    private static final UUID USER = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final ShadowScope SCOPE = new ShadowScope(USER, new InstrumentRef("NSE", "RELIANCE"));

    @Test
    void publishesTheScreenerMembershipsAsAnExactReadyPayload() {
        List<String> appended = new ArrayList<>();
        var publisher = publisher(appended);
        var evidence = new CandidateEvidence("RELIANCE", NOW.atZone(java.time.ZoneId.of("Asia/Kolkata")).toLocalDate(),
                List.of(new Membership("search-1", "GAP_UP", 3, NOW.minusSeconds(120)),
                        new Membership("search-2", "TOP_GAINERS", 7, NOW.minusSeconds(60))));
        var query = new ScannerDecisionResourceQuery((user, symbol, date, cutoff) -> Optional.of(evidence),
                publisher, Duration.ofMinutes(15));

        var resource = query.findLatest(SCOPE, NOW);

        assertThat(resource.type()).isEqualTo(DecisionResourceType.SCANNER);
        assertThat(resource.readiness()).isEqualTo(AssessmentReadiness.READY);
        assertThat(resource.gateDisposition()).isEqualTo(GateDisposition.PASS);
        assertThat(resource.availableAt()).isEqualTo(NOW.minusSeconds(60));
        assertThat(resource.validUntil()).isEqualTo(NOW.minusSeconds(60).plus(Duration.ofMinutes(15)));
        assertThat(resource.payloadRef()).isEqualTo("scanner-candidate:" + resource.evidenceHash());
        assertThat(appended).hasSize(1);
    }

    @Test
    void makesAMissingCandidateExplicitAndVetoed() {
        var query = new ScannerDecisionResourceQuery((user, symbol, date, cutoff) -> Optional.empty(),
                publisher(new ArrayList<>()), Duration.ofMinutes(15));

        var resource = query.findLatest(SCOPE, NOW);

        assertThat(resource.readiness()).isEqualTo(AssessmentReadiness.UNAVAILABLE);
        assertThat(resource.isUsableAt(NOW)).isFalse();
        assertThat(resource.payloadRef()).startsWith("unavailable:scanner-candidate:NSE:RELIANCE:");
    }

    @Test
    void rejectsScreenerEvidenceThatWasNotKnownAtTheCutoff() {
        var future = new CandidateEvidence("RELIANCE", java.time.LocalDate.of(2026, 8, 15),
                List.of(new Membership("search-9", "PRE_OPEN", 1, NOW.plusSeconds(5))));
        var query = new ScannerDecisionResourceQuery((user, symbol, date, cutoff) -> Optional.of(future),
                publisher(new ArrayList<>()), Duration.ofMinutes(15));

        assertThatThrownBy(() -> query.findLatest(SCOPE, NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("after the evidence cutoff");
    }

    @Test
    void readsOnlyWithinTheConfiguredNseEquityAndTradingDate() {
        List<String> symbols = new ArrayList<>();
        var query = new ScannerDecisionResourceQuery((user, symbol, date, cutoff) -> {
            symbols.add(symbol + "@" + date);
            return Optional.empty();
        }, publisher(new ArrayList<>()), Duration.ofMinutes(15));

        query.findLatest(SCOPE, NOW);

        assertThat(symbols).containsExactly("RELIANCE@2026-08-15");
    }

    @Test
    void approvesOnlyUnexpiredStrategiesAndVetoesARegimeThatDoesNotPermitSetup() {
        var chart = chart(true, ChartReadiness.READY);
        var query = new StrategyDecisionResourceQuery((user, venue, instrument, cutoff) -> Optional.of(chart),
                List.of(new StrategyDecisionResourceQuery.StrategyApproval("OPENING_RANGE_BREAKOUT", "1",
                                "validation:orb-1", NOW.plusSeconds(3600)),
                        new StrategyDecisionResourceQuery.StrategyApproval("EXPIRED", "1", "validation:old",
                                NOW.minusSeconds(1))),
                publisher(new ArrayList<>()));

        var resource = query.findLatest(SCOPE, NOW);

        assertThat(resource.type()).isEqualTo(DecisionResourceType.STRATEGY);
        assertThat(resource.readiness()).isEqualTo(AssessmentReadiness.READY);
        assertThat(resource.gateDisposition()).isEqualTo(GateDisposition.PASS);
        assertThat(resource.validUntil()).isEqualTo(chart.validUntil().isBefore(NOW.plusSeconds(3600))
                ? chart.validUntil() : NOW.plusSeconds(3600));

        var regimeVetoed = new StrategyDecisionResourceQuery((user, venue, instrument, cutoff) -> Optional.of(chart(false,
                ChartReadiness.READY)), List.of(new StrategyDecisionResourceQuery.StrategyApproval("ORB", "1",
                "validation:orb-1", NOW.plusSeconds(3600))), publisher(new ArrayList<>()));
        assertThat(regimeVetoed.findLatest(SCOPE, NOW).gateDisposition()).isEqualTo(GateDisposition.VETO);
    }

    @Test
    void isUnavailableWithoutAnUnexpiredApprovalOrAReadyChart() {
        var noApprovals = new StrategyDecisionResourceQuery((user, venue, instrument, cutoff) -> Optional.of(
                chart(true, ChartReadiness.READY)), List.of(), publisher(new ArrayList<>()));
        var notReady = new StrategyDecisionResourceQuery((user, venue, instrument, cutoff) -> Optional.of(
                chart(true, ChartReadiness.WARMUP)), List.of(new StrategyDecisionResourceQuery.StrategyApproval(
                "ORB", "1", "validation:orb-1", NOW.plusSeconds(3600))), publisher(new ArrayList<>()));

        for (var resource : List.of(noApprovals.findLatest(SCOPE, NOW), notReady.findLatest(SCOPE, NOW))) {
            assertThat(resource.readiness()).isEqualTo(AssessmentReadiness.UNAVAILABLE);
            assertThat(resource.gateDisposition()).isEqualTo(GateDisposition.VETO);
            assertThat(resource.isUsableAt(NOW)).isFalse();
        }
    }

    private static ChartSnapshot chart(boolean regimePermitsSetup, ChartReadiness readiness) {
        return new ChartSnapshot("chart-1", "NSE", "RELIANCE", ChartBias.BULLISH, ChartBias.NEUTRAL,
                ChartBias.BULLISH, ChartTrigger.UPSIDE_BREAKOUT, true, regimePermitsSetup, true, 82, readiness, true,
                NOW.minusSeconds(30), NOW.minusSeconds(20), NOW.minusSeconds(10), NOW.plusSeconds(30),
                "b".repeat(64), List.of("bar:1"));
    }

    private static ExactAiPayloadPublisher publisher(List<String> appended) {
        AiResourcePayloadPublicationPort port = (scope, type, payloadRef, evidenceHash, availableAt, payloadJson) -> {
            appended.add(payloadRef);
            return true;
        };
        return new ExactAiPayloadPublisher(com.fasterxml.jackson.databind.json.JsonMapper.builder().findAndAddModules().build(), port);
    }
}
