package org.predictiveedge.chart.application;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public interface StockAnalysisViews {
    enum Horizon { INTRADAY, SHORT_TERM_POSITIONAL, LONG_TERM_POSITIONAL }
    enum Status { COMPLETE, PARTIAL, EVIDENCE_ONLY }
    enum Action { BUY, SELL, CONDITIONAL_BUY, CONDITIONAL_SELL, WAIT, NO_TRADE, INSUFFICIENT_DATA, UNAVAILABLE }
    enum AiResponse { NOT_REQUESTED, REQUEST_FAILED, RECEIVED, VALIDATED }
    enum FailureStage { EVIDENCE, REQUEST, AI_PROVIDER, RESPONSE_PROCESSING, APPLICATION }

    record Failure(FailureStage stage, String code, String detail) { }
    record Diagnostics(AiResponse aiResponse, Failure failure, Map<String, Long> elapsedMillis, int aiRequests,
            List<Failure> previousFailures) { }
    record EntryRange(BigDecimal minimum, BigDecimal maximum) { }

    Horizon suggestedHorizon();

    List<View> find(UUID userId, UUID searchId, String symbol);

    View generate(UUID userId, UUID searchId, String symbol, Horizon horizon);

    record View(Horizon horizon, Status status, Action action, String summary, String confirmation,
            String risk, String model, Instant generatedAt, BigDecimal score, BigDecimal entryPrice,
            BigDecimal stopLoss, BigDecimal target1, BigDecimal target2, List<String> evidence,
            List<String> warnings, List<String> strategyAssessments, Diagnostics diagnostics,
            String screenerAction, EntryRange entryRange) { }
}
