package org.predictiveedge.chart.application;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Values shared by the pre-open scan, its two AI levels and the saved runs. */
public final class PreOpenScalp {
    private PreOpenScalp() { }

    public enum Side { GAINER, LOSER }

    /** The broker whose approved intraday list filters the pre-open file and whose history API supplies candles. */
    public enum Broker { FYERS, ZERODHA }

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
    /**
     * @param auction the stock's whole row of the NSE pre-open file; null in runs saved by older versions
     * @param previousSession a summary of the session before the trading date; null when its candles could not be read
     */
    public record Mover(String symbol, Side side, BigDecimal previousClose, BigDecimal preOpenPrice,
            BigDecimal percentChange, Long auctionVolume, BigDecimal bid, BigDecimal ask,
            NsePriceBandChanges.BandChange priceBand, BigDecimal bandPercent,
            org.predictiveedge.chart.domain.PreOpenAuctionDetail auction, PreviousSession previousSession) {
        public Mover(String symbol, Side side, BigDecimal previousClose, BigDecimal preOpenPrice,
                BigDecimal percentChange, Long auctionVolume, BigDecimal bid, BigDecimal ask,
                NsePriceBandChanges.BandChange priceBand, BigDecimal bandPercent) {
            this(symbol, side, previousClose, preOpenPrice, percentChange, auctionVolume, bid, ask, priceBand,
                    bandPercent, null, null);
        }

        Mover withPreviousSession(PreviousSession session) {
            return new Mover(symbol, side, previousClose, preOpenPrice, percentChange, auctionVolume, bid, ask,
                    priceBand, bandPercent, auction, session);
        }
    }

    /**
     * Level 1's short view of the previous session, computed from its five-minute candles so that a local model with a
     * small context can compare many stocks.
     *
     * @param firstThirtyHigh the high of 9:15 to 9:45 AM, the window being planned
     * @param lastHourChangePercent the move from 2:30 PM to the close, in percent
     */
    public record PreviousSession(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close,
            long volume, BigDecimal vwap, BigDecimal firstThirtyHigh, BigDecimal firstThirtyLow,
            BigDecimal lastHourChangePercent, BigDecimal averageFiveMinuteRange) { }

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

    /**
     * @param pricedAt when the pre-open file was uploaded
     * @param universeStocks the file's rows in the broker's approved list
     * @param pricedStocks of those, the rows with a percentage change
     * @param universe the number of stocks the user asked Level 1 to compare, half gainers and half losers; 0 in older runs
     * @param shortlist every stock Level 1 compared; empty in older runs
     */
    public record LevelOneRun(LocalDate tradingDate, Instant pricedAt, Phase phase, String model,
            int universeStocks, int pricedStocks, List<SelectedStock> stocks, List<String> warnings, Broker broker,
            int universe, List<Mover> shortlist) {
        public LevelOneRun {
            stocks = List.copyOf(stocks);
            warnings = List.copyOf(warnings);
            shortlist = shortlist == null ? List.of() : List.copyOf(shortlist);
        }

        public LevelOneRun(LocalDate tradingDate, Instant pricedAt, Phase phase, String model, int universeStocks,
                int pricedStocks, List<SelectedStock> stocks, List<String> warnings) {
            this(tradingDate, pricedAt, phase, model, universeStocks, pricedStocks, stocks, warnings, null, 0, List.of());
        }
    }

    /** Regular-session five-minute candle. {@code start} is the IST start time, for example 09:15. */
    public record FiveMinuteCandle(String start, BigDecimal open, BigDecimal high, BigDecimal low,
            BigDecimal close, long volume) { }

    public record SessionSummary(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
            BigDecimal close, long volume) { }

    /** One whole earlier session: its summary and every regular five-minute candle. */
    public record SessionCandles(SessionSummary summary, List<FiveMinuteCandle> candles) {
        public SessionCandles {
            candles = List.copyOf(candles);
        }
    }

    /** A completed one- or three-minute candle of the trading date. {@code start} is the IST start time. */
    public record IntradayCandle(String start, BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close,
            long volume) { }

    /**
     * What the market has shown on the trading date when the Level 2 request was built, after 9:16 AM IST.
     *
     * @param intervalMinutes 1 before 9:18 AM IST, 3 from then on
     * @param quote the broker's live quote; null when the broker did not return one
     * @param candles only candles that had closed when the request was built, oldest first
     */
    public record TodayData(int intervalMinutes, Instant asOf, IntradayQuoteSource.LiveQuote quote,
            List<IntradayCandle> candles) {
        public TodayData {
            candles = List.copyOf(candles);
        }
    }

    /**
     * Data for one Level 2 request. {@code previousSession} and {@code previousCandles} are the session before the
     * trading date. {@code earlierSessions} are the two sessions before that, newest first. {@code circuitLimits} is
     * null when today's band is not known or the stock has no fixed band. {@code today} is null for a past date and
     * before 9:16 AM IST, when no candle of the trading date has closed.
     */
    public record StockContext(SelectedStock stock, SessionSummary previousSession, BigDecimal previousVwap,
            BigDecimal previousWindowHigh, BigDecimal previousWindowLow,
            BigDecimal averageFiveMinuteRange, List<FiveMinuteCandle> previousCandles,
            List<SessionCandles> earlierSessions, CircuitLimits circuitLimits, TodayData today) {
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
     * @param sessions how many earlier sessions of five-minute candles Level 2 had; 0 in plans saved by older versions
     * @param todayIntervalMinutes 1 or 3 when Level 2 also had today's candles; null when it had none
     * @param todayCandles how many of today's candles Level 2 had
     */
    public record ScalpPlan(int levelOneRank, String symbol, Side side, Direction decision, BigDecimal entry,
            BigDecimal stopLoss, BigDecimal target, BigDecimal riskReward, Conviction conviction, String trigger,
            String rationale, String risk, LocalDate previousSession, int previousSessionCandles,
            Direction levelOneBias, String levelOneConflict, CircuitLimits circuitLimits, CircuitRisk circuitRisk,
            int sessions, Integer todayIntervalMinutes, int todayCandles) {
        public ScalpPlan(int levelOneRank, String symbol, Side side, Direction decision, BigDecimal entry,
                BigDecimal stopLoss, BigDecimal target, BigDecimal riskReward, Conviction conviction, String trigger,
                String rationale, String risk, LocalDate previousSession, int previousSessionCandles,
                Direction levelOneBias, String levelOneConflict, CircuitLimits circuitLimits, CircuitRisk circuitRisk) {
            this(levelOneRank, symbol, side, decision, entry, stopLoss, target, riskReward, conviction, trigger,
                    rationale, risk, previousSession, previousSessionCandles, levelOneBias, levelOneConflict,
                    circuitLimits, circuitRisk, 0, null, 0);
        }
    }

    /** The Level 2 result for one stock. */
    public record LevelTwoRun(LocalDate tradingDate, Instant generatedAt, String model, String windowStart,
            String windowEnd, ScalpPlan plan) { }
}
