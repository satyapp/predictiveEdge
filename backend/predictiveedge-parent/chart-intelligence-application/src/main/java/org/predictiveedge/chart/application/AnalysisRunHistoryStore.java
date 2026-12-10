package org.predictiveedge.chart.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** User-scoped, append-only persistence for completed analysis reports. */
public interface AnalysisRunHistoryStore {
    void append(StoredAnalysisRun run);

    List<AnalysisRunSummary> findRecent(UUID userId, int limit);

    List<AnalysisRunSummary> findRecent(UUID userId, int limit, int offset, LocalDate date, String category);

    Optional<StoredAnalysisRun> findById(UUID userId, UUID runId);

    Optional<StoredAnalysisRun> findLatestLevelOneFia(UUID userId, LocalDate date, String category, String symbol);
    Optional<StoredAnalysisRun> findLatestIntradayLevelOne(UUID userId, LocalDate date, String symbol,
            Instant sessionOpen, Instant before);

    List<CompletedLevelTwo> findLatestLevelTwo(UUID userId, LocalDate date);

    Optional<StoredAnalysisRun> findLatest(UUID userId, LocalDate date, String resultKind);

    /** Returns every run of this kind on the date, newest first. */
    List<StoredAnalysisRun> findAll(UUID userId, LocalDate date, String resultKind);

    record CompletedLevelTwo(String category, String symbol, String resultJson) { }

    record StoredAnalysisRun(UUID runId, UUID userId, String category, String resultKind,
            String fileName, String sourceSha256, LocalDate tradingDate, int candidateCount,
            String stageOneModel, Instant createdAt, String resultJson) { }

    record AnalysisRunSummary(UUID runId, String category, String resultKind, String fileName,
            String sourceSha256, LocalDate tradingDate, int candidateCount, String stageOneModel,
            Instant createdAt) { }
}
