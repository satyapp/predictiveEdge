package org.predictiveedge.chart.application;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Stores NSE's complete price band list (sec_list_DDMMYYYY.csv) for the date it applies to. It gives every stock's
 * band, so circuit limits are known for every scanned stock and not only for the ones whose band changed.
 */
public final class NsePriceBandList {
    private static final List<String> COLUMNS = List.of("SYMBOL", "SERIES", "BAND");

    private final Store store;
    private final Clock clock;

    public NsePriceBandList(Store store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    /**
     * Only the EQ series is kept, because only it is traded intraday.
     *
     * @param bands each stock's band in percent
     * @param noBand stocks NSE lists without a fixed band; their circuit limits are not known from this list
     */
    public record DailyList(LocalDate effectiveDate, Map<String, BigDecimal> bands, Set<String> noBand,
            Instant uploadedAt) {
        public DailyList {
            bands = Map.copyOf(bands);
            noBand = Set.copyOf(noBand);
        }

        public Optional<BigDecimal> band(String symbol) { return Optional.ofNullable(bands.get(symbol)); }

        public Summary summary() { return new Summary(effectiveDate, bands.size(), noBand.size(), uploadedAt); }
    }

    /** What the page shows. The whole list is a few thousand rows, so it is not sent to the browser. */
    public record Summary(LocalDate effectiveDate, int bandedStocks, int noBandStocks, Instant uploadedAt) { }

    public DailyList upload(UUID userId, LocalDate effectiveDate, String csv) {
        var rows = MarketScreenCsvRows.parse(csv, "NSE price band list CSV");
        if (rows.isEmpty()) throw new IllegalArgumentException("NSE price band list CSV is empty.");
        var header = rows.getFirst().stream().map(value -> value.strip().toUpperCase(Locale.ROOT)).toList();
        int[] columns = COLUMNS.stream().mapToInt(header::indexOf).toArray();
        for (int column : columns)
            if (column < 0) throw new IllegalArgumentException(
                    "Upload NSE's complete price band list (sec_list) CSV with Symbol, Series and Band columns.");
        var bands = new HashMap<String, BigDecimal>();
        var noBand = new HashSet<String>();
        for (int index = 1; index < rows.size(); index++) {
            List<String> row = rows.get(index);
            if (row.stream().allMatch(String::isBlank)) continue;
            String line = "NSE price band list CSV row " + (index + 1);
            if (row.size() != header.size()) throw new IllegalArgumentException(line + " has an invalid column count.");
            if (!NsePriceBandChanges.INTRADAY_SERIES.equals(row.get(columns[1]).strip().toUpperCase(Locale.ROOT)))
                continue;
            String symbol = row.get(columns[0]).strip().toUpperCase(Locale.ROOT);
            if (!symbol.matches("[A-Z0-9&._-]{1,32}")) throw new IllegalArgumentException(line + " has an invalid NSE symbol.");
            String band = row.get(columns[2]).strip().replace("%", "");
            if (band.toUpperCase(Locale.ROOT).replace(" ", "").equals("NOBAND")) {
                noBand.add(symbol);
                continue;
            }
            try {
                BigDecimal percent = new BigDecimal(band);
                if (percent.signum() <= 0) throw new NumberFormatException();
                bands.put(symbol, percent);
            } catch (NumberFormatException failure) {
                throw new IllegalArgumentException(line + " has an invalid price band \"" + band + "\".", failure);
            }
        }
        noBand.removeAll(bands.keySet());
        if (bands.isEmpty() && noBand.isEmpty())
            throw new IllegalArgumentException("NSE price band list CSV contains no EQ series stocks.");
        var loaded = new DailyList(effectiveDate, bands, noBand, clock.instant());
        store.save(userId, loaded);
        return loaded;
    }

    /** The list for exactly this date, never an older one. */
    public Optional<DailyList> find(UUID userId, LocalDate effectiveDate) {
        return store.find(userId, effectiveDate);
    }

    public interface Store {
        void save(UUID userId, DailyList list);
        Optional<DailyList> find(UUID userId, LocalDate effectiveDate);
    }
}
