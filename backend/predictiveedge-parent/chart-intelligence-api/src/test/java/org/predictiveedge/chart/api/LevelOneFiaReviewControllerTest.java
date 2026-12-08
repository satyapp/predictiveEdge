package org.predictiveedge.chart.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.predictiveedge.chart.application.AnalysisRunHistoryStore;
import org.predictiveedge.chart.application.AnalysisRunHistoryStore.StoredAnalysisRun;
import org.predictiveedge.identity.application.IdentityService.AuthenticatedIdentity;
import org.predictiveedge.identity.domain.UserAccount;

class LevelOneFiaReviewControllerTest {
    private static final LocalDate DATE = LocalDate.of(2026, 12, 8);
    private static final String RESPONSE = """
            ```json
            {"reviewType":"STOCK_RESEARCH","symbol":"NSE:DATAPATTNS-EQ","analysisDate":"2026-12-08",
            "sections":{"Snapshot":{"text":"Last price shown at 10:00 IST","sourceSections":["Overview"],
            "limitations":[],"extra":"discard me"},"Unknown":{"text":"discard me"}},"extra":"discard me"}
            ```
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final AnalysisRunHistoryStore store = mock(AnalysisRunHistoryStore.class);
    private final LevelOneFiaReviewController controller = new LevelOneFiaReviewController(new AnalysisRunRecorder(store, json), json);

    @Test
    void normalizesAndSavesOnlyTheApprovedSectionsInAnalysisHistory() throws Exception {
        var identity = mock(AuthenticatedIdentity.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        UUID userId = UUID.randomUUID();
        org.mockito.Mockito.when(identity.user().id()).thenReturn(userId);
        var saved = controller.save(identity,
                new LevelOneFiaReviewController.Request(DATE, "Top Gainers", "DATAPATTNS", RESPONSE));
        assertThat(saved.symbol()).isEqualTo("DATAPATTNS");
        assertThat(saved.sections()).hasSize(9).doesNotContainKey("Unknown");
        assertThat(saved.sections().get("Snapshot").sourceSections()).containsExactly("Overview");
        assertThat(saved.sections().get("Technicals").limitations()).isNotEmpty();
        var capture = ArgumentCaptor.forClass(StoredAnalysisRun.class);
        verify(store).append(capture.capture());
        assertThat(capture.getValue().userId()).isEqualTo(userId);
        assertThat(capture.getValue().resultKind()).isEqualTo("LEVEL_ONE_FIA");
        assertThat(capture.getValue().resultJson()).doesNotContain("discard me");
    }

    @Test
    void rejectsResponsesForAnotherStockOrDate() {
        assertThatThrownBy(() -> controller.normalize(
                new LevelOneFiaReviewController.Request(DATE, "Top Gainers", "SBIN", RESPONSE)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must match");
        assertThatThrownBy(() -> controller.normalize(
                new LevelOneFiaReviewController.Request(DATE.plusDays(1), "Top Gainers", "DATAPATTNS", RESPONSE)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must match");
    }
}
