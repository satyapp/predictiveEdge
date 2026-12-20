package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.predictiveedge.chart.application.PreOpenLevelOnePort;
import org.predictiveedge.chart.application.PreOpenScalp.Direction;
import org.predictiveedge.chart.application.PreOpenScalp.Mover;
import org.predictiveedge.chart.application.PreOpenScalp.PreviousSession;
import org.predictiveedge.chart.application.PreOpenScalp.Selection;
import org.predictiveedge.chart.domain.PreOpenAuctionDetail;

/**
 * Level 1 agent for the pre-open scan. It runs on the local Ollama model or on Haiku through OpenRouter, whichever the
 * user chose in Settings, whatever provider Level 1 uses elsewhere.
 */
final class PreOpenLevelOneAgent implements PreOpenLevelOnePort {
    /**
     * A request holds one side of at most 50 stocks, about 60 tokens each, so it needs about 5,000 tokens. A larger
     * context only takes memory, which slows a local model down.
     */
    static final int MAXIMUM_CONTEXT_TOKENS = 8192;
    /** A local model without a GPU writes about ten tokens a second, so the answer has to stay short. */
    private static final int MAXIMUM_OUTPUT_TOKENS = 3072;
    private static final BigDecimal RUPEES_PER_LAKH = BigDecimal.valueOf(100_000);
    private static final String SYSTEM = """
            You are PredictiveEdge's Level 1 pre-open analyst for NSE stocks. You receive the largest gainers and
            losers of today's NSE pre-open session among the stocks the user's broker allows for intraday trading.
            From each list select the strongest candidates for an intraday scalp between 9:15 and 9:45 AM IST, and
            leave out the weakest.

            Each row is the stock's pre-open data and a summary of its previous session. percentChange is NSE's own
            change from the previous close to the pre-open price. bidQty and askQty are the best buy and sell
            quantities when the auction ended. The prev columns describe the previous session: its high, low and VWAP,
            prev0915High and prev0915Low for 9:15 to 9:45 AM, prevLastHourPct for the move from 2:30 PM to the close,
            and prevAvgRange for the average five-minute candle range. "na" means not available.

            Compare the rows with each other before you choose. The rows are sorted by size of move, which is not the
            order of quality:
            - A higher tradedValueLakh than the other rows is better. A very low tradedValueLakh is a reason to leave
              the stock out. When it is "na", compare the stocks on price only.
            - A gap between 1.5 and 6 percent is easier to trade than a gap above 8 percent, which often reverses.
            - A gap that opens beyond the previous high (gainer) or low (loser), in the direction of a strong
              prevLastHourPct, is a cleaner continuation. A gap that stops short of the previous high or low, or runs
              against the previous last hour, more often fades. A pre-open price near week52High or week52Low meets
              old supply or demand.
            - A larger prevAvgRange relative to price leaves room for a 30-minute scalp.
            - priceBand is today's NSE price band revision as old->new percent, or "none" when it did not change.
              It is never a direction. A widened band lets the stock move further and slightly favours it over an
              otherwise equal stock. A narrowed band raises the risk of being stuck at a circuit and counts against
              it. Weigh it lightly, after the move and the tradedValueLakh.
            - band is today's price band in percent, or "na" when the stock has no fixed band or it is unknown. When
              the size of percentChange is close to band, the stock is near its circuit and has little room left to
              move that way, which counts against a trade in that direction.

            bias is the direction you expect in the window: LONG, SHORT or NO_TRADE. A gainer can be SHORT and a loser
            can be LONG when the gap looks stretched.
            score is setup strength from 0 to 100, not a probability. Use the full range and give different stocks
            different scores.
            analysis is one sentence of at most 25 words. It must quote the stock's percentChange and, unless it is
            "na", its tradedValueLakh, and say why the stock was chosen, naming the previous-session level that matters. Mention priceBand only when it is not "none".
            Use only the supplied numbers. Never invent news, prices or levels. Use each symbol once.
            A request can hold only the gainers or only the losers. Then select from that list alone.
            """;

    private final ObjectMapper json;
    private final StructuredChatCompletionTransport transport;
    private final String model;
    /** How many requests Ollama is sent at once. 1 keeps both sides in a single request. */
    private final int parallelRequests;

    PreOpenLevelOneAgent(ObjectMapper json, StructuredChatCompletionTransport transport, String model) {
        this(json, transport, model, 1);
    }

    PreOpenLevelOneAgent(ObjectMapper json, StructuredChatCompletionTransport transport, String model,
            int parallelRequests) {
        this.json = Objects.requireNonNull(json);
        this.transport = Objects.requireNonNull(transport);
        this.model = Objects.requireNonNull(model);
        if (parallelRequests < 1) throw new IllegalArgumentException("Ollama parallel requests must be at least 1");
        this.parallelRequests = parallelRequests;
    }

    @Override public String model() { return transport.provider() + ":" + model; }

    /**
     * With more than one parallel request, the gainers and the losers are sent as two requests at the same time, each
     * on its own virtual thread. A model writes one answer token at a time, so two half-length answers written side by
     * side finish in about half the time of one full answer. On Ollama this needs it to serve two requests at once
     * (OLLAMA_NUM_PARALLEL of 2 or more); otherwise Ollama queues the second request and the run takes as long as before.
     */
    @Override
    public List<Selection> select(List<Mover> gainers, int gainerCount, List<Mover> losers, int loserCount) {
        if (parallelRequests < 2 || gainerCount == 0 || loserCount == 0)
            return request(gainers, gainerCount, losers, loserCount);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<List<Selection>> gainerPicks = threads.submit(() -> request(gainers, gainerCount, List.of(), 0));
            Future<List<Selection>> loserPicks = threads.submit(() -> request(List.of(), 0, losers, loserCount));
            var selections = new ArrayList<Selection>(answer(gainerPicks, loserPicks));
            selections.addAll(answer(loserPicks, gainerPicks));
            return List.copyOf(selections);
        }
    }

    /** Waits for one side. When it fails, the other side is cancelled, because the run fails either way. */
    private static List<Selection> answer(Future<List<Selection>> side, Future<List<Selection>> otherSide) {
        try {
            return side.get();
        } catch (ExecutionException failure) {
            otherSide.cancel(true);
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Ollama Level 1 ranking failed", failure.getCause());
        } catch (InterruptedException failure) {
            otherSide.cancel(true);
            side.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ollama Level 1 ranking was interrupted", failure);
        }
    }

    private List<Selection> request(List<Mover> gainers, int gainerCount, List<Mover> losers, int loserCount) {
        ObjectNode schema = json.createObjectNode().put("type", "object").put("additionalProperties", false);
        ObjectNode properties = schema.putObject("properties");
        var required = schema.putArray("required");
        var wanted = new ArrayList<String>();
        if (gainerCount > 0) wanted.add(gainerCount + " gainers");
        if (loserCount > 0) wanted.add(loserCount + " losers");
        var prompt = new StringBuilder("Select " + String.join(" and ", wanted) + ".\n");
        // Separate lists make the output format enforce the split. With one list, a small model returned only gainers.
        addSide("gainers", gainers, gainerCount, properties, required, prompt);
        addSide("losers", losers, loserCount, properties, required, prompt);
        try {
            JsonNode answer = json.readTree(
                    transport.complete(model, SYSTEM, prompt.toString(), schema, MAXIMUM_OUTPUT_TOKENS));
            var selections = new ArrayList<Selection>();
            answer.path("gainers").forEach(row -> selections.add(selection(row)));
            answer.path("losers").forEach(row -> selections.add(selection(row)));
            return List.copyOf(selections);
        } catch (JsonProcessingException | IllegalArgumentException failure) {
            throw new IllegalStateException("Ollama returned an invalid Level 1 ranking", failure);
        }
    }

    private static void addSide(String name, List<Mover> movers, int count, ObjectNode properties,
            com.fasterxml.jackson.databind.node.ArrayNode required, StringBuilder prompt) {
        if (count == 0) return;
        required.add(name);
        ObjectNode list = properties.putObject(name).put("type", "array").put("minItems", count).put("maxItems", count);
        ObjectNode item = list.putObject("items").put("type", "object").put("additionalProperties", false);
        ObjectNode fields = item.putObject("properties");
        var symbols = fields.putObject("symbol").put("type", "string").putArray("enum");
        movers.forEach(mover -> symbols.add(mover.symbol()));
        fields.putObject("analysis").put("type", "string");
        var directions = fields.putObject("bias").put("type", "string").putArray("enum");
        for (Direction direction : Direction.values()) directions.add(direction.name());
        fields.putObject("score").put("type", "integer").put("minimum", 0).put("maximum", 100);
        item.putArray("required").add("symbol").add("analysis").add("bias").add("score");

        prompt.append('\n').append(name.toUpperCase(java.util.Locale.ROOT)).append('\n').append(String.join(",",
                "symbol", "previousClose", "preOpenPrice", "percentChange", "tradedValueLakh", "bidQty", "askQty",
                "week52High", "week52Low", "priceBand", "band", "prevHigh", "prevLow", "prevVwap", "prev0915High",
                "prev0915Low", "prevLastHourPct", "prevAvgRange")).append('\n');
        movers.forEach(mover -> {
            PreOpenAuctionDetail auction = mover.auction();
            PreviousSession previous = mover.previousSession();
            prompt.append(String.join(",", mover.symbol(), value(mover.previousClose()),
                    value(mover.preOpenPrice()), value(mover.percentChange()), tradedValue(mover),
                    auction == null ? "na" : value(auction.bestBidQuantity()),
                    auction == null ? "na" : value(auction.bestAskQuantity()),
                    auction == null ? "na" : value(auction.week52High()),
                    auction == null ? "na" : value(auction.week52Low()),
                    priceBand(mover), value(mover.bandPercent()),
                    previous == null ? "na" : value(previous.high()), previous == null ? "na" : value(previous.low()),
                    previous == null ? "na" : value(previous.vwap()),
                    previous == null ? "na" : value(previous.firstThirtyHigh()),
                    previous == null ? "na" : value(previous.firstThirtyLow()),
                    previous == null ? "na" : value(previous.lastHourChangePercent()),
                    previous == null ? "na" : value(previous.averageFiveMinuteRange()))).append('\n');
        });
    }

    private static String value(BigDecimal value) { return value == null ? "na" : value.stripTrailingZeros().toPlainString(); }

    private static String value(Long value) { return value == null ? "na" : value.toString(); }

    private static String priceBand(Mover mover) {
        var band = mover.priceBand();
        return band == null ? "none"
                : band.fromPercent().toPlainString() + "->" + band.toPercent().toPlainString();
    }

    private static String tradedValue(Mover mover) {
        return mover.auctionVolume() == null ? "na" : mover.preOpenPrice()
                .multiply(BigDecimal.valueOf(mover.auctionVolume()))
                .divide(RUPEES_PER_LAKH, 1, RoundingMode.HALF_UP).toPlainString();
    }

    private static Selection selection(JsonNode row) {
        String analysis = row.path("analysis").asText().strip();
        if (analysis.isEmpty() || !row.path("score").isNumber())
            throw new IllegalArgumentException("A Level 1 selection is incomplete");
        return new Selection(row.path("symbol").asText(), Direction.valueOf(row.path("bias").asText()),
                Math.clamp(row.path("score").asInt(), 0, 100), analysis);
    }
}
