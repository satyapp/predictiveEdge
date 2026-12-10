package org.predictiveedge.chart.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.predictiveedge.chart.domain.MarketScreenObservation;
import org.predictiveedge.chart.domain.MarketScreenType;

class FyersIntradayApprovalsTest {
    private static final LocalDate DATE = LocalDate.of(2026, 12, 10);
    private static final Instant NOW = Instant.parse("2026-12-10T05:00:00Z");
    private static final MarketScreenType SCREEN = MarketScreenType.INTRADAY_OPPORTUNITY;
    private static final String HEADER = "Symbol,Company Name,Intraday Leverage,MTF\n";
    private final UUID user = UUID.randomUUID();
    private final FyersIntradayApprovals approvals = new FyersIntradayApprovals(new MemoryStore(),
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void validatesTheWholeFileBeforeReplacingOnlyTheUsersListForThatDay() {
        approvals.upload(user, DATE, "\uFEFF" + HEADER + "NSE:infy-EQ,\"Infosys, Ltd.\",1,\nINFY,Infosys,1,\n");
        approvals.upload(user, DATE.minusDays(1), HEADER + "TCS,TCS,5,3\n");
        assertThatThrownBy(() -> approvals.upload(user, DATE, HEADER + "SBIN,SBI,5,3\ninvalid-symbol!,bad,5,3\n"))
                .hasMessageContaining("invalid NSE symbol");
        assertThat(approvals.findLatestOnOrBefore(user, DATE).orElseThrow().symbols()).containsExactly("INFY");
        assertThat(approvals.findLatestOnOrBefore(user, DATE.minusDays(1)).orElseThrow().symbols()).containsExactly("TCS");
        assertThat(approvals.findLatestOnOrBefore(UUID.randomUUID(), DATE)).isEmpty();

        approvals.upload(user, DATE, HEADER + "SBIN,SBI,5,3\n");
        assertThat(approvals.findLatestOnOrBefore(user, DATE).orElseThrow().symbols()).containsExactly("SBIN");
    }

    @Test
    void searchesWithoutTheDaysFileAndFiltersFallbackResultsWhenAFileIsUploaded() {
        var source = mock(LiveMarketScreenSource.class);
        var downstream = mock(MarketScreenHistoricalAnalysisService.class);
        var service = new LiveMarketScreenAnalysisService(source, downstream, approvals);
        approvals.upload(user, DATE.plusDays(1), HEADER + "TCS,TCS,5,3\n");
        var request = new LiveMarketScreenAnalysisService.Command(user, "FY", SCREEN, DATE, NOW,
                Duration.ofDays(90), 20, "CUSTOM", "", "", "SBIN,INFY");
        when(source.fetch(any(LiveMarketScreenSource.FetchRequest.class))).thenReturn(
                new MarketScreenDataCopy(SCREEN, "fallback", NOW, NOW, "LIVE",
                        List.of(observation("SBIN"), observation("INFY")), List.of()));
        assertThat(service.search(request).observations()).extracting(MarketScreenObservation::symbol)
                .containsExactly("SBIN", "INFY");
        verify(source).fetch(new LiveMarketScreenSource.FetchRequest(user, SCREEN, "CUSTOM", "", "", 20, "SBIN,INFY"));

        approvals.upload(user, DATE.minusDays(1), HEADER + "SBIN,SBI,5,3\n");
        approvals.upload(user, DATE.minusDays(2), HEADER + "INFY,Infosys,1,\n");
        assertThat(approvals.findLatestOnOrBefore(user, DATE).orElseThrow().tradingDate()).isEqualTo(DATE.minusDays(1));
        assertThat(service.search(request).observations()).extracting(MarketScreenObservation::symbol)
                .containsExactly("SBIN");

        approvals.upload(user, DATE, HEADER + "INFY,Infosys,1,\n");
        assertThat(service.search(request).observations()).extracting(MarketScreenObservation::symbol)
                .containsExactly("INFY");

        approvals.upload(user, DATE, HEADER + "TCS,TCS,5,3\n");
        assertThat(service.search(request).observations()).isEmpty();
        assertThatThrownBy(() -> service.analyze(request)).hasMessageContaining("No FYERS-approved intraday stock");
        verifyNoInteractions(downstream);
    }

    private static MarketScreenObservation observation(String symbol) {
        var price = BigDecimal.valueOf(100);
        return new MarketScreenObservation(SCREEN, "NSE", symbol, "EQ", 1, price, price, price, price,
                price, BigDecimal.ZERO, 1, price, "", NOW);
    }

    private static final class MemoryStore implements FyersIntradayApprovals.Store {
        private final Map<UUID, Map<LocalDate, FyersIntradayApprovals.DailyList>> lists = new HashMap<>();

        @Override public void save(UUID userId, FyersIntradayApprovals.DailyList list) {
            lists.computeIfAbsent(userId, ignored -> new HashMap<>()).put(list.tradingDate(), list);
        }

        @Override public Optional<FyersIntradayApprovals.DailyList> findLatestOnOrBefore(UUID userId, LocalDate date) {
            return lists.getOrDefault(userId, Map.of()).entrySet().stream()
                    .filter(entry -> !entry.getKey().isAfter(date)).max(Map.Entry.comparingByKey()).map(Map.Entry::getValue);
        }
    }
}
