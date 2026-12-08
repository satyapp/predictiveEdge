package org.predictiveedge.chart.api;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.predictiveedge.chart.application.AnalysisRunHistoryStore;
import org.predictiveedge.chart.application.LiveMarketScreenAnalysisService;
import org.predictiveedge.chart.application.MarketScreenOllamaAnalysisPort;
import org.predictiveedge.chart.application.ScreenerRunRecorder;
import org.predictiveedge.chart.domain.MarketScreenType;
import org.predictiveedge.identity.application.IdentityService.AuthenticatedIdentity;

class LiveStockDiscoveryControllerTest {
    @Test
    void rejectsStockSearchAnalysisWithoutSavedFiaBeforeLoadingMarketDataOrCallingAi() {
        var service = mock(LiveMarketScreenAnalysisService.class);
        var ai = mock(MarketScreenOllamaAnalysisPort.class);
        var store = mock(AnalysisRunHistoryStore.class);
        var identity = mock(AuthenticatedIdentity.class, RETURNS_DEEP_STUBS);
        var json = new ObjectMapper();
        UUID userId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 12, 8);
        when(identity.user().id()).thenReturn(userId);
        when(store.findLatestLevelOneFia(userId, date, "Top Gainers", "SBIN")).thenReturn(Optional.empty());
        var controller = new LiveStockDiscoveryController(service, ai, new AnalysisRunRecorder(store, json),
                mock(ScreenerRunRecorder.class), json);
        var request = new LiveStockDiscoveryController.Request("account", MarketScreenType.INTRADAY_OPPORTUNITY,
                date, 90, 1, "TOP_GAINERS", "NIFTY_500", "t0", "SBIN", "Top Gainers");

        assertThatThrownBy(() -> controller.analyze(identity, request))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Save the FIA review");
        verifyNoInteractions(service, ai);
    }
}
