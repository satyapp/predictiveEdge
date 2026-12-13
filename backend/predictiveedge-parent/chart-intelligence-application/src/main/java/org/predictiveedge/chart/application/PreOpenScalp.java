package org.predictiveedge.chart.application;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Values shared by the pre-open scan, its two AI levels and the saved runs. */
public final class PreOpenScalp {
    private PreOpenScalp() { }

    public enum Side { GAINER, LOSER }

    public enum Direction { LONG, SHORT, NO_TRADE }

    public enum Conviction { LOW, MEDIUM, HIGH }

    /** When the prices were read, relative to the 9:15 to 9:45 AM scalping window. */
    public enum Phase {
        /** Orders are still being collected, so the price can change. */
        INDICATIVE,
        /** Order entry has closed and continuous trading has not started. */
        FINAL,
        /** The scalping window is already running. */
        WINDOW_OPEN,
        /** The scalping window is over, so the run is only useful for review. */
        REVIEW_ONLY
    }

    /**
     * @param priceBand today's NSE price band revision; null when the band did not change or no report was uploaded
     * @param bandPercent today's price band from NSE's complete list, or from the revision when no list was uploaded;
     *                    null when the stock has no fixed band or its band is unknown
     */
    public record Mover(String symbol, Side side, BigDecimal previousClose, BigDecimal preOpenPrice,
            BigDecimal percentChange, Long auctionVolume, BigDecimal bid, BigDecimal ask,
            NsePriceBandChanges.BandChange priceBand, BigDecimal bandPercent) { }

    /** The prices a stock cannot trade beyond today: its previous close plus or minus its price band. */
    public record CircuitLimits(BigDecimal bandPercent, BigDecimal lower, BigDecimal upper) { }

    public enum CircuitSide { UPPER, LOWER }

    /**
     * A trade that runs into the circuit in its own direction. The plan is kept, so the user sees the idea, but this
     * strong risk is shown with it.
     *
     * @param side the circuit the trade moves towards: upper for LONG, lower for SHORT
     * @param room how far the entry is from that circuit, in rupees; zero or negative when it is already there
     * @param roomPercent {@code room} as a percentage of the entry
     */
    public record CircuitRisk(CircuitSide side, BigDecimal limit, BigDecimal room, BigDecimal roomPercent,
            String warning) { }

    /** One Level 1 choice. {@code score} compares setups and is not a probability. */
    public record Selection(String symbol, Direction bias, int score, String analysis) { }

    public record SelectedStock(int rank, Mover mover, Direction bias, int score, String analysis) { }

    public record LevelOneRun(LocalDate tradingDate, Instant pricedAt, Phase phase, String model,
            int universeStocks, int pricedStocks, List<SelectedStock> stocks, List<String> warnings) {
        public LevelOneRun {
            stocks = List.copyOf(stocks);
            warnings = List.copyOf(warnings);
        }
    }

    /** Regular-session five-minute candle. {@code start} is the IST start time, for example 09:15. */
    public record FiveMinuteCandle(String start, BigDecimal open, BigDecimal high, BigDecimal low,
            BigDecimal close, long volume) { }

    public record SessionSummary(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
            BigDecimal close, long volume) { }

    /**
     * Data for one Level 2 request. It holds only sessions before the trading date. {@code earlierSessions} excludes
     * the previous session, and its newest session is first. {@code circuitLimits} is null when today's band is not
     * known or the stock has no fixed band.
     */
    public record StockContext(SelectedStock stock, SessionSummary previousSession, BigDecimal previousVwap,
            BigDecimal previousWindowHigh, BigDecimal previousWindowLow,
            BigDecimal averageFiveMinuteRange, List<FiveMinuteCandle> previousCandles,
            List<SessionSummary> earlierSessions, CircuitLimits circuitLimits) {
        public StockContext {
            previousCandles = List.copyOf(previousCandles);
            earlierSessions = List.copyOf(earlierSessions);
        }
    }

    /** One Level 2 answer before its prices are checked. Prices are null when there is no trade. */
    public record PlanDraft(Direction decision, BigDecimal entry, BigDecimal stopLoss,
            BigDecimal target, Conviction conviction, String trigger, String rationale, String risk,
            String levelOneConflict) { }

    /**
     * @param levelOneBias the Level 1 direction this plan was compared with; null in plans saved by older versions
     * @param levelOneConflict why Level 2 chose another direction than Level 1; null when they agree
     * @param circuitLimits the limits the prices were checked against; null when today's band is not known
     * @param circuitRisk set when the trade runs into a circuit and has too little room for profit; null otherwise
     */
    public record ScalpPlan(int levelOneRank, String symbol, Side side, Direction decision, BigDecimal entry,
            BigDecimal stopLoss, BigDecimal target, BigDecimal riskReward, Conviction conviction, String trigger,
            String rationale, String risk, LocalDate previousSession, int previousSessionCandles,
            Direction levelOneBias, String levelOneConflict, CircuitLimits circuitLimits, CircuitRisk circuitRisk) { }

    /** The Level 2 result for one stock. */
    public record LevelTwoRun(LocalDate tradingDate, Instant generatedAt, String model, String windowStart,
            String windowEnd, ScalpPlan plan) { }
}
