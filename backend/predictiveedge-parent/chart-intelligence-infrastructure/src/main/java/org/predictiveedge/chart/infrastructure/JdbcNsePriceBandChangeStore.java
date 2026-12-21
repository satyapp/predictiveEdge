package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;
import org.predictiveedge.chart.application.NsePriceBandChanges;
import org.predictiveedge.chart.application.NsePriceBandChanges.BandChange;
import org.springframework.jdbc.core.JdbcTemplate;

/** Saves only what NSE reported. The change type and priority are worked out again on reading. */
final class JdbcNsePriceBandChangeStore implements NsePriceBandChanges.Store {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    JdbcNsePriceBandChangeStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public void save(UUID userId, NsePriceBandChanges.DailyChanges changes) {
        var rows = json.createArrayNode();
        changes.changes().forEach(change -> rows.addObject().put("symbol", change.symbol())
                .put("series", change.series()).put("securityName", change.securityName())
                .put("fromPercent", change.fromPercent()).put("toPercent", change.toPercent()));
        jdbc.update("""
                insert into market_intelligence.nse_price_band_changes (user_id, effective_date, changes, uploaded_at)
                values (?, ?, ?::jsonb, ?)
                on conflict (user_id, effective_date) do update
                set changes = excluded.changes, uploaded_at = excluded.uploaded_at
                """, userId, changes.effectiveDate(), rows.toString(), Timestamp.from(changes.uploadedAt()));
    }

    @Override
    public Optional<NsePriceBandChanges.DailyChanges> find(UUID userId, LocalDate effectiveDate) {
        return jdbc.query("""
                select effective_date, changes::text as changes, uploaded_at
                from market_intelligence.nse_price_band_changes where user_id = ? and effective_date = ?
                """, (row, index) -> new NsePriceBandChanges.DailyChanges(
                        row.getObject("effective_date", LocalDate.class), changes(row.getString("changes")),
                        row.getTimestamp("uploaded_at").toInstant()), userId, effectiveDate).stream().findFirst();
    }

    private ArrayList<BandChange> changes(String saved) {
        try {
            var changes = new ArrayList<BandChange>();
            for (JsonNode row : json.readTree(saved))
                changes.add(BandChange.of(row.path("symbol").asText(), row.path("series").asText(),
                        row.path("securityName").asText(), row.path("fromPercent").decimalValue(),
                        row.path("toPercent").decimalValue()));
            return changes;
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("The saved NSE price band report is invalid", failure);
        }
    }
}
