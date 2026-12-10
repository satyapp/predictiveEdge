package org.predictiveedge.fyers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.predictiveedge.chart.application.LiveMarketScreenSource.FetchRequest;
import org.predictiveedge.chart.domain.MarketScreenObservation;
import org.predictiveedge.chart.domain.MarketScreenType;

class FyersLiveMarketScreenSourceTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void filtersBeforeLimitingOrFetchingQuotes() {
        var connections = mock(FyersConnectionService.class);
        UUID user = UUID.randomUUID();
        when(connections.authorization(user)).thenReturn("fixture");
        var client = new FyersHttpClient(json, Duration.ofSeconds(1), request -> {
            assertThat(request.uri().getRawQuery()).contains("NSE%3AINFY-EQ").doesNotContain("SBIN");
            return new FyersTransport.Response(200, """
                    {"s":"ok","d":[{"n":"NSE:INFY-EQ","v":{"lp":100,"volume":40,"open_price":99,
                    "high_price":101,"low_price":98,"prev_close_price":99,"chp":1}}]}
                    """);
        });
        var source = new FyersLiveMarketScreenSource(connections, client, json, Clock.systemUTC(), null);
        var request = new FetchRequest(user, MarketScreenType.INTRADAY_OPPORTUNITY, "CUSTOM",
                "", "", 1, "SBIN,INFY", Set.of("INFY"));
        assertThat(source.fetch(request).observations()).extracting(MarketScreenObservation::symbol).containsExactly("INFY");
    }

    @Test
    void selectsTheScreenerEntryInsteadOfAParentConfigurationId() throws Exception {
        var config = json.readTree("""
                {
                  "s":"ok",
                  "data":{
                    "id":"configuration",
                    "screeners_standard":[
                      {
                        "id":"top_gainers",
                        "name":"Top Gainers",
                        "category":"Intraday Screeners",
                        "description":"Stocks with the biggest price increases",
                        "supported_params":["fields","universe","timeframe"],
                        "allowed_timeframes":["t0","c1_week"]
                      },
                      {"id":"top_losers","name":"Top Losers","category":"Intraday Screeners"}
                    ]
                  }
                }
                """);

        var selected = FyersLiveMarketScreenSource.findConfiguredEntry(
                config.path("data").path("screeners_standard"), List.of("top gainers", "gainers"));

        assertThat(selected.path("id").asText()).isEqualTo("top_gainers");
    }

    @Test
    void selectsTheRequestedUniverseFromTheUniverseArray() throws Exception {
        var config = json.readTree("""
                {"data":{"universes":[
                  {"id":"iw001","name":"Nifty 50"},
                  {"id":"iw010","name":"Nifty 500"},
                  {"id":"cs001","name":"All Stocks"}
                ]}}
                """);

        var selected = FyersLiveMarketScreenSource.findConfiguredEntry(
                config.path("data").path("universes"), List.of("nifty 500"));

        assertThat(selected.path("id").asText()).isEqualTo("iw010");
    }
}
