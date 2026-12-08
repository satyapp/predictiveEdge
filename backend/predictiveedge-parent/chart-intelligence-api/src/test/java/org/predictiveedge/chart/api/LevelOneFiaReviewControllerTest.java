package org.predictiveedge.chart.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.predictiveedge.chart.application.AnalysisRunHistoryStore;
import org.predictiveedge.chart.application.AnalysisRunHistoryStore.StoredAnalysisRun;
import org.predictiveedge.identity.application.IdentityService.AuthenticatedIdentity;

class LevelOneFiaReviewControllerTest {
    private static final LocalDate DATE = LocalDate.of(2026, 12, 8);
    private static final String RESPONSE = "Snapshot\nLast price shown at 10:00 IST.\n\nTechnicals\nNo RSI available.\n";
    private final ObjectMapper json = new ObjectMapper();
    private final AnalysisRunHistoryStore store = mock(AnalysisRunHistoryStore.class);
    private final AnalysisRunRecorder history = new AnalysisRunRecorder(store, json);
    private final LevelOneFiaReviewController controller = new LevelOneFiaReviewController(history);

    @Test
    void savesPlainTextUnchangedAndTakesMetadataFromTheSelectedStock() throws Exception {
        var identity = mock(AuthenticatedIdentity.class, RETURNS_DEEP_STUBS);
        UUID userId = UUID.randomUUID();
        when(identity.user().id()).thenReturn(userId);
        var saved = controller.save(identity,
                new LevelOneFiaReviewController.Request(DATE, "Top Gainers", "NSE:DATAPATTNS-EQ", RESPONSE));
        assertThat(saved.symbol()).isEqualTo("DATAPATTNS");
        assertThat(saved.analysisDate()).isEqualTo(DATE.toString());
        assertThat(saved.fiaResponse()).isEqualTo(RESPONSE);

        var capture = ArgumentCaptor.forClass(StoredAnalysisRun.class);
        verify(store).append(capture.capture());
        var row = capture.getValue();
        assertThat(row.userId()).isEqualTo(userId);
        assertThat(row.resultKind()).isEqualTo("LEVEL_ONE_FIA");
        assertThat(json.readTree(row.resultJson()).path("fiaResponse").asText()).isEqualTo(RESPONSE);

        when(store.findLatestLevelOneFia(userId, DATE, "Top Gainers", "DATAPATTNS")).thenReturn(Optional.of(row));
        assertThat(controller.latest(identity, DATE, "Top Gainers", "DATAPATTNS").getBody()).isEqualTo(saved);
    }

    @Test
    void preservesReadableContentFromPreviouslySavedStructuredReviews() {
        UUID userId = UUID.randomUUID();
        var row = new StoredAnalysisRun(UUID.randomUUID(), userId, "Top Gainers", "LEVEL_ONE_FIA", "FYERS FIA",
                "a".repeat(64), DATE, 1, "USER_PASTED_FIA", Instant.now(), """
                {"sections":{"Snapshot":{"text":"Last price available","sourceSections":["Overview"],
                "limitations":["No timestamp"]}}}
                """);
        when(store.findLatestLevelOneFia(userId, DATE, "Top Gainers", "DATAPATTNS")).thenReturn(Optional.of(row));
        assertThat(history.latestLevelOneFia(userId, DATE, "Top Gainers", "DATAPATTNS").orElseThrow().review().fiaResponse())
                .isEqualTo("Snapshot\nLast price available\nSource section: Overview\nLimitation: No timestamp");
    }

    @Test
    void rejectsInvalidSelectedSymbol() {
        var identity = mock(AuthenticatedIdentity.class);
        assertThatThrownBy(() -> controller.save(identity,
                new LevelOneFiaReviewController.Request(DATE, "Top Gainers", "SBIN,TCS", RESPONSE)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Select a valid stock symbol");
    }
}
