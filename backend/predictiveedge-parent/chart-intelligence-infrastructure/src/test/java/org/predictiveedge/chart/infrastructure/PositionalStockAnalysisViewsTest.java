package org.predictiveedge.chart.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.predictiveedge.broker.domain.Candle;
import org.predictiveedge.broker.domain.CandleInterval;
import org.predictiveedge.broker.domain.Instrument;
import org.predictiveedge.broker.domain.LiveMarketDataInstrument;
import org.predictiveedge.broker.domain.MarketDataInstrumentKind;
import org.predictiveedge.broker.spi.HistoricalMarketDataProvider;
import org.predictiveedge.broker.spi.LiveMarketDataInstrumentResolver;
import org.predictiveedge.chart.application.StockAnalysisViews.Action;
import org.predictiveedge.chart.application.StockAnalysisViews.Horizon;
import org.predictiveedge.chart.application.StockAnalysisViews.Status;
import org.predictiveedge.intelligence.connector.EvidenceDomain;
import org.predictiveedge.intelligence.connector.EvidenceFetchStatus;
import org.predictiveedge.intelligence.connector.EvidenceSource;
import org.predictiveedge.intelligence.connector.IntelligenceDataConnector;
import org.predictiveedge.intelligence.connector.ProviderEvidence;
import org.predictiveedge.intelligence.connector.SourceRole;
import org.predictiveedge.marketintelligence.application.MarketSessionPort;

class PositionalStockAnalysisViewsTest {
    private static final Instant CUTOFF = Instant.parse("2026-12-04T12:00:00Z");
    private final UUID user = UUID.randomUUID();
    private final UUID search = UUID.randomUUID();
    private final UUID selection = UUID.randomUUID();
    private final Instrument instrument = new Instrument("NSE", "DEMO");
    private final JdbcStockAnalysisViewStore store = mock(JdbcStockAnalysisViewStore.class);
    private final IntelligenceDataConnector connector = mock(IntelligenceDataConnector.class);
    private final HistoricalMarketDataProvider history = mock(HistoricalMarketDataProvider.class);
    private final LiveMarketDataInstrumentResolver resolver = mock(LiveMarketDataInstrumentResolver.class);
    private final StructuredChatCompletionTransport transport = mock(StructuredChatCompletionTransport.class);
    private final MarketSessionPort sessions = mock(MarketSessionPort.class);
    private final PositionalStockAnalysisViews views = new PositionalStockAnalysisViews(store,
            new LevelOneModel(transport, "test-model", 4096, 65536), new ObjectMapper().findAndRegisterModules(),
            connector, history, resolver, sessions, Clock.fixed(CUTOFF, ZoneOffset.UTC));

    @Test
    void shortTermUsesDailyHistoryAndSavesOnlyThePositionalView() {
        prepareEvidence();
        when(transport.complete(eq("test-model"), any(), any(), any(), eq(2048))).thenReturn("""
                {"action":"BUY","summary":"Daily trend is intact.","confirmation":"Check the last daily close.",
                 "risk":"Reassess if daily support fails.","mandatoryEvidenceSufficient":true,
                 "evidenceRefs":["DAILY_HISTORY"],"missingEvidence":[]}
                """);

        var view = views.generate(user, search, "DEMO", Horizon.SHORT_TERM_POSITIONAL);

        assertThat(view.action()).isEqualTo(Action.BUY);
        assertThat(view.status()).isEqualTo(Status.COMPLETE);
        verify(connector, never()).fetch(eq(EvidenceDomain.MARKET_DEPTH), any());
        verify(connector, never()).fetch(eq(EvidenceDomain.FUNDAMENTAL_ANALYSIS), any());
        verify(store).save(selection, view);
    }

    @Test
    void longTermWithholdsActionWithoutFundamentals() {
        prepareEvidence();
        when(transport.complete(eq("test-model"), any(), any(), any(), eq(2048))).thenReturn("""
                {"action":"BUY","summary":"Daily trend is intact.","confirmation":"Check the last daily close.",
                 "risk":"Reassess if daily support fails.","mandatoryEvidenceSufficient":true,
                 "evidenceRefs":["DAILY_HISTORY"],"missingEvidence":[]}
                """);

        var view = views.generate(user, search, "DEMO", Horizon.LONG_TERM_POSITIONAL);

        assertThat(view.action()).isEqualTo(Action.INSUFFICIENT_DATA);
        assertThat(view.status()).isEqualTo(Status.PARTIAL);
        assertThat(view.warnings()).anyMatch(item -> item.contains("FUNDAMENTAL ANALYSIS"));
    }

    @Test
    void modelFailureStillReturnsDatedEvidenceAndNoAction() {
        prepareEvidence();
        when(transport.complete(eq("test-model"), any(), any(), any(), eq(2048)))
                .thenThrow(new IllegalStateException("Provider failed"));

        var view = views.generate(user, search, "DEMO", Horizon.SHORT_TERM_POSITIONAL);

        assertThat(view.action()).isEqualTo(Action.UNAVAILABLE);
        assertThat(view.status()).isEqualTo(Status.EVIDENCE_ONLY);
        assertThat(view.diagnostics().failure().code()).isEqualTo("PROVIDER_UNAVAILABLE");
        assertThat(view.diagnostics().elapsedMillis()).containsKeys("requestPreparation", "aiProvider");
        assertThat(view.model()).isNull();
        assertThat(view.evidence()).anyMatch(item -> item.contains("Daily history through 2026-12-03"));
        assertThat(views.suggestedHorizon()).isEqualTo(Horizon.SHORT_TERM_POSITIONAL);
    }

    private void prepareEvidence() {
        when(sessions.sessionFor(any(), any())).thenReturn(Optional.empty());
        when(store.select(user, search, "DEMO", CUTOFF)).thenReturn(new JdbcStockAnalysisViewStore.Candidate(selection, "broker"));
        var resolved = mock(LiveMarketDataInstrument.class);
        when(resolved.kind()).thenReturn(MarketDataInstrumentKind.EQUITY);
        when(resolved.instrument()).thenReturn(instrument);
        when(resolved.providerInstrumentId()).thenReturn("DEMO");
        when(resolver.resolve(any(), eq(List.of(instrument)))).thenReturn(List.of(resolved));
        var close = BigDecimal.valueOf(100);
        when(history.historicalCandles(any(), org.mockito.ArgumentMatchers.argThat(request -> request.interval() == CandleInterval.DAY)))
                .thenReturn(IntStream.rangeClosed(1, 75).mapToObj(days -> new Candle(instrument,
                        CUTOFF.minus(Duration.ofDays(days)), close, close, close, close, 500L, null)).toList());
        for (var domain : List.of(EvidenceDomain.NEWS_AND_SENTIMENT, EvidenceDomain.CORPORATE_ACTIONS))
            when(connector.fetch(eq(domain), any())).thenReturn(List.of(new ProviderEvidence(domain, EvidenceSource.NSE,
                    SourceRole.PRIMARY, EvidenceFetchStatus.SUCCESS, CUTOFF, Map.of("summary", "Synthetic"), "")));
    }
}
