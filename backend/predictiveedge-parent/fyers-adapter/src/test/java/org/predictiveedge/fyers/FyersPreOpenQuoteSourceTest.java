package org.predictiveedge.fyers;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.predictiveedge.chart.application.PreOpenQuoteSource.PreOpenQuote;

class FyersPreOpenQuoteSourceTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);
    private static final long TODAY_EPOCH = 1796860800L;
    private final List<String> requests = new ArrayList<>();

    @Test
    void readsTheAuctionPriceBeforeTheSessionAndTheOpenAfterIt() {
        String body = body(row("M&M", "\"" + TODAY_EPOCH + "\""));
        PreOpenQuote before = source(body).fetch(UUID.randomUUID(), Set.of("M&M"), TODAY, false).getFirst();
        assertThat(before.preOpenPrice()).isEqualByComparingTo("105");
        assertThat(before.auctionVolume()).isEqualTo(400);

        PreOpenQuote after = source(body).fetch(UUID.randomUUID(), Set.of("M&M"), TODAY, true).getFirst();
        assertThat(after.preOpenPrice()).isEqualByComparingTo("103");
        assertThat(after.auctionVolume()).isNull();
        assertThat(after.bid()).isNull();
        assertThat(requests).allMatch(query -> query.equals("symbols=NSE:M&M-EQ"));
    }

    @Test
    void dropsYesterdaysPricesAndRejectedSymbols() {
        String body = body(row("OLD", String.valueOf(TODAY_EPOCH - 86_400)),
                "{\"n\":\"NSE:BAD-EQ\",\"s\":\"error\",\"v\":{\"errmsg\":\"invalid\"}}", row("NEW", String.valueOf(TODAY_EPOCH)));
        assertThat(source(body).fetch(UUID.randomUUID(), Set.of("OLD", "BAD", "NEW"), TODAY, false))
                .extracting(PreOpenQuote::symbol).containsExactly("NEW");
    }

    @Test
    void asksForAtMostFiftySymbolsAtATime() {
        Set<String> symbols = IntStream.range(0, 120).mapToObj(index -> "S" + index).collect(Collectors.toSet());
        source(body()).fetch(UUID.randomUUID(), symbols, TODAY, false);
        assertThat(requests).hasSize(3).allMatch(query -> query.split(",").length <= 50);
    }

    private FyersPreOpenQuoteSource source(String body) {
        return new FyersPreOpenQuoteSource(user -> "fixture",
                new FyersHttpClient(new ObjectMapper(), Duration.ofSeconds(1), request -> {
                    requests.add(URLDecoder.decode(request.uri().getRawQuery(), StandardCharsets.UTF_8));
                    return new FyersTransport.Response(200, body);
                }));
    }

    private static String body(String... rows) { return "{\"s\":\"ok\",\"d\":[" + String.join(",", rows) + "]}"; }

    private static String row(String symbol, String time) {
        return "{\"n\":\"NSE:" + symbol + "-EQ\",\"s\":\"ok\",\"v\":{\"lp\":105,\"open_price\":103,\"prev_close_price\":100,"
                + "\"volume\":400,\"bid\":104.9,\"ask\":105.1,\"tt\":" + time + "}}";
    }
}
