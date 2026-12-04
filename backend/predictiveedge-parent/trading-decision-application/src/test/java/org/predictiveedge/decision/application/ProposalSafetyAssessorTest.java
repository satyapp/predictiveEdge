package org.predictiveedge.decision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.predictiveedge.decision.domain.AssessmentReadiness;
import org.predictiveedge.decision.domain.InstrumentRef;
import org.predictiveedge.decision.domain.RecommendationAction;
import org.predictiveedge.decision.domain.ShadowScope;
import org.predictiveedge.decision.domain.ShadowTradeProposal;

class ProposalSafetyAssessorTest {
    private static final UUID USER = UUID.fromString("10000000-0000-0000-0000-000000000002");
    private static final InstrumentRef EQUITY = new InstrumentRef("NSE", "INE009A01021");
    private static final ShadowScope SCOPE = new ShadowScope(USER, EQUITY);

    @Test
    void passesTheScopeBrokerAccountAndProposalToTheProducerAtTheCutoff() {
        String[] seenAccount = new String[1];
        var producer = SafetyFixtures.producer(USER, Optional.empty(), Optional.empty(), seenAccount);
        var assessor = new ProposalSafetyAssessor(producer, " ZD123 ", SafetyFixtures.MARKET);

        var result = assessor.assess(SCOPE,
                new ShadowTradeProposal(RecommendationAction.BUY, 150, BigDecimal.valueOf(100)),
                SafetyFixtures.NOW);

        assertThat(seenAccount[0]).isEqualTo("ZD123");
        assertThat(result.execution().instrument()).isEqualTo(EQUITY);
        assertThat(result.execution().readiness()).isEqualTo(AssessmentReadiness.UNAVAILABLE);
        assertThat(result.risk().instrument()).isEqualTo(EQUITY);
        assertThat(result.portfolio().analysisCutoff()).isEqualTo(SafetyFixtures.NOW);
    }

    @Test
    void rejectsAnAssessorWithoutABrokerAccount() {
        var producer = SafetyFixtures.producer(USER, Optional.empty(), Optional.empty(), new String[1]);

        assertThatThrownBy(() -> new ProposalSafetyAssessor(producer, " ", SafetyFixtures.MARKET))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Broker account id is required");
    }

    @Test
    void rejectsASellWithoutAPositiveStopAtTheDomainBoundary() {
        assertThatThrownBy(() -> new ShadowTradeProposal(RecommendationAction.SELL, 1, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("stop-loss price must be positive");
    }
}
