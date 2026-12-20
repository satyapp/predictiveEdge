package org.predictiveedge.chart.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.predictiveedge.chart.api.PreOpenScalpController.LEVEL_ONE;
import static org.predictiveedge.chart.api.PreOpenScalpController.LEVEL_TWO;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.predictiveedge.chart.api.PreOpenScalpController.LevelTwoResponse;
import org.predictiveedge.chart.application.AnalysisRunHistoryStore;
import org.predictiveedge.chart.application.AnalysisRunHistoryStore.StoredAnalysisRun;
import org.predictiveedge.chart.application.PreOpenScalp;
import org.predictiveedge.chart.application.PreOpenScalp.LevelOneRun;
import org.predictiveedge.chart.application.PreOpenScalpService;
import org.predictiveedge.identity.application.IdentityService.AuthenticatedIdentity;

class PreOpenScalpControllerTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final PreOpenScalpService service = mock(PreOpenScalpService.class);
    private final AnalysisRunHistoryStore store = mock(AnalysisRunHistoryStore.class);
    private final AuthenticatedIdentity identity = mock(AuthenticatedIdentity.class, RETURNS_DEEP_STUBS);
    private final UUID user = UUID.randomUUID();
    private final PreOpenScalpController controller =
            new PreOpenScalpController(service, new AnalysisRunRecorder(store, json), json);

    @Test
    void levelTwoUsesTheLevelOneRunSavedForTheSameUser() {
        when(identity.user().id()).thenReturn(user);
        LevelOneRun levelOne = levelOne();
        when(service.runLevelOne(user, "account", PreOpenScalp.Broker.FYERS, 50, TODAY)).thenReturn(levelOne);
        UUID runId = controller.levelOne(identity, new PreOpenScalpController.LevelOneRequest(PreOpenScalp.Broker.FYERS, "account", 50, TODAY)).runId();
        var saved = ArgumentCaptor.forClass(StoredAnalysisRun.class);
        verify(store).append(saved.capture());
        assertThat(saved.getValue().runId()).isEqualTo(runId);
        when(store.findById(user, runId)).thenReturn(Optional.of(saved.getValue()));
        var levelTwo = new PreOpenScalp.LevelTwoRun(TODAY, Instant.EPOCH, "openrouter:test", "09:15", "09:45", null);
        when(service.runLevelTwo(eq(user), eq("account"), any(), any())).thenReturn(levelTwo);

        var response = controller.levelTwo(identity, runId,
                new PreOpenScalpController.LevelTwoRequest("account", "INFY"));

        assertThat(response.levelOneRunId()).isEqualTo(runId);
        verify(service).runLevelTwo(user, "account", levelOne, "INFY");
    }

    @Test
    void restoresTheNewestPlanOfEachStock() throws Exception {
        UUID runId = UUID.randomUUID();
        restoring(runId, saved(LEVEL_TWO, oneStock(runId, "TCS", 3)), saved(LEVEL_TWO, oneStock(runId, "INFY", 2)),
                saved(LEVEL_TWO, oneStock(runId, "INFY", 1)));

        var restored = controller.latest(identity, null).getBody();

        assertThat(restored.runId()).isEqualTo(runId);
        assertThat(restored.run()).isEqualTo(levelOne());
        assertThat(restored.plans()).containsExactly(oneStock(runId, "TCS", 3), oneStock(runId, "INFY", 2));
    }

    @Test
    void restoresPlansThatAnOlderVersionSavedInOneReport() throws Exception {
        UUID runId = UUID.randomUUID();
        restoring(runId, saved(LEVEL_TWO, oneStock(runId, "INFY", 2)), saved(LEVEL_TWO, Map.of("levelOneRunId", runId,
                "run", Map.of("tradingDate", TODAY, "generatedAt", Instant.EPOCH, "model", "openrouter:test",
                        "windowStart", "09:15", "windowEnd", "09:45", "failures", List.of(),
                        "plans", List.of(plan("INFY", 1), plan("TCS", 1))))));

        assertThat(controller.latest(identity, null).getBody().plans())
                .containsExactly(oneStock(runId, "INFY", 2), oneStock(runId, "TCS", 1));
    }

    @Test
    void keepsThePlansOfTheEarlierScanUntilTheNewOneIsPlanned() throws Exception {
        UUID earlier = UUID.randomUUID();
        UUID oldest = UUID.randomUUID();
        UUID newest = UUID.randomUUID();
        restoring(newest, saved(LEVEL_TWO, Map.of("levelOneRunId", newest, "run", Map.of("plans", List.of()))),
                saved(LEVEL_TWO, oneStock(earlier, "INFY", 2)), saved(LEVEL_TWO, oneStock(oldest, "TCS", 1)));

        var restored = controller.latest(identity, null).getBody();

        assertThat(restored.runId()).isEqualTo(newest);
        assertThat(restored.plans()).containsExactly(oneStock(earlier, "INFY", 2));
    }

    private void restoring(UUID runId, StoredAnalysisRun... levelTwoNewestFirst) throws Exception {
        when(identity.user().id()).thenReturn(user);
        when(service.tradingDate()).thenReturn(TODAY);
        when(store.findLatest(user, TODAY, LEVEL_ONE)).thenReturn(Optional.of(saved(runId, LEVEL_ONE, levelOne())));
        when(store.findAll(user, TODAY, LEVEL_TWO)).thenReturn(List.of(levelTwoNewestFirst));
    }

    private static LevelTwoResponse oneStock(UUID runId, String symbol, int rank) {
        return new LevelTwoResponse(runId, new PreOpenScalp.LevelTwoRun(TODAY, Instant.EPOCH, "openrouter:test",
                "09:15", "09:45", plan(symbol, rank)));
    }

    private static PreOpenScalp.ScalpPlan plan(String symbol, int rank) {
        return new PreOpenScalp.ScalpPlan(rank, symbol, PreOpenScalp.Side.GAINER, PreOpenScalp.Direction.NO_TRADE,
                null, null, null, null, PreOpenScalp.Conviction.LOW, "None", "Levels conflict", "Gap fill",
                TODAY.minusDays(1), 75, PreOpenScalp.Direction.LONG, null, null, null);
    }

    @Test
    void returnsNoContentWhenTheScanHasNotRunToday() {
        when(identity.user().id()).thenReturn(user);
        when(service.tradingDate()).thenReturn(TODAY);
        when(store.findLatest(any(), any(), any())).thenReturn(Optional.empty());
        assertThat(controller.latest(identity, null).getStatusCode().value()).isEqualTo(204);
    }

    @Test
    void restoresTheScanOfTheChosenDate() {
        when(identity.user().id()).thenReturn(user);
        LocalDate past = TODAY.minusDays(3);
        when(store.findLatest(user, past, LEVEL_ONE)).thenReturn(Optional.empty());
        assertThat(controller.latest(identity, past).getStatusCode().value()).isEqualTo(204);
        verify(store).findLatest(user, past, LEVEL_ONE);
    }

    private StoredAnalysisRun saved(String kind, Object result) throws Exception {
        return saved(UUID.randomUUID(), kind, result);
    }

    private StoredAnalysisRun saved(UUID runId, String kind, Object result) throws Exception {
        return new StoredAnalysisRun(runId, user, PreOpenScalpController.CATEGORY, kind, "file", "0".repeat(64), TODAY,
                1, "model", Instant.EPOCH, json.writeValueAsString(result));
    }

    @Test
    void refusesAnotherKindOfSavedRun() {
        when(identity.user().id()).thenReturn(user);
        UUID runId = UUID.randomUUID();
        when(store.findById(user, runId)).thenReturn(Optional.of(new StoredAnalysisRun(runId, user, "Top Gainers",
                "MARKET_SCREEN_FULL", "file", "0".repeat(64), TODAY, 1, "model", Instant.EPOCH, "{}")));
        assertThatThrownBy(() -> controller.levelTwo(identity, runId,
                new PreOpenScalpController.LevelTwoRequest("account", "INFY"))).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(service);
    }

    private static LevelOneRun levelOne() {
        var mover = new PreOpenScalp.Mover("INFY", PreOpenScalp.Side.GAINER, new BigDecimal("100"),
                new BigDecimal("105"), new BigDecimal("5"), 100L, null, null, null, null);
        return new LevelOneRun(TODAY, Instant.parse("2026-12-10T03:40:00Z"), PreOpenScalp.Phase.FINAL, "ollama:test",
                500, 498, List.of(new PreOpenScalp.SelectedStock(1, mover, PreOpenScalp.Direction.LONG, 80, "Gap")),
                List.of());
    }
}
