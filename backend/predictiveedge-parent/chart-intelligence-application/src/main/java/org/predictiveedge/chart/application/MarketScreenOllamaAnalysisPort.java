package org.predictiveedge.chart.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public interface MarketScreenOllamaAnalysisPort {
    /**
     * Runs the Stage-1 analysis. When {@code run} is not null, the selected stocks, their evidence and their analysis
     * are saved under that screener run. When it is null, nothing is saved.
     */
    StageOneAiResult analyze(UUID userId, String brokerAccountId,
            MarketScreenHistoricalAnalysisService.Result result, ScreenerRunRecorder.ScreenerRun run);

    default StageOneAiResult analyze(UUID userId, String brokerAccountId,
            MarketScreenHistoricalAnalysisService.Result result, ScreenerRunRecorder.ScreenerRun run,
            long marketPreparationMillis) {
        return analyze(userId, brokerAccountId, result, run);
    }

    default StageOneAiResult analyze(UUID userId, String brokerAccountId,
            MarketScreenHistoricalAnalysisService.Result result, ScreenerRunRecorder.ScreenerRun run,
            long marketPreparationMillis, FiaReviewEvidence fiaReview) {
        return analyze(userId, brokerAccountId, result, run, marketPreparationMillis);
    }

    default StageOneAiResult analyze(UUID userId, String brokerAccountId,
            MarketScreenHistoricalAnalysisService.Result result, ScreenerRunRecorder.ScreenerRun run,
            long marketPreparationMillis, FiaReviewEvidence fiaReview, Instant analysisRequestedAt) {
        return analyze(userId, brokerAccountId, result, run, marketPreparationMillis, fiaReview);
    }

    default StageOneAiResult analyze(UUID userId, String brokerAccountId,
            MarketScreenHistoricalAnalysisService.Result result, ScreenerRunRecorder.ScreenerRun run,
            long marketPreparationMillis, FiaReviewEvidence fiaReview, Instant analysisRequestedAt,
            PreviousRecommendation previous) {
        return analyze(userId, brokerAccountId, result, run, marketPreparationMillis, fiaReview, analysisRequestedAt);
    }

    record PreviousRecommendation(String symbol, LocalDate tradingDate, String json) { }
}
