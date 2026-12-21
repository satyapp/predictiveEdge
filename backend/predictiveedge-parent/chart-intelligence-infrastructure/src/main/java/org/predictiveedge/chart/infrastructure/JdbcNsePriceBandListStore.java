package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Optional;
import java.util.UUID;
import org.predictiveedge.chart.application.NsePriceBandList;
import org.springframework.jdbc.core.JdbcTemplate;

/** Saves each EQ stock's band as a JSON object; a stock without a fixed band is saved as null. */
final class JdbcNsePriceBandListStore implements NsePriceBandList.Store {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    JdbcNsePriceBandListStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public void save(UUID userId, NsePriceBandList.DailyList list) {
        var bands = json.createObjectNode();
        list.bands().forEach(bands::put);
        list.noBand().forEach(bands::putNull);
        jdbc.update("""
                insert into market_intelligence.nse_price_band_lists (user_id, effective_date, bands, uploaded_at)
                values (?, ?, ?::jsonb, ?)
                on conflict (user_id, effective_date) do update
                set bands = excluded.bands, uploaded_at = excluded.uploaded_at
                """, userId, list.effectiveDate(), bands.toString(), Timestamp.from(list.uploadedAt()));
    }

    @Override
    public Optional<NsePriceBandList.DailyList> find(UUID userId, LocalDate effectiveDate) {
        return jdbc.query("""
                select effective_date, bands::text as bands, uploaded_at
                from market_intelligence.nse_price_band_lists where user_id = ? and effective_date = ?
                """, (row, index) -> list(row.getObject("effective_date", LocalDate.class), row.getString("bands"),
                        row.getTimestamp("uploaded_at")), userId, effectiveDate).stream().findFirst();
    }

    private NsePriceBandList.DailyList list(LocalDate date, String saved, Timestamp uploadedAt) {
        try {
            var bands = new HashMap<String, BigDecimal>();
            var noBand = new HashSet<String>();
            json.readTree(saved).fields().forEachRemaining(entry -> {
                if (entry.getValue().isNull()) noBand.add(entry.getKey());
                else bands.put(entry.getKey(), entry.getValue().decimalValue());
            });
            return new NsePriceBandList.DailyList(date, bands, noBand, uploadedAt.toInstant());
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("The saved NSE price band list is invalid", failure);
        }
    }
}
