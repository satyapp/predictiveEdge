package org.predictiveedge.chart.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.predictiveedge.chart.application.IntradayQuoteSource;
import org.predictiveedge.chart.application.NsePriceBandChanges.BandChange;
import org.predictiveedge.chart.application.PreOpenScalp.CircuitLimits;
import org.predictiveedge.chart.application.PreOpenScalp.Direction;
import org.predictiveedge.chart.application.PreOpenScalp.FiveMinuteCandle;
import org.predictiveedge.chart.application.PreOpenScalp.IntradayCandle;
import org.predictiveedge.chart.application.PreOpenScalp.Mover;
import org.predictiveedge.chart.application.PreOpenScalp.PreviousSession;
import org.predictiveedge.chart.application.PreOpenScalp.SelectedStock;
import org.predictiveedge.chart.application.PreOpenScalp.SessionCandles;
import org.predictiveedge.chart.application.PreOpenScalp.SessionSummary;
import org.predictiveedge.chart.application.PreOpenScalp.Side;
import org.predictiveedge.chart.application.PreOpenScalp.StockContext;
import org.predictiveedge.chart.application.PreOpenScalp.TodayData;
import org.predictiveedge.chart.domain.PreOpenAuctionDetail;

class PreOpenScalpAgentsTest {
    private final ObjectMapper json = new ObjectMapper();
    private final CapturingTransport transport = new CapturingTransport();

    @Test
    void levelOneEnforcesTheGainerAndLoserSplitInTheOutputFormat() {
        transport.answer = """
                {"gainers":[{"symbol":"UP","analysis":"Gap 5.00%.","bias":"LONG","score":140}],
                 "losers":[{"symbol":"DOWN","analysis":"Gap -5.00%.","bias":"SHORT","score":60}]}
                """;
        var widened = BandChange.of("DOWN", "EQ", "Down", new BigDecimal("5"), new BigDecimal("20"));
        var selections = new OllamaPreOpenLevelOne(json, transport, "qwen3:8b")
                .select(List.of(mover("UP", Side.GAINER, 200_000L, null)), 1,
                        List.of(mover("DOWN", Side.LOSER, null, widened)), 1);

        assertThat(selections).extracting(value -> value.bias()).containsExactly(Direction.LONG, Direction.SHORT);
        assertThat(selections.getFirst().score()).isEqualTo(100);
        JsonNode losers = transport.schema.path("properties").path("losers");
        assertThat(losers.path("minItems").asInt()).isEqualTo(1);
        assertThat(losers.at("/items/properties/symbol/enum")).containsExactly(json.getNodeFactory().textNode("DOWN"));
        assertThat(transport.prompt).contains("UP,100,105,5,210.0,na,na,na,na,none,na,na,na,na,na,na,na,na\n")
                .contains("DOWN,100,105,5,na,na,na,na,na,5->20,20,na,na,na,na,na,na,na\n");
    }

    @Test
    void levelOneGivesEachStockItsFileRowAndPreviousSession() {
        transport.answer = """
                {"gainers":[{"symbol":"UP","analysis":"Gap 5%.","bias":"LONG","score":70}]}
                """;
        var auction = new PreOpenAuctionDetail(new BigDecimal("100"), new BigDecimal("104.9"), 1200L,
                new BigDecimal("105.1"), 800L, new BigDecimal("105"), 5000L, new BigDecimal("5"), new BigDecimal("5.0000"),
                new BigDecimal("105"), 5000L, null, null, null, null, new BigDecimal("140"), new BigDecimal("70"));
        var previous = new PreviousSession(LocalDate.of(2026, 12, 9), new BigDecimal("98"), new BigDecimal("101.5"),
                new BigDecimal("97"), new BigDecimal("100"), 900_000, new BigDecimal("99.4"), new BigDecimal("99.8"),
                new BigDecimal("97.5"), new BigDecimal("1.25"), new BigDecimal("0.62"));
        var mover = new Mover("UP", Side.GAINER, new BigDecimal("100"), new BigDecimal("105"), new BigDecimal("5.0000"),
                5000L, null, null, null, null, auction, previous);

        new OllamaPreOpenLevelOne(json, transport, "qwen3:8b").select(List.of(mover), 1, List.of(), 0);

        assertThat(transport.prompt).startsWith("Select 1 gainers.\n").doesNotContain("LOSERS")
                .contains("symbol,previousClose,preOpenPrice,percentChange,tradedValueLakh,bidQty,askQty,week52High,"
                        + "week52Low,priceBand,band,prevHigh,prevLow,prevVwap,prev0915High,prev0915Low,prevLastHourPct,"
                        + "prevAvgRange\n")
                .contains("UP,100,105,5,5.3,1200,800,140,70,none,na,101.5,97,99.4,99.8,97.5,1.25,0.62\n");
    }

    @Test
    void levelOneSendsGainersAndLosersAsTwoRequestsAtTheSameTime() {
        var bothStarted = new java.util.concurrent.CountDownLatch(2);
        var prompts = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        StructuredChatCompletionTransport parallel = new StructuredChatCompletionTransport() {
            @Override public String provider() { return "test"; }
            @Override public String complete(String model, String systemPrompt, String userPrompt, ObjectNode schema,
                    int maximumOutputTokens) {
                prompts.add(userPrompt);
                bothStarted.countDown();
                try {
                    // Each request waits for the other one, so this only finishes when both run at the same time.
                    if (!bothStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        throw new AssertionError("The two sides were not sent at the same time");
                } catch (InterruptedException failure) {
                    throw new IllegalStateException(failure);
                }
                return schema.path("properties").has("gainers")
                        ? "{\"gainers\":[{\"symbol\":\"UP\",\"analysis\":\"Gap 5.00%.\",\"bias\":\"LONG\",\"score\":70}]}"
                        : "{\"losers\":[{\"symbol\":\"DOWN\",\"analysis\":\"Gap -5.00%.\",\"bias\":\"SHORT\",\"score\":60}]}";
            }
        };

        var selections = new OllamaPreOpenLevelOne(json, parallel, "qwen3:8b", 2)
                .select(List.of(mover("UP", Side.GAINER, 200_000L, null)), 1,
                        List.of(mover("DOWN", Side.LOSER, null, null)), 1);

        assertThat(selections).extracting(value -> value.symbol()).containsExactly("UP", "DOWN");
        assertThat(prompts).hasSize(2).anyMatch(prompt -> prompt.startsWith("Select 1 gainers.\n")
                        && prompt.contains("UP,") && !prompt.contains("DOWN,"))
                .anyMatch(prompt -> prompt.startsWith("Select 1 losers.\n")
                        && prompt.contains("DOWN,") && !prompt.contains("UP,"));
    }

    @Test
    void levelOneFailsWhenEitherParallelSideFails() {
        StructuredChatCompletionTransport failing = new StructuredChatCompletionTransport() {
            @Override public String provider() { return "test"; }
            @Override public String complete(String model, String systemPrompt, String userPrompt, ObjectNode schema,
                    int maximumOutputTokens) {
                if (schema.path("properties").has("losers")) throw new IllegalStateException("Ollama analysis is unavailable");
                return "{\"gainers\":[{\"symbol\":\"UP\",\"analysis\":\"Gap 5.00%.\",\"bias\":\"LONG\",\"score\":70}]}";
            }
        };

        assertThatThrownBy(() -> new OllamaPreOpenLevelOne(json, failing, "qwen3:8b", 2)
                .select(List.of(mover("UP", Side.GAINER, 200_000L, null)), 1,
                        List.of(mover("DOWN", Side.LOSER, null, null)), 1))
                .isInstanceOf(IllegalStateException.class).hasMessage("Ollama analysis is unavailable");
    }

    @Test
    void levelTwoSendsEveryPreviousDayCandleAndMustConclude() throws Exception {
        transport.answer = """
                {"rationale":"Above the previous high","decision":"LONG","level_one_conflict":"","entry":105.5,"stop_loss":104,"target":108,
                 "conviction":"LOW","trigger":"Trade above 105.5","risk":"Gap fill"}
                """;
        var plan = levelTwo().plan(LocalDate.of(2026, 12, 10), context());

        assertThat(plan.decision()).isEqualTo(Direction.LONG);
        assertThat(plan.entry()).isEqualByComparingTo("105.5");
        assertThat(transport.schema.at("/properties/decision/enum")).extracting(JsonNode::asText)
                .containsExactly("LONG", "SHORT");
        assertThat(transport.schema.at("/properties/entry/type").asText()).isEqualTo("number");
        assertThat(transport.schema.path("required")).hasSize(9);
        JsonNode stock = json.readTree(transport.prompt).path("stock");
        assertThat(stock.at("/previous_session/five_minute_candles/0").toString())
                .isEqualTo("[\"09:15\",99,101,98,100,500]");
        assertThat(stock.at("/previous_session/date").asText()).isEqualTo("2026-12-09");
        assertThat(stock.at("/earlier_sessions/0/date").asText()).isEqualTo("2026-12-08");
        assertThat(stock.at("/earlier_sessions/0/five_minute_candles/0").toString())
                .isEqualTo("[\"09:15\",99,101,98,100,500]");
        assertThat(stock.has("today")).isFalse();
        assertThat(stock.at("/pre_open/price_band/to_percent").asInt()).isEqualTo(10);
        assertThat(stock.at("/pre_open/circuit_limits/upper").decimalValue()).isEqualByComparingTo("110");
        assertThat(stock.at("/pre_open/circuit_limits/band_percent").asInt()).isEqualTo(10);
    }

    @Test
    void levelTwoAddsTodaysQuoteAndCompletedCandlesOnceTheMarketIsOpen() throws Exception {
        transport.answer = """
                {"rationale":"Held the gap","decision":"LONG","level_one_conflict":"","entry":106,"stop_loss":105,"target":108,
                 "conviction":"MEDIUM","trigger":"Trade above 106","risk":"Gap fill"}
                """;
        var quote = new IntradayQuoteSource.LiveQuote(new BigDecimal("105.8"), new BigDecimal("105"),
                new BigDecimal("106.2"), new BigDecimal("104.6"), new BigDecimal("100"), 70_000L, new BigDecimal("105.75"),
                new BigDecimal("105.85"), Instant.parse("2026-12-10T03:47:00Z"));
        var today = new TodayData(1, Instant.parse("2026-12-10T03:47:30Z"), quote, List.of(new IntradayCandle("09:15",
                new BigDecimal("105"), new BigDecimal("106.2"), new BigDecimal("104.6"), new BigDecimal("105.9"), 40_000)));
        var base = context();
        var open = new StockContext(base.stock(), base.previousSession(), base.previousVwap(), base.previousWindowHigh(),
                base.previousWindowLow(), base.averageFiveMinuteRange(), base.previousCandles(), base.earlierSessions(),
                base.circuitLimits(), today);

        levelTwo().plan(LocalDate.of(2026, 12, 10), open);

        JsonNode stock = json.readTree(transport.prompt).path("stock");
        assertThat(stock.at("/today/candle_minutes").asInt()).isEqualTo(1);
        assertThat(stock.at("/today/quote/last_price").decimalValue()).isEqualByComparingTo("105.8");
        assertThat(stock.at("/today/completed_candles/0").toString())
                .isEqualTo("[\"09:15\",105,106.2,104.6,105.9,40000]");
    }

    @Test
    void rejectsAnIncompleteLevelTwoPlan() {
        transport.answer = "{\"decision\":\"LONG\"}";
        assertThatThrownBy(() -> levelTwo().plan(LocalDate.of(2026, 12, 10), context()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("invalid Level 2 plan");
    }

    private OpenRouterPreOpenLevelTwo levelTwo() {
        return new OpenRouterPreOpenLevelTwo(json, () -> transport, "anthropic/claude-haiku-5.5");
    }

    private static Mover mover(String symbol, Side side, Long volume, BandChange band) {
        return new Mover(symbol, side, new BigDecimal("100"), new BigDecimal("105"), new BigDecimal("5.00"), volume,
                null, null, band, band == null ? null : band.toPercent());
    }

    private static StockContext context() {
        BigDecimal hundred = new BigDecimal("100");
        var band = BandChange.of("UP", "EQ", "Up", new BigDecimal("5"), new BigDecimal("10"));
        return new StockContext(new SelectedStock(1, mover("UP", Side.GAINER, null, band), Direction.LONG, 80, "Gap"),
                session(9), hundred, hundred, hundred, hundred, List.of(new FiveMinuteCandle("09:15",
                        new BigDecimal("99"), new BigDecimal("101"), new BigDecimal("98"), hundred, 500)),
                List.of(new SessionCandles(session(8), List.of(new FiveMinuteCandle("09:15", new BigDecimal("99"),
                        new BigDecimal("101"), new BigDecimal("98"), hundred, 500)))),
                new CircuitLimits(BigDecimal.TEN, new BigDecimal("90"), new BigDecimal("110")), null);
    }

    private static SessionSummary session(int day) {
        BigDecimal hundred = new BigDecimal("100");
        return new SessionSummary(LocalDate.of(2026, 12, day), hundred, hundred, hundred, hundred, 500);
    }

    private static final class CapturingTransport implements StructuredChatCompletionTransport {
        private String answer;
        private String prompt;
        private ObjectNode schema;

        @Override public String provider() { return "test"; }
        @Override public String complete(String model, String systemPrompt, String userPrompt, ObjectNode schema,
                int maximumOutputTokens) {
            this.prompt = userPrompt;
            this.schema = schema;
            return answer;
        }
    }
}
