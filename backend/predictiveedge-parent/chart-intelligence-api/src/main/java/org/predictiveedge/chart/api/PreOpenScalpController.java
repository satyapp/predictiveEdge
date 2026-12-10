package org.predictiveedge.chart.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.UUID;
import org.predictiveedge.chart.application.PreOpenScalp.LevelOneRun;
import org.predictiveedge.chart.application.PreOpenScalp.LevelTwoRun;
import org.predictiveedge.chart.application.PreOpenScalpService;
import org.predictiveedge.identity.application.IdentityService.AuthenticatedIdentity;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Runs the Nifty 500 pre-open scan. Each level is saved in analysis history. A Level 2 request plans one stock of a
 * saved Level 1 run.
 */
@RestController
@RequestMapping("/api/chart-intelligence/v1/pre-open-scalps")
public class PreOpenScalpController {
    static final String CATEGORY = "Pre-open Scalp";
    static final String LEVEL_ONE = "PRE_OPEN_SCALP_LEVEL_ONE";
    static final String LEVEL_TWO = "PRE_OPEN_SCALP_LEVEL_TWO";
    private static final String SOURCE = "fyers-nifty-500-pre-open";
    private final PreOpenScalpService service;
    private final AnalysisRunRecorder history;
    private final ObjectMapper json;

    public PreOpenScalpController(PreOpenScalpService service, AnalysisRunRecorder history, ObjectMapper json) {
        this.service = service;
        this.history = history;
        this.json = json;
    }

    @PostMapping
    public LevelOneResponse levelOne(@AuthenticationPrincipal AuthenticatedIdentity identity) {
        LevelOneRun run = service.runLevelOne(identity.user().id());
        UUID runId = history.record(identity.user().id(), CATEGORY, LEVEL_ONE, SOURCE, serialize(run),
                run.tradingDate(), run.stocks().size(), run.model(), run);
        return new LevelOneResponse(runId, run);
    }

    @PostMapping("/{runId}/level-two")
    public LevelTwoResponse levelTwo(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @PathVariable UUID runId, @Valid @RequestBody LevelTwoRequest request) {
        var saved = history.find(identity.user().id(), runId);
        if (!LEVEL_ONE.equals(saved.resultKind()))
            throw new IllegalArgumentException("The selected run is not a pre-open Level 1 run.");
        LevelOneRun levelOne;
        try {
            levelOne = json.treeToValue(saved.result(), LevelOneRun.class);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("The saved pre-open Level 1 run is invalid", failure);
        }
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

    private String serialize(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Pre-open scan could not be persisted", failure);
        }
    }

    public record LevelTwoRequest(@NotBlank String brokerAccountId, @NotBlank String symbol) { }

    public record LevelOneResponse(UUID runId, LevelOneRun run) { }

    public record LevelTwoResponse(UUID levelOneRunId, LevelTwoRun run) { }
}
