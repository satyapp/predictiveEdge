package org.predictiveedge.chart.application;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Reads a live quote of an NSE EQ stock during the trading session. */
public interface IntradayQuoteSource {
    /** Empty when the broker has no quote for the stock today. */
    Optional<LiveQuote> quote(UUID userId, String symbol);

    /** Any price, the volume, bid and ask are null when the broker did not report them. */
    record LiveQuote(BigDecimal lastPrice, BigDecimal open, BigDecimal high, BigDecimal low,
            BigDecimal previousClose, Long volume, BigDecimal bid, BigDecimal ask, Instant at) { }
}
