package org.predictiveedge.chart.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.predictiveedge.chart.application.AdvancedAnalysisResult;
import org.predictiveedge.chart.application.AnalysisRunHistoryStore;
import org.predictiveedge.chart.application.PreOpenOllamaAnalysis;
import org.predictiveedge.chart.application.StageOneGoldenCopy;
import org.predictiveedge.identity.application.IdentityService.AuthenticatedIdentity;

class AdvancedAnalysisControllerTest {
    @Test
    void savesLevelTwoUnderTheSourceUsersDateAndScreener() throws Exception {
        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        var store = mock(AnalysisRunHistoryStore.class);
        var identity = mock(AuthenticatedIdentity.class, RETURNS_DEEP_STUBS);
        UUID userId = UUID.randomUUID();
        UUID sourceRunId = UUID.randomUUID();
        when(identity.user().id()).thenReturn(userId);
        Instant timestamp = Instant.parse("2026-12-08T04:00:00Z");
        LocalDate tradingDate = LocalDate.of(2026, 12, 8);
        var candidate = new PreOpenOllamaAnalysis.CandidateInterpretation("INFY", "WAIT",
                "Volume is below confirmation threshold.", "Wait for volume.", "Range-bound.");
        var analysis = new PreOpenOllamaAnalysis("level-one-model", timestamp, true,
                "UNASSESSED", "Wait for confirmation.", List.of(candidate), List.of());
        var goldenCopy = new StageOneGoldenCopy("v1", "INTRADAY_OPPORTUNITY", timestamp,
                "fingerprint", "{}", analysis, "PLANNED_PHASE_2");
        String payload = json.createObjectNode().set("goldenCopy", json.valueToTree(goldenCopy)).toString();
        when(store.findById(userId, sourceRunId)).thenReturn(Optional.of(
                new AnalysisRunHistoryStore.StoredAnalysisRun(sourceRunId, userId, "Gap Up",
                        "CONSOLIDATED_LEVEL_ONE", "FYERS", "a".repeat(64), tradingDate, 1,
                        analysis.model(), timestamp, payload)));
        var review = new AdvancedAnalysisResult("level-two-model", timestamp, "fingerprint",
                "WAIT", BigDecimal.valueOf(80), "Volume did not confirm.", List.of(), List.of());
        var controller = new AdvancedAnalysisController(new AnalysisRunRecorder(store, json), bundle -> {
            assertThat(bundle.analysisId()).isEqualTo(sourceRunId);
            assertThat(bundle.userId()).isEqualTo(userId);
            assertThat(bundle.goldenCopy()).isEqualTo(goldenCopy);
            assertThat(bundle.fiaReasoning()).isEqualTo("Volume was below average.");
            assertThat(bundle.backtestResult()).isEqualTo("40 trades.");
            return review;
        }, json);

        assertThatThrownBy(() -> controller.analyze(identity, sourceRunId,
                new AdvancedAnalysisController.ReviewRequest(false, "Saved FIA", null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.analyze(identity, sourceRunId,
                new AdvancedAnalysisController.ReviewRequest(true, " ", "40 trades.")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(controller.analyze(identity, sourceRunId,
                new AdvancedAnalysisController.ReviewRequest(true, "  Volume was below average.  ", "  40 trades.  "))).isEqualTo(review);

        var capture = ArgumentCaptor.forClass(AnalysisRunHistoryStore.StoredAnalysisRun.class);
        verify(store).append(capture.capture());
        var saved = capture.getValue();
        assertThat(saved.userId()).isEqualTo(userId);
        assertThat(saved.tradingDate()).isEqualTo(tradingDate);
        assertThat(saved.category()).isEqualTo("Gap Up");
        assertThat(saved.resultKind()).isEqualTo("LEVEL_TWO");
        var savedPayload = json.readTree(saved.resultJson());
        assertThat(savedPayload.path("levelOneRunId").asText()).isEqualTo(sourceRunId.toString());
        assertThat(savedPayload.path("symbols").get(0).asText()).isEqualTo("INFY");
        assertThat(savedPayload.path("review").path("recommendation").asText()).isEqualTo("WAIT");
        assertThat(savedPayload.path("fiaReasoning").asText()).isEqualTo("Volume was below average.");
        assertThat(savedPayload.path("backtestResult").asText()).isEqualTo("40 trades.");
    }
}
