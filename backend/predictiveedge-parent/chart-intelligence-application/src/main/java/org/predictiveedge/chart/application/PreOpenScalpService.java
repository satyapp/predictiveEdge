package org.predictiveedge.chart.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.predictiveedge.broker.domain.Candle;
import org.predictiveedge.broker.domain.CandleInterval;
import org.predictiveedge.broker.domain.HistoricalDataRequest;
import org.predictiveedge.broker.domain.Instrument;
import org.predictiveedge.broker.domain.MarketDataInstrumentKind;
import org.predictiveedge.broker.spi.BrokerContext;
import org.predictiveedge.broker.spi.HistoricalMarketDataProvider;
import org.predictiveedge.broker.spi.LiveMarketDataInstrumentResolver;
import org.predictiveedge.chart.application.PreOpenQuoteSource.PreOpenQuote;
import org.predictiveedge.chart.application.PreOpenScalp.Direction;
import org.predictiveedge.chart.application.PreOpenScalp.FiveMinuteCandle;
import org.predictiveedge.chart.application.PreOpenScalp.LevelOneRun;
import org.predictiveedge.chart.application.PreOpenScalp.LevelTwoRun;
import org.predictiveedge.chart.application.PreOpenScalp.Mover;
import org.predictiveedge.chart.application.PreOpenScalp.Phase;
import org.predictiveedge.chart.application.PreOpenScalp.PlanDraft;
import org.predictiveedge.chart.application.PreOpenScalp.ScalpPlan;
import org.predictiveedge.chart.application.PreOpenScalp.SelectedStock;
import org.predictiveedge.chart.application.PreOpenScalp.Selection;
import org.predictiveedge.chart.application.PreOpenScalp.SessionSummary;
import org.predictiveedge.chart.application.PreOpenScalp.Side;
import org.predictiveedge.chart.application.PreOpenScalp.StockContext;
import org.predictiveedge.chart.application.PreOpenScalp.StockFailure;

/**
 * Finds Nifty 500 pre-open movers and runs both AI levels. Level 1 selects and ranks the movers. Level 2 plans a
 * 9:15 to 9:45 AM scalp for each one from earlier sessions only.
 */
public final class PreOpenScalpService {
    static final int SELECTED_STOCKS = 20;
    static final int SHORTLIST_PER_SIDE = 20;
    private static final int LEVEL_TWO_BATCH = 5;
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    private static final LocalTime PRE_OPEN_START = LocalTime.of(9, 0);
    private static final LocalTime ORDER_ENTRY_CLOSE = LocalTime.of(9, 8);
    private static final LocalTime WINDOW_START = LocalTime.of(9, 15);
    private static final LocalTime WINDOW_END = LocalTime.of(9, 45);
    private static final LocalTime SESSION_CLOSE = LocalTime.of(15, 30);
    /** Enough calendar days for about ten sessions around weekends and holidays. */
    private static final int HISTORY_DAYS = 16;
    private static final int MAXIMUM_PREVIOUS_SESSION_AGE_DAYS = 7;
    private static final int EARLIER_SESSIONS = 9;
    private static final BigDecimal MINIMUM_COVERAGE = new BigDecimal("0.80");
    /** A larger difference means the candles and today's previous close are on different price bases, such as a split. */
    private static final BigDecimal MAXIMUM_CLOSE_DIFFERENCE = new BigDecimal("0.05");
    private static final BigDecimal MAXIMUM_ENTRY_DISTANCE = new BigDecimal("0.05");
    private static final DateTimeFormatter CANDLE_TIME = DateTimeFormatter.ofPattern("HH:mm");

    private final Nifty500Universe universe;
    private final Supplier<PreOpenQuoteSource> quotes;
    private final FyersIntradayApprovals approvals;
    private final PreOpenLevelOnePort levelOne;
    private final PreOpenLevelTwoPort levelTwo;
    private final LiveMarketDataInstrumentResolver instruments;
    private final HistoricalMarketDataProvider history;
    private final Clock clock;

    /** @param quotes supplies null when no pre-open price source is configured */
    public PreOpenScalpService(Nifty500Universe universe, Supplier<PreOpenQuoteSource> quotes,
            FyersIntradayApprovals approvals, PreOpenLevelOnePort levelOne, PreOpenLevelTwoPort levelTwo,
            LiveMarketDataInstrumentResolver instruments, HistoricalMarketDataProvider history, Clock clock) {
        this.universe = Objects.requireNonNull(universe);
        this.quotes = Objects.requireNonNull(quotes);
        this.approvals = Objects.requireNonNull(approvals);
        this.levelOne = Objects.requireNonNull(levelOne);
        this.levelTwo = Objects.requireNonNull(levelTwo);
        this.instruments = Objects.requireNonNull(instruments);
        this.history = Objects.requireNonNull(history);
        this.clock = Objects.requireNonNull(clock);
    }

    public LevelOneRun runLevelOne(UUID userId) {
        Objects.requireNonNull(userId, "User id is required");
        Instant pricedAt = clock.instant();
        LocalDate tradingDate = LocalDate.ofInstant(pricedAt, MARKET_ZONE);
        Phase phase = phase(LocalTime.ofInstant(pricedAt, MARKET_ZONE));
        PreOpenQuoteSource source = quotes.get();
        if (source == null) throw new IllegalStateException("Pre-open prices need the FYERS connection to be enabled.");

        Set<String> symbols = universe.equitySymbols();
        var warnings = new ArrayList<String>();
        var approved = approvals.findLatestOnOrBefore(userId, tradingDate).orElse(null);
        if (approved != null) {
            symbols = symbols.stream().filter(approved.symbols()::contains).collect(Collectors.toUnmodifiableSet());
            if (symbols.isEmpty())
                throw new IllegalArgumentException("No Nifty 500 stock is in your FYERS-approved intraday list.");
            warnings.add("Only the " + symbols.size() + " Nifty 500 stocks in your FYERS-approved intraday list of "
                    + approved.tradingDate() + " were scanned.");
        }
        boolean sessionOpen = phase == Phase.WINDOW_OPEN || phase == Phase.REVIEW_ONLY;
        List<PreOpenQuote> priced = source.fetch(userId, symbols, tradingDate, sessionOpen);
        // A partial scan could miss the largest movers without anyone noticing.
        if (BigDecimal.valueOf(priced.size())
                .compareTo(MINIMUM_COVERAGE.multiply(BigDecimal.valueOf(symbols.size()))) < 0)
            throw new IllegalStateException("FYERS has today's pre-open price for only " + priced.size() + " of "
                    + symbols.size() + " stocks. Try again after 9:08 AM IST on a trading day.");

        List<Mover> gainers = movers(priced, Side.GAINER);
        List<Mover> losers = movers(priced, Side.LOSER);
        if (gainers.isEmpty() && losers.isEmpty())
            throw new IllegalStateException("No Nifty 500 stock has moved in the pre-open session yet.");
        int half = SELECTED_STOCKS / 2;
        int loserCount = Math.min(losers.size(), Math.max(half, SELECTED_STOCKS - gainers.size()));
        int gainerCount = Math.min(gainers.size(), SELECTED_STOCKS - loserCount);
        List<SelectedStock> selected = selected(gainers, gainerCount, losers, loserCount);
        if (selected.size() < gainerCount + loserCount)
            warnings.add("Level 1 returned " + selected.size() + " usable stocks instead of "
                    + (gainerCount + loserCount) + ".");
        if (phase == Phase.INDICATIVE)
            warnings.add("These prices are indicative. Run the scan again after 9:08 AM IST for the final prices.");
        if (sessionOpen)
            warnings.add("Auction volume is unavailable after 9:15 AM IST, so Level 1 ranked the stocks on price only.");
        if (phase == Phase.REVIEW_ONLY)
            warnings.add("The 9:15 to 9:45 AM window is over. Use this run for review only.");
        return new LevelOneRun(tradingDate, pricedAt, phase, levelOne.model(), symbols.size(), priced.size(),
                selected, warnings);
    }

    public LevelTwoRun runLevelTwo(UUID userId, String brokerAccountId, LevelOneRun run) {
        Objects.requireNonNull(userId, "User id is required");
        Objects.requireNonNull(run, "Level 1 run is required");
        var context = BrokerContext.withoutCredentials(userId, brokerAccountId);
        var failures = new ArrayList<StockFailure>();
        var contexts = new ArrayList<StockContext>();
        for (SelectedStock stock : run.stocks()) {
            try {
                contexts.add(stockContext(context, stock, run.tradingDate()));
            } catch (RuntimeException failure) {
                failures.add(new StockFailure(stock.mover().symbol(), message(failure)));
            }
        }
        if (contexts.isEmpty())
            throw new IllegalStateException("Previous-day candles are unavailable: "
                    + (failures.isEmpty() ? "the Level 1 run has no stocks." : failures.getFirst().reason()));

        var plans = new ArrayList<ScalpPlan>();
        int historyFailures = failures.size();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var requests = new LinkedHashMap<List<StockContext>, Future<List<PlanDraft>>>();
            for (int from = 0; from < contexts.size(); from += LEVEL_TWO_BATCH) {
                var batch = List.copyOf(contexts.subList(from, Math.min(from + LEVEL_TWO_BATCH, contexts.size())));
                requests.put(batch, executor.submit(() -> levelTwo.plan(run.tradingDate(), batch)));
            }
            for (var request : requests.entrySet()) {
                try {
                    collect(request.getKey(), request.getValue().get(), plans, failures);
                } catch (ExecutionException failure) {
                    request.getKey().forEach(stock -> failures.add(new StockFailure(
                            stock.stock().mover().symbol(), message(failure.getCause()))));
                }
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Level 2 analysis was interrupted", failure);
        }
        if (plans.isEmpty())
            throw new IllegalStateException("Level 2 analysis failed: " + failures.get(historyFailures).reason());
        plans.sort(Comparator.comparingInt(ScalpPlan::levelOneRank));
        return new LevelTwoRun(run.tradingDate(), clock.instant(), levelTwo.model(), CANDLE_TIME.format(WINDOW_START),
                CANDLE_TIME.format(WINDOW_END), plans, failures);
    }

    private static Phase phase(LocalTime time) {
        if (time.isBefore(PRE_OPEN_START))
            throw new IllegalArgumentException("Pre-open prices start at 9:00 AM IST. The final prices are ready after 9:08 AM.");
        if (time.isBefore(ORDER_ENTRY_CLOSE)) return Phase.INDICATIVE;
        if (time.isBefore(WINDOW_START)) return Phase.FINAL;
        return time.isBefore(WINDOW_END) ? Phase.WINDOW_OPEN : Phase.REVIEW_ONLY;
    }

    /** The largest movers on one side, largest first. */
    private static List<Mover> movers(List<PreOpenQuote> quotes, Side side) {
        int sign = side == Side.GAINER ? 1 : -1;
        return quotes.stream().map(quote -> new Mover(quote.symbol(), side, quote.previousClose(),
                        quote.preOpenPrice(), percentChange(quote), quote.auctionVolume(), quote.bid(), quote.ask()))
                .filter(mover -> mover.percentChange().signum() == sign)
                .sorted(Comparator.comparing((Mover mover) -> mover.percentChange().abs()).reversed()
                        .thenComparing(Mover::symbol))
                .limit(SHORTLIST_PER_SIDE).toList();
    }

    private static BigDecimal percentChange(PreOpenQuote quote) {
        return quote.preOpenPrice().subtract(quote.previousClose()).multiply(BigDecimal.valueOf(100))
                .divide(quote.previousClose(), 2, RoundingMode.HALF_UP);
    }

    private List<SelectedStock> selected(List<Mover> gainers, int gainerCount, List<Mover> losers, int loserCount) {
        var shortlist = new HashMap<String, Mover>();
        gainers.forEach(mover -> shortlist.put(mover.symbol(), mover));
        losers.forEach(mover -> shortlist.put(mover.symbol(), mover));
        // Each symbol is removed when it is used, so unknown and repeated symbols are ignored.
        var choices = levelOne.select(gainers, gainerCount, losers, loserCount).stream()
                .sorted(Comparator.comparingInt(Selection::score).reversed()).toList();
        var selected = new ArrayList<SelectedStock>();
        for (Selection choice : choices) {
            Mover mover = shortlist.remove(choice.symbol());
            if (mover == null || selected.size() == gainerCount + loserCount) continue;
            selected.add(new SelectedStock(selected.size() + 1, mover, choice.bias(), choice.score(),
                    choice.analysis()));
        }
        if (selected.isEmpty()) throw new IllegalStateException("Level 1 did not select any of the supplied stocks.");
        return List.copyOf(selected);
    }

    private StockContext stockContext(BrokerContext context, SelectedStock stock, LocalDate tradingDate) {
        Mover mover = stock.mover();
        var resolved = instruments.resolve(context, List.of(new Instrument("NSE", mover.symbol()))).getFirst();
        if (resolved.kind() != MarketDataInstrumentKind.EQUITY)
            throw new IllegalArgumentException("The instrument is not a cash equity");
        // The range ends before the trading date, so Level 2 never sees the session it is planning.
        Instant to = tradingDate.atStartOfDay(MARKET_ZONE).toInstant();
        var sessions = new TreeMap<LocalDate, List<Candle>>(Comparator.reverseOrder());
        history.historicalCandles(context, new HistoricalDataRequest(resolved.instrument(),
                        resolved.providerInstrumentId(), CandleInterval.FIVE_MINUTES,
                        to.minus(Duration.ofDays(HISTORY_DAYS)), to, false, false)).stream()
                .filter(candle -> candle.timestamp().isBefore(to) && regularSession(candle))
                .sorted(Comparator.comparing(Candle::timestamp))
                .forEach(candle -> sessions.computeIfAbsent(
                        LocalDate.ofInstant(candle.timestamp(), MARKET_ZONE), date -> new ArrayList<>()).add(candle));
        if (sessions.isEmpty()
                || sessions.firstKey().isBefore(tradingDate.minusDays(MAXIMUM_PREVIOUS_SESSION_AGE_DAYS)))
            throw new IllegalStateException("No recent previous-day five-minute candles");

        List<Candle> previous = sessions.firstEntry().getValue();
        SessionSummary summary = summary(sessions.firstKey(), previous);
        BigDecimal difference = summary.close().subtract(mover.previousClose()).abs();
        if (difference.compareTo(mover.previousClose().multiply(MAXIMUM_CLOSE_DIFFERENCE)) > 0)
            throw new IllegalStateException("Previous-day candles do not match today's previous close, "
                    + "possibly because of a corporate action");
        List<Candle> firstHalfHour = previous.stream()
                .filter(candle -> marketTime(candle).isBefore(WINDOW_END)).toList();
        return new StockContext(stock, summary, vwap(previous), high(firstHalfHour), low(firstHalfHour),
                averageRange(previous), previous.stream().map(candle -> new FiveMinuteCandle(
                        CANDLE_TIME.format(marketTime(candle)), candle.open(), candle.high(), candle.low(),
                        candle.close(), candle.volume())).toList(),
                sessions.entrySet().stream().skip(1).limit(EARLIER_SESSIONS)
                        .map(session -> summary(session.getKey(), session.getValue())).toList());
    }

    private static void collect(List<StockContext> batch, List<PlanDraft> drafts, List<ScalpPlan> plans,
            List<StockFailure> failures) {
        Map<String, PlanDraft> bySymbol = drafts.stream()
                .collect(Collectors.toMap(PlanDraft::symbol, draft -> draft, (first, repeated) -> first));
        for (StockContext stock : batch) {
            String symbol = stock.stock().mover().symbol();
            PlanDraft draft = bySymbol.get(symbol);
            if (draft == null) failures.add(new StockFailure(symbol, "Level 2 did not return this stock"));
            else plans.add(plan(stock, draft));
        }
    }

    /** Keeps the model's trade only when its prices are consistent with its direction and the pre-open price. */
    private static ScalpPlan plan(StockContext context, PlanDraft draft) {
        SelectedStock stock = context.stock();
        String problem = draft.decision() == Direction.NO_TRADE ? null : priceProblem(draft, stock.mover().preOpenPrice());
        boolean trade = draft.decision() != Direction.NO_TRADE && problem == null;
        BigDecimal riskReward = trade ? draft.target().subtract(draft.entry()).abs()
                .divide(draft.entry().subtract(draft.stopLoss()).abs(), 2, RoundingMode.HALF_UP) : null;
        return new ScalpPlan(stock.rank(), stock.mover().symbol(), stock.mover().side(),
                trade ? draft.decision() : Direction.NO_TRADE, trade ? draft.entry() : null,
                trade ? draft.stopLoss() : null, trade ? draft.target() : null, riskReward, draft.conviction(),
                problem == null ? draft.trigger() : "No trade. " + problem, draft.rationale(), draft.risk(),
                context.previousSession().date(), context.previousCandles().size());
    }

    private static String priceProblem(PlanDraft draft, BigDecimal preOpenPrice) {
        if (draft.entry() == null || draft.stopLoss() == null || draft.target() == null
                || draft.entry().signum() <= 0 || draft.stopLoss().signum() <= 0 || draft.target().signum() <= 0)
            return "Level 2 left out the entry, stop or target price.";
        int sign = draft.decision() == Direction.LONG ? 1 : -1;
        if (draft.entry().compareTo(draft.stopLoss()) != sign || draft.target().compareTo(draft.entry()) != sign)
            return "Level 2 returned a stop or target on the wrong side of the entry.";
        if (draft.entry().subtract(preOpenPrice).abs().compareTo(preOpenPrice.multiply(MAXIMUM_ENTRY_DISTANCE)) > 0)
            return "Level 2 returned an entry more than 5% away from the pre-open price.";
        return null;
    }

    private static SessionSummary summary(LocalDate date, List<Candle> candles) {
        return new SessionSummary(date, candles.getFirst().open(), high(candles), low(candles),
                candles.getLast().close(), candles.stream().mapToLong(Candle::volume).sum());
    }

    private static BigDecimal high(List<Candle> candles) {
        return candles.stream().map(Candle::high).max(Comparator.naturalOrder()).orElse(null);
    }

    private static BigDecimal low(List<Candle> candles) {
        return candles.stream().map(Candle::low).min(Comparator.naturalOrder()).orElse(null);
    }

    private static BigDecimal vwap(List<Candle> candles) {
        long volume = candles.stream().mapToLong(Candle::volume).sum();
        if (volume == 0) return null;
        return candles.stream().map(candle -> candle.high().add(candle.low()).add(candle.close())
                        .multiply(BigDecimal.valueOf(candle.volume())))
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(volume).multiply(BigDecimal.valueOf(3)), 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal averageRange(List<Candle> candles) {
        return candles.stream().map(candle -> candle.high().subtract(candle.low()))
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(candles.size()), 2, RoundingMode.HALF_UP);
    }

    private static boolean regularSession(Candle candle) {
        LocalTime time = marketTime(candle);
        return !time.isBefore(WINDOW_START) && time.isBefore(SESSION_CLOSE);
    }

    private static LocalTime marketTime(Candle candle) {
        return LocalTime.ofInstant(candle.timestamp(), MARKET_ZONE);
    }

    private static String message(Throwable failure) {
        return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
    }
}
