package org.predictiveedge.chart.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.predictiveedge.chart.application.AdvancedAnalysisPort;
import org.predictiveedge.chart.application.AdvancedAnalysisResult;
import org.predictiveedge.chart.application.StageOneAnalysisBundle;
import org.predictiveedge.chart.application.StageOneGoldenCopy;
import org.predictiveedge.identity.application.IdentityService.AuthenticatedIdentity;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.ResponseStatus;

/** User-triggered Stage-2 review of the exact, user-scoped Stage-1 result stored in analysis history. */
@RestController
@RequestMapping("/api/chart-intelligence/v1/analysis-history")
@ConditionalOnBean(AdvancedAnalysisPort.class)
public class AdvancedAnalysisController {
    private final AnalysisRunRecorder history;
    private final AdvancedAnalysisPort advanced;
    private final ObjectMapper json;

    public AdvancedAnalysisController(AnalysisRunRecorder history, AdvancedAnalysisPort advanced, ObjectMapper json) {
        this.history = history;
        this.advanced = advanced;
        this.json = json;
    }

    @PostMapping("/{runId}/advanced")
    public AdvancedAnalysisResult analyze(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @PathVariable UUID runId, @Valid @RequestBody ReviewRequest request) {
        if (!request.manuallyRequested()) {
            throw new IllegalArgumentException("Level 2 requires an explicit request from Automation.");
        }
        if (request.fiaReasoning() == null || request.fiaReasoning().isBlank()) {
            throw new IllegalArgumentException("Save the FIA review before running Level 2.");
        }
        AnalysisRunRecorder.AnalysisRunDetail run = history.find(identity.user().id(), runId);
        JsonNode goldenCopyNode = run.result().path("goldenCopy");
        if (goldenCopyNode.isMissingNode() || goldenCopyNode.isNull())
            throw new IllegalArgumentException("Stored run does not contain a Stage-1 golden copy");
        try {
            StageOneGoldenCopy goldenCopy = json.treeToValue(goldenCopyNode, StageOneGoldenCopy.class);
            String fiaReasoning = request.fiaReasoning().strip();
            String backtestResult = request.backtestResult() == null || request.backtestResult().isBlank()
                    ? null : request.backtestResult().strip();
            var result = advanced.analyze(new StageOneAnalysisBundle(runId, identity.user().id(), goldenCopy,
                    fiaReasoning, backtestResult));
            var symbols = goldenCopy.stageOneAnalysis().candidates().stream()
                    .map(interpretation -> interpretation.symbol()).toList();
            history.record(identity.user().id(), run.category(), "LEVEL_TWO", run.fileName(),
                    goldenCopy.sourceFingerprint(), run.tradingDate(), symbols.size(), result.modelId(),
                    new SavedReview(runId, symbols, result, fiaReasoning, backtestResult));
            return result;
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Stored Stage-1 golden copy is invalid", failure);
        }
    }

    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ExceptionHandler(AnalysisRunRecorder.AnalysisRunNotFoundException.class)
    void notFound() { }

    public record ReviewRequest(boolean manuallyRequested, @Size(max = 4000) String fiaReasoning,
            @Size(max = 4000) String backtestResult) { }

    public record SavedReview(UUID levelOneRunId, java.util.List<String> symbols,
            AdvancedAnalysisResult review, String fiaReasoning, String backtestResult) { }
}
