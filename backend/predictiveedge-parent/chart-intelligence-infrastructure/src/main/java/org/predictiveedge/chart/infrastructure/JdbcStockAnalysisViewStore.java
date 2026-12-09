package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.predictiveedge.chart.application.SearchEvidenceCategory;
import org.predictiveedge.chart.application.StockAnalysisViews.Action;
import org.predictiveedge.chart.application.StockAnalysisViews.Horizon;
import org.predictiveedge.chart.application.StockAnalysisViews.Status;
import org.predictiveedge.chart.application.StockAnalysisViews.View;
import org.springframework.jdbc.core.JdbcTemplate;

final class JdbcStockAnalysisViewStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    JdbcStockAnalysisViewStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    Optional<UUID> selection(UUID userId, UUID searchId, String symbol) {
        return jdbc.query("""
                select selection_id from market_intelligence.selected_stock
                where user_id = ? and search_id = ? and symbol = ?
                """, (row, index) -> row.getObject(1, UUID.class), userId, searchId, symbol).stream().findFirst();
    }

    Candidate select(UUID userId, UUID searchId, String symbol, Instant now) {
        return jdbc.query("""
                select category, broker_account_id from market_intelligence.search_result
                where user_id = ? and search_id = ?
                """, (row, index) -> new Search(SearchEvidenceCategory.valueOf(row.getString(1)), row.getString(2)),
                userId, searchId).stream().findFirst().map(search -> {
                    if (search.category() == SearchEvidenceCategory.PRE_OPEN)
                        throw new IllegalArgumentException("Use a broker stock search to request a positional view.");
                    // The table name comes exclusively from the application's known category enum.
                    String table = search.category().searchResultStockTable();
                    Boolean exists = jdbc.queryForObject("select exists (select 1 from " + table
                            + " where search_id = ? and symbol = ?)", Boolean.class, searchId, symbol);
                    if (!Boolean.TRUE.equals(exists))
                        throw new IllegalArgumentException("Stock is not part of this search.");
                    jdbc.update("""
                            insert into market_intelligence.selected_stock
                              (selection_id, search_id, category, user_id, symbol, stage, selected_at)
                            values (?, ?, ?, ?, ?, 'STAGE_1', ?)
                            on conflict (search_id, symbol) do nothing
                            """, UUID.randomUUID(), searchId, search.category().name(), userId, symbol, Timestamp.from(now));
                    return new Candidate(selection(userId, searchId, symbol).orElseThrow(), search.brokerAccountId());
                }).orElseThrow(() -> new IllegalArgumentException("Stock search is unavailable."));
    }

    List<View> find(UUID selectionId) {
        var views = new ArrayList<>(jdbc.query("""
                select result_json from market_intelligence.selected_stock_analysis_view where selection_id = ?
                """, (row, index) -> read(row.getString(1)), selectionId));
        if (views.stream().noneMatch(view -> view.horizon() == Horizon.INTRADAY)) {
            views.addAll(jdbc.query("""
                    select stance, thesis, confirmation, risk, model, generated_at
                    from market_intelligence.selected_stock_ai_analysis where selection_id = ? and stage = 'STAGE_1'
                    """, (row, index) -> new View(Horizon.INTRADAY, Status.PARTIAL, legacyAction(row.getString(1)),
                    row.getString(2), row.getString(3), row.getString(4), row.getString(5),
                    row.getTimestamp(6).toInstant(), null, null, null, null, null, List.of(),
                    List.of("Saved before detailed horizon views were available."), List.of(), null, null, null), selectionId));
        }
        return List.copyOf(views);
    }

    boolean allowsIntradayList(UUID selectionId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select coalesce((
                    select result_json->>'status' <> 'EVIDENCE_ONLY' and result_json->>'action' <> 'UNAVAILABLE'
                    from market_intelligence.selected_stock_analysis_view
                    where selection_id = ? and horizon = 'INTRADAY'
                ), true)
                """, Boolean.class, selectionId));
        // Selections created before horizon views still require the original Stage-1 row in the list store.
    }

    void save(UUID selectionId, View view) {
        try {
            jdbc.update("""
                    insert into market_intelligence.selected_stock_analysis_view as current_view
                      (selection_id, horizon, generated_at, result_json)
                    values (?, ?, ?, ?::jsonb)
                    on conflict (selection_id, horizon) do update
                      set generated_at = excluded.generated_at, result_json = excluded.result_json
                    where current_view.generated_at <= excluded.generated_at
                    """, selectionId, view.horizon().name(), Timestamp.from(view.generatedAt()), json.writeValueAsString(view));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Analysis view could not be saved.", failure);
        }
    }

    private View read(String value) {
        try {
            return json.readValue(value, View.class);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Saved analysis view could not be read.", failure);
        }
    }

    private static Action legacyAction(String stance) {
        return switch (stance.toUpperCase(Locale.ROOT)) {
            case "INSUFFICIENT_EVIDENCE" -> Action.INSUFFICIENT_DATA;
            case "NO_TRADE" -> Action.NO_TRADE;
            case "UNAVAILABLE" -> Action.UNAVAILABLE;
            default -> Action.WAIT;
        };
    }

    record Candidate(UUID selectionId, String brokerAccountId) { }
    private record Search(SearchEvidenceCategory category, String brokerAccountId) { }
}
