package org.predictiveedge.chart.application;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Reads today's pre-open auction price for NSE cash equities. */
@FunctionalInterface
public interface PreOpenQuoteSource {
    /**
     * Returns one quote per symbol that has a pre-open price for {@code tradingDate}. Symbols without one are omitted.
     *
     * @param sessionOpen true once continuous trading has started. The auction price is then the day's open, and the
     *                    day's volume and current bid and ask are omitted because they are not pre-open data.
     */
    List<PreOpenQuote> fetch(UUID userId, Set<String> symbols, LocalDate tradingDate, boolean sessionOpen);

    /** Volume, bid and ask are null when the source did not report a pre-open value. */
    record PreOpenQuote(String symbol, BigDecimal previousClose, BigDecimal preOpenPrice, Long auctionVolume,
            BigDecimal bid, BigDecimal ask) {
        public PreOpenQuote {
            if (symbol == null || symbol.isBlank()) throw new IllegalArgumentException("Symbol is required");
            Objects.requireNonNull(previousClose, "Previous close is required");
            Objects.requireNonNull(preOpenPrice, "Pre-open price is required");
            if (previousClose.signum() <= 0 || preOpenPrice.signum() <= 0)
                throw new IllegalArgumentException("Pre-open prices must be positive");
        }
    }
}
