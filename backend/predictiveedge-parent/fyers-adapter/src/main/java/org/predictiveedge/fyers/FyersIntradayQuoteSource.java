package org.predictiveedge.fyers;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.predictiveedge.chart.application.IntradayQuoteSource;

/** Reads the live quote of one NSE EQ stock from FYERS quotes. */
final class FyersIntradayQuoteSource implements IntradayQuoteSource {
    private final Function<UUID, String> authorization;
    private final FyersHttpClient client;

    FyersIntradayQuoteSource(Function<UUID, String> authorization, FyersHttpClient client) {
        this.authorization = Objects.requireNonNull(authorization);
        this.client = Objects.requireNonNull(client);
    }

    @Override
    public Optional<LiveQuote> quote(UUID userId, String symbol) {
        String name = "NSE:" + symbol.trim().toUpperCase(Locale.ROOT) + "-EQ";
        for (JsonNode row : client.quotes(authorization.apply(userId), name).path("d")) {
            if (!name.equalsIgnoreCase(row.path("n").asText())) continue;
            JsonNode value = row.path("v");
            BigDecimal last = positive(value.path("lp"));
            if (last == null) return Optional.empty();
            long seconds = value.path("tt").asLong(0);
            return Optional.of(new LiveQuote(last, positive(value.path("open_price")), positive(value.path("high_price")),
                    positive(value.path("low_price")), positive(value.path("prev_close_price")),
                    value.hasNonNull("volume") ? value.path("volume").asLong() : null, positive(value.path("bid")),
                    positive(value.path("ask")), seconds > 0 ? Instant.ofEpochSecond(seconds) : null));
        }
        return Optional.empty();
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
