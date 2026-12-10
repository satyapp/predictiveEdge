package org.predictiveedge.chart.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.predictiveedge.chart.application.AnalysisRunHistoryStore;

class AnalysisRunRecorderTest {
    @Test
    void persistsACompleteUserScopedReportWithSourceFingerprint() {
        AnalysisRunHistoryStore store = mock(AnalysisRunHistoryStore.class);
        Instant now = Instant.parse("2026-11-12T04:00:00Z");
        var recorder = new AnalysisRunRecorder(store, new ObjectMapper(), Clock.fixed(now, ZoneOffset.UTC));
        UUID userId = UUID.randomUUID();

        UUID runId = recorder.record(userId, "TOP_GAINERS", "MARKET_SCREEN", "gainers.csv",
                "SYMBOL,%CHANGE\nABC,4.2", LocalDate.of(2026, 11, 12), 1,
                "market-screen-v1", Map.of("authority", "IDEA_CANDIDATE_ONLY"));

        var captured = ArgumentCaptor.forClass(AnalysisRunHistoryStore.StoredAnalysisRun.class);
        verify(store).append(captured.capture());
        var saved = captured.getValue();
        assertThat(saved.runId()).isEqualTo(runId);
        assertThat(saved.userId()).isEqualTo(userId);
        assertThat(saved.category()).isEqualTo("TOP_GAINERS");
        assertThat(saved.sourceSha256()).hasSize(64);
        assertThat(saved.createdAt()).isEqualTo(now);
        assertThat(saved.resultJson()).contains("IDEA_CANDIDATE_ONLY");
    }

    @Test
    void readsThePreviousRecommendationOnlyWithinTheCurrentUserAndMarketSession() throws Exception {
        var store = mock(AnalysisRunHistoryStore.class);
        var json = new ObjectMapper();
        var recorder = new AnalysisRunRecorder(store, json);
        UUID user = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 12, 10);
        Instant open = Instant.parse("2026-12-10T03:45:00Z");
        Instant requestedAt = Instant.parse("2026-12-10T05:00:00Z");
        var report = json.createObjectNode();
        report.putObject("ollama").putArray("candidates").addObject().put("symbol", "SBIN")
                .put("stance", "CONDITIONAL_BUY").put("thesis", "Support held.")
                .put("confirmation", "Wait for the retest.");
        report.putObject("goldenCopy").put("levelOneResultJson", """
                {"stockAnalyses":[{"symbol":"SBIN","recommendation":{"action":"CONDITIONAL_BUY",
                  "primaryStrategy":"SUPPORT_RESISTANCE","entryPrice":100,"stopLoss":95}}]}
                """);
        when(store.findLatestIntradayLevelOne(user, date, "SBIN", open, requestedAt)).thenReturn(Optional.of(
                new AnalysisRunHistoryStore.StoredAnalysisRun(UUID.randomUUID(), user, "Other screener",
                        "CONSOLIDATED_LEVEL_ONE", "FYERS", "hash", date, 1, "model", requestedAt.minusSeconds(60),
                        report.toString())));

        var prior = recorder.previousIntradayLevelOne(user, date, "SBIN", requestedAt).orElseThrow();
        assertThat(prior.symbol()).isEqualTo("SBIN");
        var context = json.readTree(prior.json());
        assertThat(context.path("action").asText()).isEqualTo("CONDITIONAL_BUY");
        assertThat(context.path("entryTrigger").asText()).isEqualTo("Wait for the retest.");
        assertThat(context.path("entryPrice").asInt()).isEqualTo(100);
        assertThat(context.has("goldenCopy")).isFalse();
        assertThat(recorder.previousIntradayLevelOne(user, date.minusDays(1), "SBIN", requestedAt)).isEmpty();
        assertThat(recorder.previousIntradayLevelOne(user, date, "SBIN", open.minusSeconds(1))).isEmpty();
        verify(store).findLatestIntradayLevelOne(user, date, "SBIN", open, requestedAt);
        verifyNoMoreInteractions(store);
    }
}
