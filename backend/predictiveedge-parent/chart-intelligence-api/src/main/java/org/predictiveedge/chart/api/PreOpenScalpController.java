package org.predictiveedge.chart.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.predictiveedge.chart.application.AnalysisRunHistoryStore.StoredAnalysisRun;
import org.predictiveedge.chart.application.PreOpenScalp.Broker;
import org.predictiveedge.chart.application.PreOpenScalp.LevelOneRun;
import org.predictiveedge.chart.application.PreOpenScalp.LevelTwoRun;
import org.predictiveedge.chart.application.PreOpenScalp.ScalpPlan;
import org.predictiveedge.chart.application.PreOpenScalpService;
import org.predictiveedge.identity.application.IdentityService.AuthenticatedIdentity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Runs the Intraday Screener on the NSE pre-open file the user uploaded. Each level is saved in analysis history. A
 * Level 2 request plans one stock of a saved Level 1 run.
 */
@RestController
@RequestMapping("/api/chart-intelligence/v1/pre-open-scalps")
public class PreOpenScalpController {
    static final String CATEGORY = "Pre-open Scalp";
    static final String LEVEL_ONE = "PRE_OPEN_SCALP_LEVEL_ONE";
    static final String LEVEL_TWO = "PRE_OPEN_SCALP_LEVEL_TWO";
    private static final String SOURCE = "nse-pre-open-file";
    private final PreOpenScalpService service;
    private final AnalysisRunRecorder history;
    private final ObjectMapper json;

    public PreOpenScalpController(PreOpenScalpService service, AnalysisRunRecorder history, ObjectMapper json) {
        this.service = service;
        this.history = history;
        this.json = json;
    }

    @PostMapping
    public LevelOneResponse levelOne(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @Valid @RequestBody LevelOneRequest request) {
        LevelOneRun run = service.runLevelOne(identity.user().id(), request.brokerAccountId(), request.broker(),
                request.universe(), request.tradingDate());
        UUID runId = history.record(identity.user().id(), CATEGORY, LEVEL_ONE, SOURCE, serialize(run),
                run.tradingDate(), run.stocks().size(), run.model(), run);
        return new LevelOneResponse(runId, run);
    }

    /**
     * The newest Level 1 run and newest Level 2 plans of a trading date, today when no date is given, or no content
     * when the user has not run the screener for that date.
     */
    @GetMapping("/latest")
    public ResponseEntity<SavedScan> latest(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @RequestParam(name = "date", required = false) LocalDate date) {
        UUID userId = identity.user().id();
        var today = date == null ? service.tradingDate() : date;
        return history.latest(userId, today, LEVEL_ONE).map(saved -> new SavedScan(saved.runId(),
                read(saved.resultJson(), LevelOneRun.class),
                latestPlans(history.all(userId, today, LEVEL_TWO))))
                .map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    /**
     * The newest plan for each stock of the Level 1 run that was planned last. That can be an earlier run than the
     * newest one, when the user scanned again without running Level 2. Older versions saved all plans in one report.
     */
    private List<LevelTwoResponse> latestPlans(List<StoredAnalysisRun> newestFirst) {
        var plans = new LinkedHashMap<String, LevelTwoResponse>();
        String levelOneRunId = null;
        for (StoredAnalysisRun saved : newestFirst) {
            JsonNode report = read(saved.resultJson(), JsonNode.class);
            String source = report.path("levelOneRunId").asText();
            if (levelOneRunId != null && !levelOneRunId.equals(source)) continue;
            JsonNode run = report.path("run");
            Iterable<JsonNode> savedPlans = run.hasNonNull("plan") ? List.of(run.path("plan")) : run.path("plans");
            for (JsonNode plan : savedPlans) {
                levelOneRunId = source;
                plans.putIfAbsent(plan.path("symbol").asText(), new LevelTwoResponse(UUID.fromString(source),
                        new LevelTwoRun(saved.tradingDate(), saved.createdAt(), run.path("model").asText(),
                                run.path("windowStart").asText(), run.path("windowEnd").asText(),
                                read(plan.toString(), ScalpPlan.class))));
            }
        }
        return List.copyOf(plans.values());
    }

    @PostMapping("/{runId}/level-two")
    public LevelTwoResponse levelTwo(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @PathVariable UUID runId, @Valid @RequestBody LevelTwoRequest request) {
        var saved = history.find(identity.user().id(), runId);
        if (!LEVEL_ONE.equals(saved.resultKind()))
            throw new IllegalArgumentException("The selected run is not a pre-open Level 1 run.");
        LevelOneRun levelOne = read(saved.result().toString(), LevelOneRun.class);
        LevelTwoRun run = service.runLevelTwo(identity.user().id(), request.brokerAccountId(), levelOne,
                request.symbol());
        var response = new LevelTwoResponse(runId, run);
        history.record(identity.user().id(), CATEGORY, LEVEL_TWO, SOURCE, serialize(response), run.tradingDate(),
                1, run.model(), response);
        return response;
    }

    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ExceptionHandler(AnalysisRunRecorder.AnalysisRunNotFoundException.class)
    void notFound() { }

    private <T> T read(String saved, Class<T> type) {
        try {
            return json.readValue(saved, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("The saved pre-open run is invalid", failure);
        }
    }

    private String serialize(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Pre-open scan could not be persisted", failure);
        }
    }

    public record LevelOneRequest(@NotNull Broker broker, @NotBlank String brokerAccountId, @NotNull Integer universe,
            @NotNull LocalDate tradingDate) { }

    public record LevelTwoRequest(@NotBlank String brokerAccountId, @NotBlank String symbol) { }

    public record LevelOneResponse(UUID runId, LevelOneRun run) { }

    public record SavedScan(UUID runId, LevelOneRun run, List<LevelTwoResponse> plans) { }

    public record LevelTwoResponse(UUID levelOneRunId, LevelTwoRun run) { }
}
