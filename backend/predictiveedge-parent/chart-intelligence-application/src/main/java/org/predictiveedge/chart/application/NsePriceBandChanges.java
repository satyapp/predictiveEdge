package org.predictiveedge.chart.application;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Stores the NSE "Price Band Changes" report (eq_band_changes_DDMMYYYY.csv) that a user uploads for the date the new
 * bands take effect. A band change says how far a stock may move that day, never which way.
 */
public final class NsePriceBandChanges {
    /** Only the normal equity series is traded intraday. BE and ST are trade-for-trade, SM is the SME segment. */
    public static final String INTRADAY_SERIES = "EQ";
    private static final List<String> COLUMNS = List.of("SYMBOL", "SERIES", "SECURITY NAME", "FROM", "TO");
    private static final BigDecimal WIDE_BAND = BigDecimal.valueOf(20);
    private static final BigDecimal MEDIUM_BAND = BigDecimal.valueOf(10);
    private static final BigDecimal SHARP_CUT = BigDecimal.valueOf(4);

    private final Store store;
    private final Clock clock;

    public NsePriceBandChanges(Store store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public enum ChangeType { RELAXATION, RESTRICTION }

    /**
     * PredictiveEdge's screening priority, not information from NSE. A wider band is an opportunity to screen; a
     * narrower one is a circuit risk.
     */
    public enum Priority { HIGH, MEDIUM, LOW, RISK_ALERT, HIGH_RISK_ALERT }

    /** One revised band. The percentages are the permitted move either side of the previous close. */
    public record BandChange(String symbol, String series, String securityName, BigDecimal fromPercent,
            BigDecimal toPercent, ChangeType changeType, BigDecimal changePercentagePoints, Priority priority,
            boolean intradaySeries) {

        public static BandChange of(String symbol, String series, String securityName, BigDecimal fromPercent,
                BigDecimal toPercent) {
            if (fromPercent.signum() <= 0 || toPercent.signum() <= 0)
                throw new IllegalArgumentException("Price bands must be positive");
            int direction = toPercent.compareTo(fromPercent);
            if (direction == 0) throw new IllegalArgumentException("The old and new price bands are the same");
            ChangeType type = direction > 0 ? ChangeType.RELAXATION : ChangeType.RESTRICTION;
            return new BandChange(symbol, series, securityName, fromPercent, toPercent, type,
                    toPercent.subtract(fromPercent).stripTrailingZeros(), priority(type, fromPercent, toPercent),
                    INTRADAY_SERIES.equals(series));
        }

        /** 5 to 20 is high, 5 to 10 medium, 2 to 5 low; a cut to a quarter or less is a high risk alert. */
        private static Priority priority(ChangeType type, BigDecimal from, BigDecimal to) {
            if (type == ChangeType.RESTRICTION)
                return to.multiply(SHARP_CUT).compareTo(from) <= 0 ? Priority.HIGH_RISK_ALERT : Priority.RISK_ALERT;
            if (to.compareTo(WIDE_BAND) >= 0) return Priority.HIGH;
            return to.compareTo(MEDIUM_BAND) >= 0 ? Priority.MEDIUM : Priority.LOW;
        }
    }

    public record DailyChanges(LocalDate effectiveDate, List<BandChange> changes, Instant uploadedAt) {
        public DailyChanges {
            changes = List.copyOf(changes);
        }

        /** The change for an intraday (EQ series) stock, if its band was revised. */
        public Optional<BandChange> intraday(String symbol) {
            return changes.stream().filter(change -> change.intradaySeries() && change.symbol().equals(symbol))
                    .findFirst();
        }
    }

    public DailyChanges upload(UUID userId, LocalDate effectiveDate, String csv) {
        var rows = MarketScreenCsvRows.parse(csv, "NSE price band CSV");
        if (rows.isEmpty()) throw new IllegalArgumentException("NSE price band CSV is empty.");
        var header = rows.getFirst().stream().map(value -> value.strip().toUpperCase(Locale.ROOT)).toList();
        int[] columns = COLUMNS.stream().mapToInt(header::indexOf).toArray();
        for (int column : columns)
            if (column < 0) throw new IllegalArgumentException(
                    "Upload the NSE Price Band Changes CSV with Symbol, Series, Security Name, From and To columns.");
        // A symbol appears once per series, so the key keeps both.
        var changes = new LinkedHashMap<String, BandChange>();
        for (int index = 1; index < rows.size(); index++) {
            List<String> row = rows.get(index);
            if (row.stream().allMatch(String::isBlank)) continue;
            String line = "NSE price band CSV row " + (index + 1);
            if (row.size() != header.size()) throw new IllegalArgumentException(line + " has an invalid column count.");
            String symbol = row.get(columns[0]).strip().toUpperCase(Locale.ROOT);
            String series = row.get(columns[1]).strip().toUpperCase(Locale.ROOT);
            if (!symbol.matches("[A-Z0-9&._-]{1,32}")) throw new IllegalArgumentException(line + " has an invalid NSE symbol.");
            if (!series.matches("[A-Z0-9]{1,4}")) throw new IllegalArgumentException(line + " has an invalid series.");
            try {
                changes.put(symbol + ":" + series, BandChange.of(symbol, series, row.get(columns[2]).strip(),
                        percent(row.get(columns[3])), percent(row.get(columns[4]))));
            } catch (IllegalArgumentException failure) {
                throw new IllegalArgumentException(line + ": " + failure.getMessage() + ".", failure);
            }
        }
        if (changes.isEmpty()) throw new IllegalArgumentException("NSE price band CSV contains no band changes.");
        var loaded = new DailyChanges(effectiveDate, new ArrayList<>(changes.values()), clock.instant());
        store.save(userId, loaded);
        return loaded;
    }

    /** The report for exactly this date. An older report is never used, because it describes another day's bands. */
    public Optional<DailyChanges> find(UUID userId, LocalDate effectiveDate) {
        return store.find(userId, effectiveDate);
    }

    private static BigDecimal percent(String value) {
        try {
            return new BigDecimal(value.strip().replace("%", ""));
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("The price band \"" + value.strip() + "\" is not a number", failure);
        }
    }

    public interface Store {
        void save(UUID userId, DailyChanges changes);
        Optional<DailyChanges> find(UUID userId, LocalDate effectiveDate);
    }
}
