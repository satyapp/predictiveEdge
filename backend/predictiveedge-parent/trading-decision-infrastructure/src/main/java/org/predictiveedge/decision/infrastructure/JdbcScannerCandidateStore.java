package org.predictiveedge.decision.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.predictiveedge.decision.application.ScannerCandidatePort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

/**
 * Reads the screener memberships recorded by searches for one symbol. Every search result table is keyed by
 * search and symbol, and each row is joined back to its search so that only rows known at the cutoff are used.
 */
public final class JdbcScannerCandidateStore implements ScannerCandidatePort {
    /**
     * Screener category to the table holding its rows. Each table has search_id, symbol and screen_rank. The pre-open
     * table was renamed by V019 and keeps those columns, so it is read under its current name.
     */
    private static final Map<String, String> CATEGORY_TABLES = categoryTables();

    private final JdbcTemplate jdbc;

    public JdbcScannerCandidateStore(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "JDBC template is required");
    }

    @Override
    public Optional<CandidateEvidence> findLatest(UUID userId, String symbol, LocalDate tradingDate, Instant cutoff) {
        Objects.requireNonNull(userId, "User id is required");
        Objects.requireNonNull(symbol, "Symbol is required");
        Objects.requireNonNull(tradingDate, "Trading date is required");
        Objects.requireNonNull(cutoff, "Cutoff is required");
        String normalizedSymbol = symbol.trim().toUpperCase();

        List<Object> arguments = new ArrayList<>();
        List<String> branches = new ArrayList<>();
        for (Map.Entry<String, String> entry : CATEGORY_TABLES.entrySet()) {
            branches.add("select '" + entry.getKey() + "' as category, search_id, screen_rank"
                    + " from " + entry.getValue() + " where symbol = ?");
            arguments.add(normalizedSymbol);
        }
        arguments.add(userId);
        arguments.add(tradingDate);
        arguments.add(Timestamp.from(cutoff));

        String sql = """
                select r.search_id::text as search_id, s.category, s.screen_rank, r.searched_at
                from market_intelligence.search_result r
                join (%s) s on s.search_id = r.search_id and s.category = r.category
                where r.user_id = ? and r.trading_date = ? and r.searched_at <= ?
                order by r.searched_at desc, s.category, s.screen_rank
                """.formatted(String.join(" union all ", branches));

        ResultSetExtractor<List<Membership>> extractor = result -> {
            List<Membership> memberships = new ArrayList<>();
            while (result.next()) {
                memberships.add(new Membership(result.getString("search_id"), result.getString("category"),
                        result.getInt("screen_rank"), result.getTimestamp("searched_at").toInstant()));
            }
            return memberships;
        };
        List<Membership> memberships = jdbc.query(sql, extractor, arguments.toArray());
        if (memberships == null || memberships.isEmpty()) return Optional.empty();
        return Optional.of(new CandidateEvidence(normalizedSymbol, tradingDate, memberships));
    }

    private static Map<String, String> categoryTables() {
        Map<String, String> tables = new LinkedHashMap<>();
        tables.put("TOP_GAINERS", "market_intelligence.search_result_stock_top_gainers");
        tables.put("TOP_LOSERS", "market_intelligence.search_result_stock_top_losers");
        tables.put("MOST_ACTIVE_BY_VOLUME", "market_intelligence.search_result_stock_most_active_by_volume");
        tables.put("MOST_ACTIVE_BY_VALUE", "market_intelligence.search_result_stock_most_active_by_value");
        tables.put("WEEK_52_HIGH", "market_intelligence.search_result_stock_week_52_high");
        tables.put("WEEK_52_LOW", "market_intelligence.search_result_stock_week_52_low");
        tables.put("NEAR_WEEK_52_HIGH", "market_intelligence.search_result_stock_near_week_52_high");
        tables.put("NEAR_WEEK_52_LOW", "market_intelligence.search_result_stock_near_week_52_low");
        tables.put("INTRADAY_SURGE", "market_intelligence.search_result_stock_intraday_surge");
        tables.put("INTRADAY_FALL", "market_intelligence.search_result_stock_intraday_fall");
        tables.put("GAP_UP", "market_intelligence.search_result_stock_gap_up");
        tables.put("GAP_DOWN", "market_intelligence.search_result_stock_gap_down");
        tables.put("UPPER_CIRCUIT", "market_intelligence.search_result_stock_upper_circuit");
        tables.put("LOWER_CIRCUIT", "market_intelligence.search_result_stock_lower_circuit");
        tables.put("VOLUME_GAINERS", "market_intelligence.search_result_stock_volume_gainers");
        tables.put("FRESH_BREAKOUTS", "market_intelligence.search_result_stock_fresh_breakouts");
        tables.put("NEAR_BREAKOUTS", "market_intelligence.search_result_stock_near_breakouts");
        tables.put("TECHNICAL_CROSSOVERS", "market_intelligence.search_result_stock_technical_crossovers");
        tables.put("PRE_OPEN", "market_intelligence.search_result_pre_open");
        return Collections.unmodifiableMap(tables);
    }
}
