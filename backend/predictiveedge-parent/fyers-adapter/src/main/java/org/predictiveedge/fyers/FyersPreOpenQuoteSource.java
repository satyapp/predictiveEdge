package org.predictiveedge.fyers;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.predictiveedge.chart.application.PreOpenQuoteSource;

/** Reads pre-open auction prices from FYERS quotes, which accept up to 50 symbols per request. */
final class FyersPreOpenQuoteSource implements PreOpenQuoteSource {
    private static final int SYMBOLS_PER_REQUEST = 50;
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    private final Function<UUID, String> authorization;
    private final FyersHttpClient client;

    FyersPreOpenQuoteSource(Function<UUID, String> authorization, FyersHttpClient client) {
        this.authorization = Objects.requireNonNull(authorization);
        this.client = Objects.requireNonNull(client);
    }

    @Override
    public List<PreOpenQuote> fetch(UUID userId, Set<String> symbols, LocalDate tradingDate, boolean sessionOpen) {
        String auth = authorization.apply(userId);
        List<String> ordered = symbols.stream().sorted().toList();
        var quotes = new ArrayList<PreOpenQuote>();
        for (int from = 0; from < ordered.size(); from += SYMBOLS_PER_REQUEST) {
            var requested = ordered.subList(from, Math.min(from + SYMBOLS_PER_REQUEST, ordered.size()));
            JsonNode response = client.quotes(auth, String.join(",",
                    requested.stream().map(symbol -> "NSE:" + symbol + "-EQ").toList()));
            for (JsonNode row : response.path("d")) {
                PreOpenQuote quote = quote(row, tradingDate, sessionOpen);
                if (quote != null && requested.contains(quote.symbol())) quotes.add(quote);
            }
        }
        return List.copyOf(quotes);
    }

    /** Returns null when FYERS rejected the symbol or has no price for the trading date yet. */
    private static PreOpenQuote quote(JsonNode row, LocalDate tradingDate, boolean sessionOpen) {
        String name = row.path("n").asText().toUpperCase(Locale.ROOT);
        JsonNode value = row.path("v");
        if (!name.startsWith("NSE:") || !name.endsWith("-EQ") || !tradingDate.equals(quoteDate(value.path("tt"))))
            return null;
        BigDecimal previousClose = positive(value.path("prev_close_price"));
        // Once trading starts, the last price moves on and only the day's open still holds the auction price.
        BigDecimal price = positive(value.path(sessionOpen ? "open_price" : "lp"));
        if (previousClose == null || price == null) return null;
        return new PreOpenQuote(name.substring(4, name.length() - 3), previousClose, price,
                sessionOpen || !value.hasNonNull("volume") ? null : value.path("volume").asLong(),
                sessionOpen ? null : positive(value.path("bid")), sessionOpen ? null : positive(value.path("ask")));
    }

    /** FYERS sends the quote's day as epoch seconds, as either a number or text. */
    private static LocalDate quoteDate(JsonNode value) {
        long seconds = value.asLong(0);
        return seconds <= 0 ? null : LocalDate.ofInstant(Instant.ofEpochSecond(seconds), MARKET_ZONE);
    }

    private static BigDecimal positive(JsonNode value) {
        try {
            BigDecimal number = new BigDecimal(value.asText());
            return number.signum() > 0 ? number : null;
        } catch (NumberFormatException missing) {
            return null;
        }
    }
}
