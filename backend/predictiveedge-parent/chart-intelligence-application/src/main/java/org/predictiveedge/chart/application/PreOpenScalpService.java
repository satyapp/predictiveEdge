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
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.predictiveedge.broker.domain.Candle;
import org.predictiveedge.broker.domain.CandleInterval;
import org.predictiveedge.broker.domain.HistoricalDataRequest;
import org.predictiveedge.broker.domain.Instrument;
import org.predictiveedge.broker.domain.LiveMarketDataInstrument;
import org.predictiveedge.broker.domain.MarketDataInstrumentKind;
import org.predictiveedge.broker.spi.BrokerContext;
import org.predictiveedge.broker.spi.HistoricalMarketDataProvider;
import org.predictiveedge.broker.spi.LiveMarketDataInstrumentResolver;
import org.predictiveedge.chart.application.NsePriceBandChanges.BandChange;
import org.predictiveedge.chart.application.NsePriceBandChanges.DailyChanges;
import org.predictiveedge.chart.application.PreOpenScalp.Broker;
import org.predictiveedge.chart.application.PreOpenScalp.CircuitLimits;
import org.predictiveedge.chart.application.PreOpenScalp.CircuitRisk;
import org.predictiveedge.chart.application.PreOpenScalp.CircuitSide;
import org.predictiveedge.chart.application.PreOpenScalp.Direction;
import org.predictiveedge.chart.application.PreOpenScalp.FiveMinuteCandle;
import org.predictiveedge.chart.application.PreOpenScalp.IntradayCandle;
import org.predictiveedge.chart.application.PreOpenScalp.LevelOneRun;
import org.predictiveedge.chart.application.PreOpenScalp.LevelTwoRun;
import org.predictiveedge.chart.application.PreOpenScalp.Mover;
import org.predictiveedge.chart.application.PreOpenScalp.Phase;
import org.predictiveedge.chart.application.PreOpenScalp.PlanDraft;
import org.predictiveedge.chart.application.PreOpenScalp.PreviousSession;
import org.predictiveedge.chart.application.PreOpenScalp.ScalpPlan;
import org.predictiveedge.chart.application.PreOpenScalp.SelectedStock;
import org.predictiveedge.chart.application.PreOpenScalp.Selection;
import org.predictiveedge.chart.application.PreOpenScalp.SessionCandles;
import org.predictiveedge.chart.application.PreOpenScalp.SessionSummary;
import org.predictiveedge.chart.application.PreOpenScalp.Side;
import org.predictiveedge.chart.application.PreOpenScalp.StockContext;
import org.predictiveedge.chart.application.PreOpenScalp.TodayData;
import org.predictiveedge.chart.application.StageOneActivityStore.PreOpenRow;
import org.predictiveedge.chart.domain.PreOpenAuctionDetail;

/**
 * Runs both AI levels of the Intraday Screener from the NSE pre-open file the user uploaded for the trading date.
 *
 * <p>Level 1 keeps the file's rows that are in the broker's approved intraday list, takes the largest gainers and
 * losers by the file's own %CHANGE, adds a summary of each stock's previous session, and asks the model the user chose
 * in Settings (the local Ollama model or Haiku) for its ten best stocks of each side. Level 2 plans one stock at a time from the pre-open row and the last three sessions of
 * five-minute candles. When the market is already open on the trading date, it also gets the live quote and the
 * candles of the trading date that have closed: one-minute candles before 9:18 AM IST and three-minute candles after.
 * It never waits for the market to open.
 *
 * <p>NSE's complete price band list gives every stock's band, and the band change report says which bands changed.
 * With either, a plan that runs into a circuit is flagged as a strong risk.
 */
public final class PreOpenScalpService {
    /** The universe sizes the user can choose. Half are gainers and half are losers. */
    public static final Set<Integer> UNIVERSES = Set.of(50, 100);
    static final int SELECTED_PER_SIDE = 10;
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    private static final LocalTime WINDOW_START = LocalTime.of(9, 15);
    private static final LocalTime WINDOW_END = LocalTime.of(9, 45);
    /** The first one-minute candle of the day has closed. */
    private static final LocalTime FIRST_CANDLE_CLOSED = LocalTime.of(9, 16);
    /** The first three-minute candle of the day has closed. */
    private static final LocalTime THREE_MINUTE_CANDLES = LocalTime.of(9, 18);
    private static final LocalTime LAST_HOUR = LocalTime.of(14, 30);
    private static final LocalTime SESSION_CLOSE = LocalTime.of(15, 30);
    /** Enough calendar days for three sessions around weekends and holidays. */
    private static final int HISTORY_DAYS = 16;
    private static final int LEVEL_ONE_HISTORY_DAYS = 10;
    private static final int MAXIMUM_PREVIOUS_SESSION_AGE_DAYS = 7;
    /** Level 2 gets the previous session and the two before it. */
    private static final int EARLIER_SESSIONS = 2;
    /** Previous-session candles are read a few stocks at a time, so a run stays inside the broker's rate limit. */
    private static final int HISTORY_PARALLEL_REQUESTS = 4;
    /** FYERS allows 10 history requests a second. Eight leaves room for the rest of the application. */
    static final Duration HISTORY_REQUEST_SPACING = Duration.ofMillis(125);
    /** A larger difference means the candles and today's previous close are on different price bases, such as a split. */
    private static final BigDecimal MAXIMUM_CLOSE_DIFFERENCE = new BigDecimal("0.05");
    private static final BigDecimal MAXIMUM_ENTRY_DISTANCE = new BigDecimal("0.05");
    private static final DateTimeFormatter CANDLE_TIME = DateTimeFormatter.ofPattern("HH:mm");

    /** The rows of the newest NSE pre-open file the user uploaded for a trading date. */
    @FunctionalInterface
    public interface PreOpenFile {
        List<PreOpenRow> rows(UUID userId, LocalDate tradingDate);
    }

    private final PreOpenFile preOpenFile;
    private final FyersIntradayApprovals approvals;
    private final NsePriceBandChanges bands;
    private final NsePriceBandList bandList;
    /** The Level 1 model each user chose in Settings. */
    private final Function<UUID, PreOpenLevelOnePort> levelOne;
    private final PreOpenLevelTwoPort levelTwo;
    private final LiveMarketDataInstrumentResolver instruments;
    private final HistoricalMarketDataProvider history;
    private final Supplier<IntradayQuoteSource> quotes;
    private final Clock clock;
    private final Duration historySpacing;
    private final Object historyPace = new Object();
    private long nextHistoryRequest = System.nanoTime();

    /** @param quotes supplies null when no live quote source is configured */
    public PreOpenScalpService(PreOpenFile preOpenFile, FyersIntradayApprovals approvals, NsePriceBandChanges bands,
            NsePriceBandList bandList, Function<UUID, PreOpenLevelOnePort> levelOne, PreOpenLevelTwoPort levelTwo,
            LiveMarketDataInstrumentResolver instruments, HistoricalMarketDataProvider history,
            Supplier<IntradayQuoteSource> quotes, Clock clock) {
        this(preOpenFile, approvals, bands, bandList, levelOne, levelTwo, instruments, history, quotes, clock,
                HISTORY_REQUEST_SPACING);
    }

    PreOpenScalpService(PreOpenFile preOpenFile, FyersIntradayApprovals approvals, NsePriceBandChanges bands,
            NsePriceBandList bandList, Function<UUID, PreOpenLevelOnePort> levelOne, PreOpenLevelTwoPort levelTwo,
            LiveMarketDataInstrumentResolver instruments, HistoricalMarketDataProvider history,
            Supplier<IntradayQuoteSource> quotes, Clock clock, Duration historySpacing) {
        this.preOpenFile = Objects.requireNonNull(preOpenFile);
        this.approvals = Objects.requireNonNull(approvals);
        this.bands = Objects.requireNonNull(bands);
        this.bandList = Objects.requireNonNull(bandList);
        this.levelOne = Objects.requireNonNull(levelOne);
        this.levelTwo = Objects.requireNonNull(levelTwo);
        this.instruments = Objects.requireNonNull(instruments);
        this.history = Objects.requireNonNull(history);
        this.quotes = Objects.requireNonNull(quotes);
        this.clock = Objects.requireNonNull(clock);
        this.historySpacing = Objects.requireNonNull(historySpacing);
    }

    /** Today's date in the Indian market. */
    public LocalDate tradingDate() { return LocalDate.ofInstant(clock.instant(), MARKET_ZONE); }

    /**
     * @param universe how many stocks Level 1 compares: the largest {@code universe / 2} gainers and the largest
     *                 {@code universe / 2} losers of the approved stocks in the pre-open file
     */
    public LevelOneRun runLevelOne(UUID userId, String brokerAccountId, Broker broker, int universe,
            LocalDate tradingDate) {
        Objects.requireNonNull(userId, "User id is required");
        Objects.requireNonNull(broker, "Broker is required");
        Objects.requireNonNull(tradingDate, "Trading date is required");
        if (broker != Broker.FYERS)
            throw new IllegalArgumentException("Zerodha is not available yet because its approved intraday list "
                    + "cannot be uploaded. Choose FYERS.");
        if (brokerAccountId == null || brokerAccountId.isBlank())
            throw new IllegalArgumentException("Connect FYERS in Settings before you run the screener.");
        if (!UNIVERSES.contains(universe))
            throw new IllegalArgumentException("Universe must be 50 or 100 stocks.");
        LocalDate today = tradingDate();
        if (tradingDate.isAfter(today)) throw new IllegalArgumentException("The date cannot be after today.");

        List<PreOpenRow> rows = preOpenFile.rows(userId, tradingDate);
        if (rows.isEmpty())
            throw new IllegalArgumentException("No NSE pre-open market file was uploaded for " + tradingDate
                    + ". Upload it in Stock Search first.");
        var approved = approvals.findLatestOnOrBefore(userId, tradingDate).orElseThrow(() ->
                new IllegalArgumentException("Upload your FYERS-approved intraday stock list in Stock Search first."));
        List<PreOpenRow> inList = rows.stream().filter(row -> approved.symbols().contains(row.symbol())).toList();
        if (inList.isEmpty())
            throw new IllegalArgumentException("No stock in the pre-open file of " + tradingDate
                    + " is in your FYERS-approved intraday list of " + approved.tradingDate() + ".");

        var warnings = new ArrayList<String>();
        if (!approved.tradingDate().equals(tradingDate))
            warnings.add("Used your FYERS-approved intraday list of " + approved.tradingDate()
                    + ", the newest one on or before " + tradingDate + ".");
        DailyChanges bandReport = bands.find(userId, tradingDate).orElse(null);
        Map<String, BandChange> bandChanges = bandReport == null ? Map.of() : bandReport.changes().stream()
                .filter(BandChange::intradaySeries)
                .collect(Collectors.toUnmodifiableMap(BandChange::symbol, change -> change));
        NsePriceBandList.DailyList completeList = bandList.find(userId, tradingDate).orElse(null);
        if (bandReport == null && completeList == null)
            warnings.add("No NSE price band list or band change report was uploaded for " + tradingDate
                    + ", so circuit limits were not used.");
        else if (completeList == null)
            warnings.add("No NSE complete price band list was uploaded for " + tradingDate
                    + ", so circuit limits are known only for stocks whose band changed.");
        // The complete list is the day's full record of bands, so it wins over the change report.
        Function<String, BigDecimal> bandOf = completeList != null
                ? symbol -> completeList.band(symbol).orElse(null)
                : symbol -> bandChanges.containsKey(symbol) ? bandChanges.get(symbol).toPercent() : null;

        List<Mover> priced = inList.stream().map(row -> mover(row, bandChanges, bandOf)).flatMap(Optional::stream)
                .toList();
        int unpriced = inList.size() - priced.size();
        if (unpriced > 0)
            warnings.add(unpriced + " approved stocks have no %CHANGE or price in the pre-open file, or did not move, "
                    + "and were left out.");
        int perSide = universe / 2;
        List<Mover> gainers = priced.stream().filter(mover -> mover.side() == Side.GAINER)
                .sorted(Comparator.comparing(Mover::percentChange).reversed().thenComparing(Mover::symbol))
                .limit(perSide).toList();
        List<Mover> losers = priced.stream().filter(mover -> mover.side() == Side.LOSER)
                .sorted(Comparator.comparing(Mover::percentChange).thenComparing(Mover::symbol))
                .limit(perSide).toList();
        if (gainers.isEmpty() && losers.isEmpty())
            throw new IllegalStateException("No approved stock moved in the pre-open file of " + tradingDate + ".");
        if (gainers.size() < perSide || losers.size() < perSide)
            warnings.add("The file has " + gainers.size() + " approved gainers and " + losers.size()
                    + " approved losers, fewer than the " + perSide + " of each side you asked for.");

        var missing = new ArrayList<String>();
        Map<String, PreviousSession> sessions = previousSessions(
                BrokerContext.withoutCredentials(userId, brokerAccountId),
                Stream.concat(gainers.stream(), losers.stream()).toList(), tradingDate, missing);
        gainers = gainers.stream().map(mover -> mover.withPreviousSession(sessions.get(mover.symbol()))).toList();
        losers = losers.stream().map(mover -> mover.withPreviousSession(sessions.get(mover.symbol()))).toList();
        if (!missing.isEmpty())
            warnings.add("No usable previous-session candles for " + String.join(", ", missing)
                    + ", so Level 1 compared them on the pre-open file alone.");

        int gainerCount = Math.min(SELECTED_PER_SIDE, gainers.size());
        int loserCount = Math.min(SELECTED_PER_SIDE, losers.size());
        PreOpenLevelOnePort model = Objects.requireNonNull(levelOne.apply(userId), "Level 1 model is not configured");
        List<SelectedStock> selected = selected(model, gainers, gainerCount, losers, loserCount);
        if (selected.size() < gainerCount + loserCount)
            warnings.add("Level 1 returned " + selected.size() + " usable stocks instead of "
                    + (gainerCount + loserCount) + ".");
        Phase phase = phase(tradingDate);
        if (tradingDate.isBefore(today))
            warnings.add(tradingDate + " is a past date. Level 2 plans it from the pre-open file and the three "
                    + "sessions before it, without live prices.");
        else if (phase == Phase.REVIEW_ONLY)
            warnings.add("The 9:15 to 9:45 AM window is over. Use this run for review only.");
        Instant pricedAt = rows.stream().map(PreOpenRow::storedAt).filter(Objects::nonNull)
                .max(Comparator.naturalOrder()).orElse(clock.instant());
        return new LevelOneRun(tradingDate, pricedAt, phase, model.model(), inList.size(), priced.size(),
                selected, warnings, broker, universe, Stream.concat(gainers.stream(), losers.stream()).toList());
    }

    /** Plans one stock. A request never holds two stocks, so the model cannot mix their candles or prices. */
    public LevelTwoRun runLevelTwo(UUID userId, String brokerAccountId, LevelOneRun run, String symbol) {
        Objects.requireNonNull(userId, "User id is required");
        Objects.requireNonNull(run, "Level 1 run is required");
        SelectedStock stock = run.stocks().stream().filter(value -> value.mover().symbol().equals(symbol)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(symbol + " is not in this Level 1 ranking."));
        StockContext context = stockContext(userId, BrokerContext.withoutCredentials(userId, brokerAccountId), stock,
                run.tradingDate(), circuitLimits(stock.mover()));
        ScalpPlan plan = plan(context, levelTwo.plan(run.tradingDate(), context));
        return new LevelTwoRun(run.tradingDate(), clock.instant(), levelTwo.model(), CANDLE_TIME.format(WINDOW_START),
                CANDLE_TIME.format(WINDOW_END), plan);
    }

    /** A past date is only useful for review. On the trading date the phase follows the clock. */
    private Phase phase(LocalDate tradingDate) {
        Instant now = clock.instant();
        if (tradingDate.isBefore(LocalDate.ofInstant(now, MARKET_ZONE))) return Phase.REVIEW_ONLY;
        LocalTime time = LocalTime.ofInstant(now, MARKET_ZONE);
        if (time.isBefore(WINDOW_START)) return Phase.FINAL;
        return time.isBefore(WINDOW_END) ? Phase.WINDOW_OPEN : Phase.REVIEW_ONLY;
    }

    /**
     * A stock of the pre-open file, with the file's own %CHANGE. Empty when the file has no %CHANGE, no previous close
     * or no auction price for it, or when it did not move.
     */
    private static Optional<Mover> mover(PreOpenRow row, Map<String, BandChange> bands,
            Function<String, BigDecimal> bandOf) {
        PreOpenAuctionDetail detail = row.detail();
        if (detail == null || detail.percentChange() == null || detail.percentChange().signum() == 0)
            return Optional.empty();
        BigDecimal price = positive(detail.finalPrice()) != null ? detail.finalPrice()
                : positive(detail.indicativeEquilibriumPrice());
        if (price == null || positive(detail.previousClose()) == null) return Optional.empty();
        Long volume = detail.finalVolume() != null ? detail.finalVolume() : detail.indicativeEquilibriumQuantity();
        return Optional.of(new Mover(row.symbol(), detail.percentChange().signum() > 0 ? Side.GAINER : Side.LOSER,
                detail.previousClose(), price, detail.percentChange(), volume, detail.bestBidPrice(),
                detail.bestAskPrice(), bands.get(row.symbol()), bandOf.apply(row.symbol()), detail, null));
    }

    private static BigDecimal positive(BigDecimal value) { return value != null && value.signum() > 0 ? value : null; }

    /**
     * Reads the previous session of every stock, a few at a time and spaced out for the broker's rate limit. A stock
     * whose candles cannot be read, or do not match its previous close, is added to {@code missing}.
     */
    private Map<String, PreviousSession> previousSessions(BrokerContext context, List<Mover> movers,
            LocalDate tradingDate, List<String> missing) {
        var sessions = new ConcurrentHashMap<String, PreviousSession>();
        var gate = new Semaphore(HISTORY_PARALLEL_REQUESTS);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Mover mover : movers) {
                threads.submit(() -> {
                    gate.acquireUninterruptibly();
                    try {
                        previousSession(context, mover, tradingDate)
                                .ifPresent(session -> sessions.put(mover.symbol(), session));
                    } catch (RuntimeException failure) {
                        // The stock is still compared, on the pre-open file alone.
                    } finally {
                        gate.release();
                    }
                });
            }
        }
        movers.stream().map(Mover::symbol).filter(symbol -> !sessions.containsKey(symbol)).forEach(missing::add);
        return Map.copyOf(sessions);
    }

    private Optional<PreviousSession> previousSession(BrokerContext context, Mover mover, LocalDate tradingDate) {
        LiveMarketDataInstrument resolved = equity(context, mover.symbol());
        Instant to = tradingDate.atStartOfDay(MARKET_ZONE).toInstant();
        waitForHistoryTurn();
        var sessions = sessions(history.historicalCandles(context, new HistoricalDataRequest(resolved.instrument(),
                resolved.providerInstrumentId(), CandleInterval.FIVE_MINUTES,
                to.minus(Duration.ofDays(LEVEL_ONE_HISTORY_DAYS)), to, false, false)), to);
        if (sessions.isEmpty() || sessions.firstKey().isBefore(tradingDate.minusDays(MAXIMUM_PREVIOUS_SESSION_AGE_DAYS)))
            return Optional.empty();
        List<Candle> previous = sessions.firstEntry().getValue();
        SessionSummary summary = summary(sessions.firstKey(), previous);
        if (!sameBasis(summary, mover)) return Optional.empty();
        List<Candle> firstThirty = previous.stream().filter(candle -> marketTime(candle).isBefore(WINDOW_END)).toList();
        List<Candle> lastHour = previous.stream().filter(candle -> !marketTime(candle).isBefore(LAST_HOUR)).toList();
        BigDecimal lastHourChange = lastHour.isEmpty() ? null : lastHour.getLast().close()
                .subtract(lastHour.getFirst().open()).multiply(BigDecimal.valueOf(100))
                .divide(lastHour.getFirst().open(), 2, RoundingMode.HALF_UP);
        return Optional.of(new PreviousSession(summary.date(), summary.open(), summary.high(), summary.low(),
                summary.close(), summary.volume(), vwap(previous), high(firstThirty), low(firstThirty), lastHourChange,
                averageRange(previous)));
    }

    /** Holds each history request back until its turn, so requests start at most once per spacing. */
    private void waitForHistoryTurn() {
        if (historySpacing.isZero()) return;
        long wait;
        synchronized (historyPace) {
            long now = System.nanoTime();
            long start = Math.max(now, nextHistoryRequest);
            nextHistoryRequest = start + historySpacing.toNanos();
            wait = start - now;
        }
        if (wait > 0) LockSupport.parkNanos(wait);
    }

    private static List<SelectedStock> selected(PreOpenLevelOnePort levelOne, List<Mover> gainers, int gainerCount,
            List<Mover> losers, int loserCount) {
        var shortlist = new HashMap<String, Mover>();
        gainers.forEach(mover -> shortlist.put(mover.symbol(), mover));
        losers.forEach(mover -> shortlist.put(mover.symbol(), mover));
        var left = new EnumMap<Side, Integer>(Map.of(Side.GAINER, gainerCount, Side.LOSER, loserCount));
        // Each symbol is removed when it is used, so unknown and repeated symbols are ignored.
        var choices = levelOne.select(gainers, gainerCount, losers, loserCount).stream()
                .sorted(Comparator.comparingInt(Selection::score).reversed()).toList();
        var selected = new ArrayList<SelectedStock>();
        for (Selection choice : choices) {
            Mover mover = shortlist.remove(choice.symbol());
            if (mover == null || left.get(mover.side()) == 0) continue;
            left.merge(mover.side(), -1, Integer::sum);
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

    private LiveMarketDataInstrument equity(BrokerContext context, String symbol) {
        var resolved = instruments.resolve(context, List.of(new Instrument("NSE", symbol))).getFirst();
        if (resolved.kind() != MarketDataInstrumentKind.EQUITY)
            throw new IllegalArgumentException("The instrument is not a cash equity");
        return resolved;
    }

    private StockContext stockContext(UUID userId, BrokerContext context, SelectedStock stock, LocalDate tradingDate,
            CircuitLimits limits) {
        Mover mover = stock.mover();
        var resolved = equity(context, mover.symbol());
        // The range ends before the trading date. Candles of the trading date are added only as today's data.
        Instant to = tradingDate.atStartOfDay(MARKET_ZONE).toInstant();
        var sessions = sessions(history.historicalCandles(context, new HistoricalDataRequest(resolved.instrument(),
                resolved.providerInstrumentId(), CandleInterval.FIVE_MINUTES, to.minus(Duration.ofDays(HISTORY_DAYS)),
                to, false, false)), to);
        if (sessions.isEmpty()
                || sessions.firstKey().isBefore(tradingDate.minusDays(MAXIMUM_PREVIOUS_SESSION_AGE_DAYS)))
            throw new IllegalStateException("No recent previous-day five-minute candles");

        List<Candle> previous = sessions.firstEntry().getValue();
        SessionSummary summary = summary(sessions.firstKey(), previous);
        if (!sameBasis(summary, mover))
            throw new IllegalStateException("Previous-day candles do not match today's previous close, "
                    + "possibly because of a corporate action");
        List<Candle> sameWindow = previous.stream()
                .filter(candle -> marketTime(candle).isBefore(WINDOW_END)).toList();
        return new StockContext(stock, summary, vwap(previous), high(sameWindow), low(sameWindow),
                averageRange(previous), fiveMinuteCandles(previous),
                sessions.entrySet().stream().skip(1).limit(EARLIER_SESSIONS)
                        .map(session -> new SessionCandles(summary(session.getKey(), session.getValue()),
                                fiveMinuteCandles(session.getValue()))).toList(),
                limits, today(userId, context, resolved, mover.symbol(), tradingDate));
    }

    /**
     * What the trading date has shown so far. Null for a past date, before 9:16 AM IST when no candle has closed yet,
     * and when the broker returns neither a quote nor a closed candle. A request built before 9:18 AM IST gets
     * one-minute candles; a later one gets three-minute candles. A candle still forming is never included.
     */
    private TodayData today(UUID userId, BrokerContext context, LiveMarketDataInstrument resolved, String symbol,
            LocalDate tradingDate) {
        Instant now = clock.instant();
        if (!tradingDate.equals(LocalDate.ofInstant(now, MARKET_ZONE))) return null;
        LocalTime time = LocalTime.ofInstant(now, MARKET_ZONE);
        if (time.isBefore(FIRST_CANDLE_CLOSED)) return null;
        int minutes = time.isBefore(THREE_MINUTE_CANDLES) ? 1 : 3;
        Instant open = tradingDate.atTime(WINDOW_START).atZone(MARKET_ZONE).toInstant();
        Instant close = tradingDate.atTime(SESSION_CLOSE).atZone(MARKET_ZONE).toInstant();
        Instant to = now.isBefore(close) ? now : close;
        Duration length = Duration.ofMinutes(minutes);
        List<IntradayCandle> candles;
        try {
            candles = history.historicalCandles(context, new HistoricalDataRequest(resolved.instrument(),
                            resolved.providerInstrumentId(),
                            minutes == 1 ? CandleInterval.MINUTE : CandleInterval.THREE_MINUTES, open, to, false, false))
                    .stream()
                    .filter(candle -> !candle.timestamp().isBefore(open) && candle.timestamp().isBefore(close)
                            && !candle.timestamp().plus(length).isAfter(now))
                    .sorted(Comparator.comparing(Candle::timestamp))
                    .map(candle -> new IntradayCandle(CANDLE_TIME.format(marketTime(candle)), candle.open(),
                            candle.high(), candle.low(), candle.close(), candle.volume()))
                    .toList();
        } catch (RuntimeException failure) {
            // The plan is still made, from the earlier sessions and the quote.
            candles = List.of();
        }
        IntradayQuoteSource.LiveQuote quote = null;
        IntradayQuoteSource source = quotes.get();
        if (source != null) {
            try {
                quote = source.quote(userId, symbol).orElse(null);
            } catch (RuntimeException failure) {
                // The plan is still made without the quote.
            }
        }
        return candles.isEmpty() && quote == null ? null : new TodayData(minutes, now, quote, candles);
    }

    /** Regular-session candles before {@code to}, grouped by day with the newest day first. */
    private static TreeMap<LocalDate, List<Candle>> sessions(List<Candle> candles, Instant to) {
        var sessions = new TreeMap<LocalDate, List<Candle>>(Comparator.reverseOrder());
        candles.stream().filter(candle -> candle.timestamp().isBefore(to) && regularSession(candle))
                .sorted(Comparator.comparing(Candle::timestamp))
                .forEach(candle -> sessions.computeIfAbsent(
                        LocalDate.ofInstant(candle.timestamp(), MARKET_ZONE), date -> new ArrayList<>()).add(candle));
        return sessions;
    }

    private static boolean sameBasis(SessionSummary previous, Mover mover) {
        BigDecimal difference = previous.close().subtract(mover.previousClose()).abs();
        return difference.compareTo(mover.previousClose().multiply(MAXIMUM_CLOSE_DIFFERENCE)) <= 0;
    }

    private static List<FiveMinuteCandle> fiveMinuteCandles(List<Candle> candles) {
        return candles.stream().map(candle -> new FiveMinuteCandle(CANDLE_TIME.format(marketTime(candle)),
                candle.open(), candle.high(), candle.low(), candle.close(), candle.volume())).toList();
    }

    /**
     * Keeps the model's trade only when its prices are consistent with its direction and the current price: the last
     * traded price once the market is open, otherwise the pre-open price.
     */
    private static ScalpPlan plan(StockContext context, PlanDraft draft) {
        SelectedStock stock = context.stock();
        TodayData today = context.today();
        BigDecimal reference = referencePrice(context);
        String problem = draft.decision() == Direction.NO_TRADE ? null : priceProblem(draft, reference,
                reference == stock.mover().preOpenPrice() ? "the pre-open price" : "the last traded price");
        boolean trade = draft.decision() != Direction.NO_TRADE && problem == null;
        BigDecimal riskReward = trade ? draft.target().subtract(draft.entry()).abs()
                .divide(draft.entry().subtract(draft.stopLoss()).abs(), 2, RoundingMode.HALF_UP) : null;
        return new ScalpPlan(stock.rank(), stock.mover().symbol(), stock.mover().side(),
                trade ? draft.decision() : Direction.NO_TRADE, trade ? draft.entry() : null,
                trade ? draft.stopLoss() : null, trade ? draft.target() : null, riskReward, draft.conviction(),
                problem == null ? draft.trigger() : "No trade. " + problem, draft.rationale(), draft.risk(),
                context.previousSession().date(), context.previousCandles().size(), stock.bias(),
                trade ? conflict(stock.bias(), draft) : null, context.circuitLimits(),
                trade ? circuitRisk(draft, context.circuitLimits()) : null, 1 + context.earlierSessions().size(),
                today == null ? null : today.intervalMinutes(), today == null ? 0 : today.candles().size());
    }

    private static BigDecimal referencePrice(StockContext context) {
        TodayData today = context.today();
        if (today != null && today.quote() != null && positive(today.quote().lastPrice()) != null)
            return today.quote().lastPrice();
        if (today != null && !today.candles().isEmpty()) return today.candles().getLast().close();
        return context.stock().mover().preOpenPrice();
    }

    /** The directions decide whether there is a conflict, not the model's text. */
    private static String conflict(Direction levelOneBias, PlanDraft draft) {
        if (draft.decision() == levelOneBias) return null;
        String reason = draft.levelOneConflict();
        return reason == null || reason.isBlank() ? "Level 2 did not explain the difference." : reason.strip();
    }

    private static String priceProblem(PlanDraft draft, BigDecimal price, String priceName) {
        if (draft.entry() == null || draft.stopLoss() == null || draft.target() == null
                || draft.entry().signum() <= 0 || draft.stopLoss().signum() <= 0 || draft.target().signum() <= 0)
            return "Level 2 left out the entry, stop or target price.";
        int sign = draft.decision() == Direction.LONG ? 1 : -1;
        if (draft.entry().compareTo(draft.stopLoss()) != sign || draft.target().compareTo(draft.entry()) != sign)
            return "Level 2 returned a stop or target on the wrong side of the entry.";
        if (draft.entry().subtract(price).abs().compareTo(price.multiply(MAXIMUM_ENTRY_DISTANCE)) > 0)
            return "Level 2 returned an entry more than 5% away from " + priceName + ".";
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
