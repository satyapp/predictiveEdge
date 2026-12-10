package org.predictiveedge.chart.infrastructure;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.predictiveedge.chart.application.FyersIntradayApprovals;
import org.springframework.jdbc.core.JdbcTemplate;

final class JdbcFyersIntradayApprovalStore implements FyersIntradayApprovals.Store {
    private final JdbcTemplate jdbc;

    JdbcFyersIntradayApprovalStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void save(UUID userId, FyersIntradayApprovals.DailyList list) {
        jdbc.update("""
                insert into market_intelligence.fyers_intraday_approvals (user_id, trading_date, symbols, uploaded_at)
                values (?, ?, string_to_array(?, ','), ?)
                on conflict (user_id, trading_date) do update
                set symbols = excluded.symbols, uploaded_at = excluded.uploaded_at
                """, userId, list.tradingDate(), String.join(",", list.symbols()), Timestamp.from(list.uploadedAt()));
    }

    @Override
    public Optional<FyersIntradayApprovals.DailyList> findLatestOnOrBefore(UUID userId, LocalDate tradingDate) {
        return jdbc.query("""
                select trading_date, symbols, uploaded_at from market_intelligence.fyers_intraday_approvals
                where user_id = ? and trading_date <= ?
                order by trading_date desc limit 1
                """, (row, index) -> new FyersIntradayApprovals.DailyList(row.getObject("trading_date", LocalDate.class),
                        Set.copyOf(List.of((String[]) row.getArray("symbols").getArray())),
                        row.getTimestamp("uploaded_at").toInstant()), userId, tradingDate).stream().findFirst();
    }
}
