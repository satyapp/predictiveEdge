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

    public record Mover(String symbol, Side side, BigDecimal previousClose, BigDecimal preOpenPrice,
            BigDecimal percentChange, Long auctionVolume, BigDecimal bid, BigDecimal ask) { }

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
     * the previous session, and its newest session is first.
     */
    public record StockContext(SelectedStock stock, SessionSummary previousSession, BigDecimal previousVwap,
            BigDecimal previousFirstHalfHourHigh, BigDecimal previousFirstHalfHourLow,
            BigDecimal averageFiveMinuteRange, List<FiveMinuteCandle> previousCandles,
            List<SessionSummary> earlierSessions) {
        public StockContext {
            previousCandles = List.copyOf(previousCandles);
            earlierSessions = List.copyOf(earlierSessions);
        }
    }

    /** One Level 2 answer before its prices are checked. Prices are null when there is no trade. */
    public record PlanDraft(String symbol, Direction decision, BigDecimal entry, BigDecimal stopLoss,
            BigDecimal target, Conviction conviction, String trigger, String rationale, String risk) { }

    public record ScalpPlan(int levelOneRank, String symbol, Side side, Direction decision, BigDecimal entry,
            BigDecimal stopLoss, BigDecimal target, BigDecimal riskReward, Conviction conviction, String trigger,
            String rationale, String risk, LocalDate previousSession, int previousSessionCandles) { }

    public record StockFailure(String symbol, String reason) { }

    public record LevelTwoRun(LocalDate tradingDate, Instant generatedAt, String model, String windowStart,
            String windowEnd, List<ScalpPlan> plans, List<StockFailure> failures) {
        public LevelTwoRun {
            plans = List.copyOf(plans);
            failures = List.copyOf(failures);
        }
    }
}
