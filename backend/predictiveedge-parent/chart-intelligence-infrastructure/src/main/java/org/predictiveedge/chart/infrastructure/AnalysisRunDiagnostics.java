package org.predictiveedge.chart.infrastructure;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.predictiveedge.chart.application.StockAnalysisViews.AiResponse;
import org.predictiveedge.chart.application.StockAnalysisViews.Diagnostics;
import org.predictiveedge.chart.application.StockAnalysisViews.Failure;
import org.predictiveedge.chart.application.StockAnalysisViews.FailureStage;

/** Request-local metadata only. Provider bodies, evidence, credentials and stack traces are never included. */
final class AnalysisRunDiagnostics {
    private static final Pattern HTTP_STATUS = Pattern.compile("^(?:OpenRouter|Ollama) returned HTTP ([1-5][0-9]{2})\\b");
    private final Map<String, Long> timings = new LinkedHashMap<>();
    private final List<Failure> previousFailures = new ArrayList<>();
    private AiResponse aiResponse = AiResponse.NOT_REQUESTED;
    private Failure failure;
    private int requests;

    void elapsed(String phase, long started) {
        duration(phase, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    void duration(String phase, long millis) {
        if (millis >= 0) timings.merge(phase, millis, Long::sum);
    }

    void requested() { requests++; }

    void received() { aiResponse = AiResponse.RECEIVED; }

    void validated() {
        aiResponse = AiResponse.VALIDATED;
        if (failure != null) previousFailures.add(failure);
        failure = null;
    }

    void rejectedByProvider(IllegalStateException exception) {
        String message = exception.getMessage() == null ? "" : exception.getMessage();
        var http = HTTP_STATUS.matcher(message);
        if (http.find()) {
            aiResponse = AiResponse.REQUEST_FAILED;
            fail(FailureStage.AI_PROVIDER, "PROVIDER_HTTP_" + http.group(1), "The AI provider returned HTTP " + http.group(1) + ".");
        } else if (message.startsWith("OpenRouter did not complete") || message.startsWith("OpenRouter model refused")
                || message.startsWith("OpenRouter returned no structured content") || message.startsWith("Ollama content is missing")) {
            aiResponse = AiResponse.RECEIVED;
            fail(FailureStage.AI_PROVIDER, "INCOMPLETE_PROVIDER_RESPONSE", message);
        } else {
            aiResponse = AiResponse.REQUEST_FAILED;
            boolean timedOut = exception.getCause() instanceof java.net.http.HttpTimeoutException;
            fail(FailureStage.AI_PROVIDER, timedOut ? "PROVIDER_TIMEOUT" : "PROVIDER_UNAVAILABLE",
                    timedOut ? "The AI provider did not finish before the request timeout."
                            : "The AI provider request did not complete.");
        }
    }

    void fail(FailureStage stage, String code, String detail) {
        if (failure != null) previousFailures.add(failure);
        failure = new Failure(stage, code, detail);
    }

    boolean hasFailure() { return failure != null; }

    Diagnostics snapshot() { return snapshot(failure); }

    Diagnostics snapshot(Failure selectedFailure) {
        return new Diagnostics(aiResponse, selectedFailure, Map.copyOf(timings), requests, List.copyOf(previousFailures));
    }
}
