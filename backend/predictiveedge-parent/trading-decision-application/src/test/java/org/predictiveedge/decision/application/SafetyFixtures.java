package org.predictiveedge.decision.application;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.predictiveedge.broker.connection.BrokerAccountEvidence;
import org.predictiveedge.broker.connection.BrokerAccountEvidencePort;
import org.predictiveedge.broker.domain.BrokerAccountSnapshot;
import org.predictiveedge.broker.domain.BrokerFundsSegment;
import org.predictiveedge.broker.domain.BrokerId;
import org.predictiveedge.broker.domain.Instrument;
import org.predictiveedge.broker.domain.MarketDepthLevel;
import org.predictiveedge.decision.domain.InstrumentRef;
import org.predictiveedge.decision.domain.RecommendationAction;
import org.predictiveedge.marketintelligence.application.MarketDepthQueryPort;
import org.predictiveedge.marketintelligence.application.MarketDepthSnapshot;

/** Builds real safety results through {@link SafetySnapshotProducer} so tests use production gate logic. */
final class SafetyFixtures {
    static final Instant NOW = Instant.parse("2026-09-01T04:00:00Z");
    static final Instrument MARKET = new Instrument("NSE", "INFY");
    static final String BROKER_ACCOUNT = "ZD123";

    private SafetyFixtures() { }

    /** Visible depth and a flat account: all three facts pass for a 150-share BUY with a 100 stop. */
    static SafetyAssessmentResult passed(UUID user) {
        return producer(user, Optional.of(depth(user)), Optional.of(account()), new String[1])
                .assess(new SafetyAssessmentRequest(user, BROKER_ACCOUNT, new InstrumentRef("NSE", "INE009A01021"),
                        MARKET, RecommendationAction.BUY, 150, money("100"),
                        NOW.minusSeconds(2), NOW.minusSeconds(1)));
    }

    /** No depth and no account: all three facts are UNAVAILABLE and VETO. */
    static SafetyAssessmentResult vetoed(UUID user) {
        return producer(user, Optional.empty(), Optional.empty(), new String[1])
                .assess(new SafetyAssessmentRequest(user, BROKER_ACCOUNT, new InstrumentRef("NSE", "INE009A01021"),
                        MARKET, RecommendationAction.BUY, 150, money("100"),
                        NOW.minusSeconds(2), NOW.minusSeconds(1)));
    }

    /** Producer whose broker-account lookup records the account id it was asked for in {@code seenAccount[0]}. */
    static SafetySnapshotProducer producer(UUID user, Optional<MarketDepthSnapshot> depth,
            Optional<BrokerAccountEvidence> account, String[] seenAccount) {
        MarketDepthQueryPort depths = (ignoredUser, accountId, instrument, cutoff) -> depth;
        BrokerAccountEvidencePort accounts = new BrokerAccountEvidencePort() {
            @Override public BrokerAccountEvidence publish(UUID userId, BrokerAccountSnapshot snapshot) {
                throw new UnsupportedOperationException();
            }
            @Override public Optional<BrokerAccountEvidence> latestAtOrBefore(
                    UUID userId, String accountId, Instant cutoff) {
                seenAccount[0] = accountId;
                return account;
            }
        };
        var ids = new AtomicInteger();
        return new SafetySnapshotProducer(depths, accounts,
                value -> true, value -> true, value -> true,
                new ExecutionAssessmentPolicy("execution-v1", Duration.ofSeconds(3), Duration.ofSeconds(2),
                        money("200"), money("100"), money("10"), 50),
                new PersonalRiskPolicy("risk-v1", money("1000"), money("2000"), money("5000"),
                        money("25000"), Duration.ofSeconds(5), Duration.ofSeconds(2)),
                new PersonalPortfolioPolicy("portfolio-v1", money("25"), false,
                        Duration.ofSeconds(5), Duration.ofSeconds(2)),
                Clock.fixed(NOW, ZoneOffset.UTC), () -> Integer.toString(ids.incrementAndGet()));
    }

    static MarketDepthSnapshot depth(UUID user) {
        return new MarketDepthSnapshot(UUID.randomUUID(), user, BROKER_ACCOUNT, MARKET, "408065",
                levels("100", -1, 100), levels("101", 1, 100), NOW.minusSeconds(1),
                NOW.minusSeconds(1), "d".repeat(64));
    }

    static BrokerAccountEvidence account() {
        var funds = new BrokerFundsSegment("equity", true, money("100000"),
                Map.of("live_balance", money("100000")), Map.of("debits", BigDecimal.ZERO));
        var snapshot = new BrokerAccountSnapshot(new BrokerId("zerodha"), BROKER_ACCOUNT, Map.of("equity", funds),
                List.of(), List.of(), List.of(), NOW.minusSeconds(1), NOW.minusSeconds(1));
        return new BrokerAccountEvidence(UUID.randomUUID(), snapshot, "a".repeat(64));
    }

    private static List<MarketDepthLevel> levels(String start, int direction, long quantity) {
        BigDecimal first = money(start);
        return IntStream.rangeClosed(1, 5)
                .mapToObj(position -> new MarketDepthLevel(position,
                        first.add(BigDecimal.valueOf((long) direction * (position - 1))), quantity, position))
                .toList();
    }

    static BigDecimal money(String value) { return new BigDecimal(value); }
}
