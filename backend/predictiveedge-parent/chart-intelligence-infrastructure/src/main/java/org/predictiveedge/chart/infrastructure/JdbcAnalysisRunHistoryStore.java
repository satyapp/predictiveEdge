package org.predictiveedge.chart.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.predictiveedge.chart.application.AnalysisRunHistoryStore;
import org.springframework.jdbc.core.JdbcTemplate;

/** PostgreSQL-backed, user-scoped analysis history. Full reports are stored as JSONB. */
public final class JdbcAnalysisRunHistoryStore implements AnalysisRunHistoryStore {
    private final JdbcTemplate jdbc;

    public JdbcAnalysisRunHistoryStore(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "JDBC template is required");
    }

    @Override
    public void append(StoredAnalysisRun run) {
        Objects.requireNonNull(run, "Analysis run is required");
        jdbc.update("""
                insert into chart_intelligence.analysis_run (
                  run_id,user_id,category,result_kind,file_name,source_sha256,trading_date,
                  candidate_count,stage_one_model,created_at,result_json)
                values (?,?,?,?,?,?,?,?,?,?,?::jsonb)
                """, run.runId(), run.userId(), run.category(), run.resultKind(), run.fileName(),
                run.sourceSha256(), run.tradingDate(), run.candidateCount(), run.stageOneModel(),
                Timestamp.from(run.createdAt()), run.resultJson());
    }

    @Override
    public List<AnalysisRunSummary> findRecent(UUID userId, int limit) {
        return findRecent(userId, limit, 0, null, null);
    }

    @Override
    public List<AnalysisRunSummary> findRecent(UUID userId, int limit, int offset, LocalDate date, String category) {
        Objects.requireNonNull(userId, "User id is required");
        int boundedLimit = Math.max(1, Math.min(limit, 100));
        return jdbc.query("""
                select run_id,category,result_kind,file_name,source_sha256,trading_date,
                       candidate_count,stage_one_model,created_at
                from chart_intelligence.analysis_run
                where user_id=? and (?::date is null or trading_date=?)
                  and (?::text is null or lower(category)=lower(?))
                order by created_at desc,run_id desc
                limit ? offset ?
                """, this::mapSummary, userId, date, date, category, category, boundedLimit, offset);
    }

    @Override
    public List<CompletedLevelTwo> findLatestLevelTwo(UUID userId, LocalDate date) {
        return jdbc.query("""
                select distinct on (run.category, stock.symbol) run.category, stock.symbol, run.result_json::text
                from chart_intelligence.analysis_run run
                cross join lateral jsonb_array_elements_text(run.result_json->'symbols') as stock(symbol)
                where run.user_id=? and run.trading_date=? and run.result_kind='LEVEL_TWO'
                order by run.category, stock.symbol, run.created_at desc, run.run_id desc
                """, (row, index) -> new CompletedLevelTwo(row.getString(1), row.getString(2), row.getString(3)),
                userId, date);
    }

    @Override
    public Optional<StoredAnalysisRun> findLatestLevelOneFia(UUID userId, LocalDate date, String category, String symbol) {
        return jdbc.query("""
                select run_id,user_id,category,result_kind,file_name,source_sha256,trading_date,
                       candidate_count,stage_one_model,created_at,result_json::text
                from chart_intelligence.analysis_run
                where user_id=? and trading_date=? and category=? and result_kind='LEVEL_ONE_FIA'
                  and result_json->>'symbol'=?
                order by created_at desc, run_id desc limit 1
                """, this::mapRun, userId, date, category, symbol).stream().findFirst();
    }

    @Override
    public Optional<StoredAnalysisRun> findLatestIntradayLevelOne(UUID userId, LocalDate date, String symbol,
            Instant sessionOpen, Instant before) {
        return jdbc.query("""
                select run_id,user_id,category,result_kind,file_name,source_sha256,trading_date,
                       candidate_count,stage_one_model,created_at,result_json::text
                from chart_intelligence.analysis_run
                where user_id=? and trading_date=? and created_at>=? and created_at<?
                  and result_kind in ('CONSOLIDATED_LEVEL_ONE', 'MARKET_SCREEN_FULL')
                  and result_json->>'searchId' is not null
                  and result_json#>>'{ollama,invoked}'='true'
                  and exists (
                    select 1 from jsonb_array_elements(result_json#>'{ollama,candidates}') as candidate(value)
                    where value->>'symbol'=?
                      and value->>'stance' in ('LONG_WATCH', 'SHORT_WATCH', 'BUY', 'SELL',
                                               'CONDITIONAL_BUY', 'CONDITIONAL_SELL', 'WAIT', 'NO_TRADE')
                  )
                order by created_at desc, run_id desc limit 1
                """, this::mapRun, userId, date, Timestamp.from(sessionOpen), Timestamp.from(before), symbol)
                .stream().findFirst();
    }

    @Override
    public Optional<StoredAnalysisRun> findLatest(UUID userId, LocalDate date, String resultKind) {
        return jdbc.query("""
                select run_id,user_id,category,result_kind,file_name,source_sha256,trading_date,
                       candidate_count,stage_one_model,created_at,result_json::text
                from chart_intelligence.analysis_run
                where user_id=? and trading_date=? and result_kind=?
                order by created_at desc, run_id desc limit 1
                """, this::mapRun, userId, date, resultKind).stream().findFirst();
    }

    @Override
    public List<StoredAnalysisRun> findPreOpenPlans(UUID userId, LocalDate date, UUID levelOneRunId) {
        return jdbc.query("""
                select distinct on (result_json#>>'{run,plan,symbol}')
                       run_id,user_id,category,result_kind,file_name,source_sha256,trading_date,
                       candidate_count,stage_one_model,created_at,result_json::text
                from chart_intelligence.analysis_run
                where user_id=? and trading_date=? and result_kind='PRE_OPEN_SCALP_LEVEL_TWO'
                  and result_json->>'levelOneRunId'=?
                  and result_json#>>'{run,plan,symbol}' is not null
                order by result_json#>>'{run,plan,symbol}', created_at desc, run_id desc
                """, this::mapRun, userId, date, levelOneRunId.toString());
    }

    @Override
    public Optional<StoredAnalysisRun> findById(UUID userId, UUID runId) {
        Objects.requireNonNull(userId, "User id is required");
        Objects.requireNonNull(runId, "Run id is required");
        return jdbc.query("""
                select run_id,user_id,category,result_kind,file_name,source_sha256,trading_date,
                       candidate_count,stage_one_model,created_at,result_json::text
                from chart_intelligence.analysis_run
                where user_id=? and run_id=?
                """, this::mapRun, userId, runId).stream().findFirst();
    }

    private AnalysisRunSummary mapSummary(ResultSet result, int rowNumber) throws SQLException {
        return new AnalysisRunSummary(result.getObject("run_id", UUID.class), result.getString("category"),
                result.getString("result_kind"), result.getString("file_name"),
                result.getString("source_sha256"), result.getObject("trading_date", java.time.LocalDate.class),
                result.getInt("candidate_count"), result.getString("stage_one_model"),
                result.getTimestamp("created_at").toInstant());
    }

    private StoredAnalysisRun mapRun(ResultSet result, int rowNumber) throws SQLException {
        return new StoredAnalysisRun(result.getObject("run_id", UUID.class),
                result.getObject("user_id", UUID.class), result.getString("category"),
                result.getString("result_kind"), result.getString("file_name"),
                result.getString("source_sha256"), result.getObject("trading_date", java.time.LocalDate.class),
                result.getInt("candidate_count"), result.getString("stage_one_model"),
                result.getTimestamp("created_at").toInstant(), result.getString("result_json"));
    }
}
