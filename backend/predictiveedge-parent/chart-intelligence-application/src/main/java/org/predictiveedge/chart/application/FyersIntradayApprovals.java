package org.predictiveedge.chart.application;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Stores the user-uploaded FYERS cash equity approval list for each trading date. */
public final class FyersIntradayApprovals {
    private final Store store;
    private final Clock clock;

    public FyersIntradayApprovals(Store store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public DailyList upload(UUID userId, LocalDate tradingDate, String csv) {
        var rows = MarketScreenCsvRows.parse(csv, "FYERS intraday CSV");
        if (rows.isEmpty()) throw new IllegalArgumentException("FYERS intraday CSV is empty.");
        var header = rows.getFirst().stream().map(value -> value.strip().toUpperCase(Locale.ROOT)).toList();
        int symbolColumn = header.indexOf("SYMBOL");
        if (symbolColumn < 0 || !header.contains("INTRADAY LEVERAGE")) {
            throw new IllegalArgumentException("Upload the FYERS Intraday Approved Securities CSV with Symbol and Intraday Leverage columns.");
        }
        var symbols = new LinkedHashSet<String>();
        for (int index = 1; index < rows.size(); index++) {
            List<String> row = rows.get(index);
            if (row.size() != header.size()) {
                throw new IllegalArgumentException("FYERS intraday CSV row " + (index + 1) + " has an invalid column count.");
            }
            String symbol = row.get(symbolColumn).strip().toUpperCase(Locale.ROOT);
            if (symbol.startsWith("NSE:") && symbol.endsWith("-EQ")) {
                symbol = symbol.substring(4, symbol.length() - 3);
            }
            if (!symbol.matches("[A-Z0-9&._-]{1,32}")) {
                throw new IllegalArgumentException("FYERS intraday CSV row " + (index + 1) + " has an invalid NSE symbol.");
            }
            symbols.add(symbol);
        }
        if (symbols.isEmpty()) throw new IllegalArgumentException("FYERS intraday CSV contains no approved symbols.");
        var loaded = new DailyList(tradingDate, symbols, clock.instant());
        store.save(userId, loaded);
        return loaded;
    }

    public Optional<DailyList> findLatestOnOrBefore(UUID userId, LocalDate tradingDate) {
        return store.findLatestOnOrBefore(userId, tradingDate);
    }

    public interface Store {
        void save(UUID userId, DailyList list);
        Optional<DailyList> findLatestOnOrBefore(UUID userId, LocalDate tradingDate);
    }

    public record DailyList(LocalDate tradingDate, Set<String> symbols, Instant uploadedAt) {
        public DailyList {
            symbols = Set.copyOf(symbols);
        }
    }
}
