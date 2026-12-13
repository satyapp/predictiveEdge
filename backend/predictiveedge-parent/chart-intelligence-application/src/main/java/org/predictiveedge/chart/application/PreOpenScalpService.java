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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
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
import org.predictiveedge.chart.application.NsePriceBandChanges.BandChange;
import org.predictiveedge.chart.application.NsePriceBandChanges.ChangeType;
import org.predictiveedge.chart.application.NsePriceBandChanges.DailyChanges;
import org.predictiveedge.chart.application.PreOpenQuoteSource.PreOpenQuote;
import org.predictiveedge.chart.application.PreOpenScalp.CircuitLimits;
import org.predictiveedge.chart.application.PreOpenScalp.CircuitRisk;
import org.predictiveedge.chart.application.PreOpenScalp.CircuitSide;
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

/**
 * Finds Nifty 500 pre-open movers and runs both AI levels. Level 1 selects and ranks the movers. Level 2 plans a
 * 9:15 to 9:45 AM scalp for a stock the user picks, from earlier sessions only.
 *
 * <p>When the user uploaded today's NSE price band change report, EQ stocks whose band was widened are scanned too and
 * every mover carries its band revision as evidence. NSE's complete price band list gives every stock's band. With
 * either, a plan that runs into a circuit is flagged as a strong risk.
 */
public final class PreOpenScalpService {
    static final int SELECTED_STOCKS = 20;
    static final int SHORTLIST_PER_SIDE = 20;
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
    private final NsePriceBandChanges bands;
    private final NsePriceBandList bandList;
    private final PreOpenLevelOnePort levelOne;
    private final PreOpenLevelTwoPort levelTwo;
    private final LiveMarketDataInstrumentResolver instruments;
    private final HistoricalMarketDataProvider history;
    private final Clock clock;

    /** @param quotes supplies null when no pre-open price source is configured */
    public PreOpenScalpService(Nifty500Universe universe, Supplier<PreOpenQuoteSource> quotes,
            FyersIntradayApprovals approvals, NsePriceBandChanges bands, NsePriceBandList bandList,
            PreOpenLevelOnePort levelOne,
            PreOpenLevelTwoPort levelTwo, LiveMarketDataInstrumentResolver instruments,
            HistoricalMarketDataProvider history, Clock clock) {
        this.universe = Objects.requireNonNull(universe);
        this.quotes = Objects.requireNonNull(quotes);
        this.approvals = Objects.requireNonNull(approvals);
        this.bands = Objects.requireNonNull(bands);
        this.bandList = Objects.requireNonNull(bandList);
        this.levelOne = Objects.requireNonNull(levelOne);
        this.levelTwo = Objects.requireNonNull(levelTwo);
        this.instruments = Objects.requireNonNull(instruments);
        this.history = Objects.requireNonNull(history);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Today's date in the Indian market. */
    public LocalDate tradingDate() { return LocalDate.ofInstant(clock.instant(), MARKET_ZONE); }

    public LevelOneRun runLevelOne(UUID userId) {
        Objects.requireNonNull(userId, "User id is required");
        Instant pricedAt = clock.instant();
        LocalDate tradingDate = LocalDate.ofInstant(pricedAt, MARKET_ZONE);
        Phase phase = phase(LocalTime.ofInstant(pricedAt, MARKET_ZONE));
        PreOpenQuoteSource source = quotes.get();
        if (source == null) throw new IllegalStateException("Pre-open prices need the FYERS connection to be enabled.");

        Set<String> nifty = universe.equitySymbols();
        var warnings = new ArrayList<String>();
        DailyChanges bandReport = bands.find(userId, tradingDate).orElse(null);
        Map<String, BandChange> bandChanges = bandReport == null ? Map.of() : bandReport.changes().stream()
                .filter(BandChange::intradaySeries)
                .collect(Collectors.toUnmodifiableMap(BandChange::symbol, change -> change));
        // A widened band is found before the open, instead of waiting for the stock to show up among the movers.
        var widened = bandChanges.values().stream()
                .filter(change -> change.changeType() == ChangeType.RELAXATION && !nifty.contains(change.symbol()))
                .map(BandChange::symbol).sorted().toList();
        var scanned = new LinkedHashSet<>(nifty);
        scanned.addAll(widened);
        Set<String> symbols = Set.copyOf(scanned);
        var approved = approvals.findLatestOnOrBefore(userId, tradingDate).orElse(null);
        if (approved != null) {
            symbols = symbols.stream().filter(approved.symbols()::contains).collect(Collectors.toUnmodifiableSet());
            if (symbols.isEmpty())
                throw new IllegalArgumentException("No stock to scan is in your FYERS-approved intraday list.");
            warnings.add("Only the " + symbols.size() + " stocks in your FYERS-approved intraday list of "
                    + approved.tradingDate() + " were scanned.");
        }
        NsePriceBandList.DailyList completeList = bandList.find(userId, tradingDate).orElse(null);
        if (bandReport == null && completeList == null)
            warnings.add("No NSE price band list or band change report was uploaded for " + tradingDate
                    + ", so circuit limits were not used.");
        else if (completeList == null)
            warnings.add("No NSE complete price band list was uploaded for " + tradingDate
                    + ", so circuit limits are known only for stocks whose band changed.");
        else if (bandReport == null)
            warnings.add("No NSE price band change report was uploaded for " + tradingDate
                    + ", so stocks outside the Nifty 500 with a widened band were not added.");
        if (bandReport != null) {
            var added = widened.stream().filter(symbols::contains).toList();
            if (!added.isEmpty())
                warnings.add("Also scanned " + added.size() + " EQ stocks outside the Nifty 500 whose price band was "
                        + "widened today: " + String.join(", ", added) + ". Check their liquidity before you trade.");
        }
        boolean sessionOpen = phase == Phase.WINDOW_OPEN || phase == Phase.REVIEW_ONLY;
        List<PreOpenQuote> priced = source.fetch(userId, symbols, tradingDate, sessionOpen);
        // A partial scan could miss the largest movers without anyone noticing.
        if (BigDecimal.valueOf(priced.size())
                .compareTo(MINIMUM_COVERAGE.multiply(BigDecimal.valueOf(symbols.size()))) < 0)
            throw new IllegalStateException("FYERS has today's pre-open price for only " + priced.size() + " of "
                    + symbols.size() + " stocks. Try again after 9:08 AM IST on a trading day.");

        // The complete list is the day's full record of bands, so it wins over the change report.
        java.util.function.Function<String, BigDecimal> bandOf = completeList != null
                ? symbol -> completeList.band(symbol).orElse(null)
                : symbol -> bandChanges.containsKey(symbol) ? bandChanges.get(symbol).toPercent() : null;
        List<Mover> gainers = movers(priced, Side.GAINER, bandChanges, bandOf);
        List<Mover> losers = movers(priced, Side.LOSER, bandChanges, bandOf);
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

    /** Plans one stock. A request never holds two stocks, so the model cannot mix their candles or prices. */
    public LevelTwoRun runLevelTwo(UUID userId, String brokerAccountId, LevelOneRun run, String symbol) {
        Objects.requireNonNull(userId, "User id is required");
        Objects.requireNonNull(run, "Level 1 run is required");
        SelectedStock stock = run.stocks().stream().filter(value -> value.mover().symbol().equals(symbol)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(symbol + " is not in this Level 1 ranking."));
        StockContext context = stockContext(BrokerContext.withoutCredentials(userId, brokerAccountId), stock,
                run.tradingDate(), circuitLimits(stock.mover()));
        ScalpPlan plan = plan(context, levelTwo.plan(run.tradingDate(), context));
        return new LevelTwoRun(run.tradingDate(), clock.instant(), levelTwo.model(), CANDLE_TIME.format(WINDOW_START),
                CANDLE_TIME.format(WINDOW_END), plan);
    }

    private static Phase phase(LocalTime time) {
        if (time.isBefore(PRE_OPEN_START))
            throw new IllegalArgumentException("Pre-open prices start at 9:00 AM IST. The final prices are ready after 9:08 AM.");
        if (time.isBefore(ORDER_ENTRY_CLOSE)) return Phase.INDICATIVE;
        if (time.isBefore(WINDOW_START)) return Phase.FINAL;
        return time.isBefore(WINDOW_END) ? Phase.WINDOW_OPEN : Phase.REVIEW_ONLY;
    }

    /** The largest movers on one side, largest first. */
    private static List<Mover> movers(List<PreOpenQuote> quotes, Side side, Map<String, BandChange> bands,
            java.util.function.Function<String, BigDecimal> bandOf) {
        int sign = side == Side.GAINER ? 1 : -1;
        return quotes.stream().map(quote -> new Mover(quote.symbol(), side, quote.previousClose(),
                        quote.preOpenPrice(), percentChange(quote), quote.auctionVolume(), quote.bid(), quote.ask(),
                        bands.get(quote.symbol()), bandOf.apply(quote.symbol())))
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

    /** Unknown for a stock without a fixed band. Runs saved before the complete list existed carry only the revision. */
    static CircuitLimits circuitLimits(Mover mover) {
        BigDecimal band = mover.bandPercent() != null ? mover.bandPercent()
                : mover.priceBand() != null ? mover.priceBand().toPercent() : null;
        if (band == null) return null;
        BigDecimal move = mover.previousClose().multiply(band).divide(BigDecimal.valueOf(100), 4, RoundingMode.HALF_UP);
        // Rounded inwards, so a price that passes the check is never past the exchange's limit.
        return new CircuitLimits(band, mover.previousClose().subtract(move).setScale(2, RoundingMode.CEILING),
                mover.previousClose().add(move).setScale(2, RoundingMode.FLOOR));
    }

    private StockContext stockContext(BrokerContext context, SelectedStock stock, LocalDate tradingDate,
            CircuitLimits limits) {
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
        List<Candle> sameWindow = previous.stream()
                .filter(candle -> marketTime(candle).isBefore(WINDOW_END)).toList();
        return new StockContext(stock, summary, vwap(previous), high(sameWindow), low(sameWindow),
                averageRange(previous), previous.stream().map(candle -> new FiveMinuteCandle(
                        CANDLE_TIME.format(marketTime(candle)), candle.open(), candle.high(), candle.low(),
                        candle.close(), candle.volume())).toList(),
                sessions.entrySet().stream().skip(1).limit(EARLIER_SESSIONS)
                        .map(session -> summary(session.getKey(), session.getValue())).toList(), limits);
    }

    /** Keeps the model's trade only when its prices are consistent with its direction and the pre-open price. */
    private static ScalpPlan plan(StockContext context, PlanDraft draft) {
        SelectedStock stock = context.stock();
        String problem = draft.decision() == Direction.NO_TRADE ? null
                : priceProblem(draft, stock.mover().preOpenPrice());
        boolean trade = draft.decision() != Direction.NO_TRADE && problem == null;
        BigDecimal riskReward = trade ? draft.target().subtract(draft.entry()).abs()
                .divide(draft.entry().subtract(draft.stopLoss()).abs(), 2, RoundingMode.HALF_UP) : null;
        return new ScalpPlan(stock.rank(), stock.mover().symbol(), stock.mover().side(),
                trade ? draft.decision() : Direction.NO_TRADE, trade ? draft.entry() : null,
                trade ? draft.stopLoss() : null, trade ? draft.target() : null, riskReward, draft.conviction(),
                problem == null ? draft.trigger() : "No trade. " + problem, draft.rationale(), draft.risk(),
                context.previousSession().date(), context.previousCandles().size(), stock.bias(),
                trade ? conflict(stock.bias(), draft) : null, context.circuitLimits(),
                trade ? circuitRisk(draft, context.circuitLimits()) : null);
    }

    /** The directions decide whether there is a conflict, not the model's text. */
    private static String conflict(Direction levelOneBias, PlanDraft draft) {
        if (draft.decision() == levelOneBias) return null;
        String reason = draft.levelOneConflict();
        return reason == null || reason.isBlank() ? "Level 2 did not explain the difference." : reason.strip();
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

    /**
     * Flags a trade whose room to the circuit in its own direction is smaller than its risk to the stop, or whose
     * prices are past a circuit. The code writes the warning, so it does not depend on the model noticing.
     */
    static CircuitRisk circuitRisk(PlanDraft draft, CircuitLimits limits) {
        if (limits == null) return null;
        boolean longTrade = draft.decision() == Direction.LONG;
        CircuitSide side = longTrade ? CircuitSide.UPPER : CircuitSide.LOWER;
        BigDecimal limit = longTrade ? limits.upper() : limits.lower();
        BigDecimal otherLimit = longTrade ? limits.lower() : limits.upper();
        String name = side.name().toLowerCase(java.util.Locale.ROOT);
        String otherName = longTrade ? "lower" : "upper";
        int sign = longTrade ? 1 : -1;
        BigDecimal room = limit.subtract(draft.entry()).multiply(BigDecimal.valueOf(sign)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal risk = draft.entry().subtract(draft.stopLoss()).abs();

        var reasons = new ArrayList<String>();
        if (draft.entry().subtract(limit).multiply(BigDecimal.valueOf(sign)).signum() > 0)
            reasons.add("The entry " + rupees(draft.entry()) + " is beyond the " + name + " circuit, so the order cannot fill.");
        if (draft.target().subtract(limit).multiply(BigDecimal.valueOf(sign)).signum() > 0)
            reasons.add("The target " + rupees(draft.target()) + " is beyond the " + name
                    + " circuit, so it cannot be reached today.");
        if (otherLimit.subtract(draft.stopLoss()).multiply(BigDecimal.valueOf(sign)).signum() > 0)
            reasons.add("The stop " + rupees(draft.stopLoss()) + " is beyond the " + otherName
                    + " circuit, so it cannot trigger.");
        boolean tooLittleRoom = room.compareTo(risk) < 0;
        if (reasons.isEmpty() && !tooLittleRoom) return null;

        BigDecimal roomPercent = room.multiply(BigDecimal.valueOf(100)).divide(draft.entry(), 2, RoundingMode.HALF_UP);
        var warning = new StringBuilder("Strong risk: this " + draft.decision().name() + " trade is at its " + name
                + " circuit of " + rupees(limit) + " (" + limits.bandPercent().toPlainString() + "% band). ");
        warning.append(room.signum() <= 0
                ? "The entry is already at or past the circuit, so there is no room for profit. "
                : "There is only " + rupees(room) + " (" + roomPercent.toPlainString() + "%) of room "
                        + (longTrade ? "above" : "below") + " the entry"
                        + (tooLittleRoom ? ", less than the " + rupees(risk.setScale(2, RoundingMode.HALF_UP))
                                + " risk to the stop, so the recommendation does not have sufficient room for profit. "
                                : ". "));
        reasons.forEach(reason -> warning.append(reason).append(' '));
        warning.append("The stock may freeze at the circuit and leave no exit.");
        return new CircuitRisk(side, limit, room, roomPercent, warning.toString());
    }

    private static String rupees(BigDecimal value) { return "₹" + value.setScale(2, RoundingMode.HALF_UP).toPlainString(); }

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
}
