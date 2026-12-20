package org.predictiveedge.chart.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.predictiveedge.broker.domain.Candle;
import org.predictiveedge.broker.domain.CandleInterval;
import org.predictiveedge.broker.domain.HistoricalDataRequest;
import org.predictiveedge.broker.domain.LiveMarketDataInstrument;
import org.predictiveedge.broker.domain.MarketDataInstrumentKind;
import org.predictiveedge.chart.application.IntradayQuoteSource.LiveQuote;
import org.predictiveedge.chart.application.PreOpenScalp.Broker;
import org.predictiveedge.chart.application.PreOpenScalp.Conviction;
import org.predictiveedge.chart.application.PreOpenScalp.Direction;
import org.predictiveedge.chart.application.PreOpenScalp.LevelOneRun;
import org.predictiveedge.chart.application.PreOpenScalp.Mover;
import org.predictiveedge.chart.application.PreOpenScalp.Phase;
import org.predictiveedge.chart.application.PreOpenScalp.PlanDraft;
import org.predictiveedge.chart.application.PreOpenScalp.ScalpPlan;
import org.predictiveedge.chart.application.PreOpenScalp.Selection;
import org.predictiveedge.chart.application.PreOpenScalp.Side;
import org.predictiveedge.chart.application.PreOpenScalp.StockContext;
import org.predictiveedge.chart.application.StageOneActivityStore.PreOpenRow;
import org.predictiveedge.chart.domain.PreOpenAuctionDetail;

class PreOpenScalpServiceTest {
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);
    private static final UUID USER = UUID.randomUUID();
    private static final Instant UPLOADED = TODAY.atTime(9, 9).atZone(IST).toInstant();

    private LocalDate fileDate = TODAY;
    private List<PreOpenRow> rows = rows(30, 30);
    private FyersIntradayApprovals.DailyList approved = new FyersIntradayApprovals.DailyList(TODAY, symbols(30, 30),
            Instant.EPOCH);
    private NsePriceBandChanges.DailyChanges bandReport;
    private NsePriceBandList.DailyList completeList;
    private int previousClose = 100;
    private final Set<String> historyFailures = new HashSet<>();
    private final List<HistoricalDataRequest> historyRequests = Collections.synchronizedList(new ArrayList<>());
    private final List<StockContext> levelTwoStocks = new ArrayList<>();
    private List<Mover> sentGainers;
    private List<Mover> sentLosers;
    private LiveQuote quote = new LiveQuote(new BigDecimal("102"), new BigDecimal("101"), new BigDecimal("103"),
            new BigDecimal("100.5"), new BigDecimal("100"), 50_000L, new BigDecimal("101.95"), new BigDecimal("102.05"),
            Instant.EPOCH);
    private String conflict = "";
    private PlanDraft draft = plan(Direction.LONG, "101", "100", "103");
    private List<Selection> levelOneAnswer;
    private String levelOneModel = "ollama:test";
    private UUID levelOneUser;

    @Test
    void levelOneComparesTheLargestApprovedMoversOfTheUploadedFile() {
        LevelOneRun run = levelOne("09:10", 50);

        assertThat(run.phase()).isEqualTo(Phase.FINAL);
        assertThat(run.tradingDate()).isEqualTo(TODAY);
        assertThat(run.pricedAt()).isEqualTo(UPLOADED);
        assertThat(run.broker()).isEqualTo(Broker.FYERS);
        assertThat(run.universe()).isEqualTo(50);
        assertThat(sentGainers).extracting(Mover::symbol)
                .containsExactlyElementsOf(IntStream.rangeClosed(1, 25).mapToObj(index -> "G" + index).toList());
        assertThat(sentLosers).extracting(Mover::symbol)
                .containsExactlyElementsOf(IntStream.rangeClosed(1, 25).mapToObj(index -> "L" + index).toList());
        assertThat(run.shortlist()).hasSize(50);
        assertThat(run.stocks()).hasSize(20);
        assertThat(run.stocks()).filteredOn(stock -> stock.mover().side() == Side.GAINER).hasSize(10);
        assertThat(run.stocks()).extracting(PreOpenScalp.SelectedStock::rank)
                .containsExactlyElementsOf(IntStream.rangeClosed(1, 20).boxed().toList());
        assertThat(run.stocks()).extracting(PreOpenScalp.SelectedStock::score)
                .isSortedAccordingTo(java.util.Comparator.reverseOrder());
        assertThat(run.warnings()).singleElement().asString().contains("No NSE price band list or band change report");
    }

    @Test
    void runsLevelOneOnTheModelTheUserChose() {
        levelOneModel = "openrouter:anthropic/claude-haiku-5.5";
        LevelOneRun run = levelOne("09:10", 50);
        assertThat(levelOneUser).isEqualTo(USER);
        assertThat(run.model()).isEqualTo("openrouter:anthropic/claude-haiku-5.5");
    }

    @Test
    void usesTheFilesOwnPercentChange() {
        // The file's %CHANGE wins over the change the prices would give.
        rows.set(rows.size() - 1, row("L30", "100", "99.9", "-9.5"));
        LevelOneRun run = levelOne("09:10", 50);
        assertThat(sentLosers.getFirst().symbol()).isEqualTo("L30");
        assertThat(sentLosers.getFirst().percentChange()).isEqualByComparingTo("-9.5");
        assertThat(sentLosers.getFirst().auction().finalPrice()).isEqualByComparingTo("99.9");
        assertThat(run.shortlist()).extracting(Mover::symbol).doesNotContain("L25");
    }

    @Test
    void leavesOutStocksOutsideTheApprovedListAndRowsWithoutAChange() {
        approved = new FyersIntradayApprovals.DailyList(TODAY.minusDays(2), Set.of("G1", "G2", "L1", "OUTSIDE"),
                Instant.EPOCH);
        rows.set(1, row("G2", "100", "102", null));

        LevelOneRun run = levelOne("09:10", 50);

        assertThat(run.universeStocks()).isEqualTo(3);
        assertThat(run.pricedStocks()).isEqualTo(2);
        assertThat(run.stocks()).extracting(stock -> stock.mover().symbol()).containsExactlyInAnyOrder("G1", "L1");
        assertThat(run.warnings()).anyMatch(warning -> warning.contains("approved intraday list of " + TODAY.minusDays(2)))
                .anyMatch(warning -> warning.startsWith("1 approved stocks have no %CHANGE"))
                .anyMatch(warning -> warning.contains("1 approved gainers and 1 approved losers"));
    }

    @Test
    void takesHalfTheUniverseFromEachSide() {
        levelOne("09:10", 100);
        assertThat(sentGainers).hasSize(30);
        assertThat(sentLosers).hasSize(30);
    }

    @Test
    void refusesWhatItCannotScreen() {
        assertThatThrownBy(() -> levelOne("09:10", 200)).hasMessageContaining("50 or 100");
        assertThatThrownBy(() -> service("09:10").runLevelOne(USER, "account", Broker.ZERODHA, 50, TODAY))
                .hasMessageContaining("Zerodha");
        assertThatThrownBy(() -> service("09:10").runLevelOne(USER, "account", Broker.FYERS, 50, TODAY.plusDays(1)))
                .hasMessageContaining("after today");
        fileDate = TODAY.minusDays(1);
        assertThatThrownBy(() -> levelOne("09:10", 50)).hasMessageContaining("No NSE pre-open market file");
        fileDate = TODAY;
        approved = null;
        assertThatThrownBy(() -> levelOne("09:10", 50)).hasMessageContaining("approved intraday stock list");
    }

    @Test
    void givesLevelOneASummaryOfThePreviousSession() {
        LevelOneRun run = levelOne("09:10", 50);

        var previous = sentGainers.getFirst().previousSession();
        assertThat(previous.date()).isEqualTo(TODAY.minusDays(1));
        assertThat(previous.firstThirtyHigh()).isEqualByComparingTo("101");
        assertThat(previous.lastHourChangePercent()).isEqualByComparingTo("0");
        assertThat(previous.averageFiveMinuteRange()).isEqualByComparingTo("2");
        assertThat(historyRequests).hasSize(50).allMatch(request -> request.interval() == CandleInterval.FIVE_MINUTES
                && request.to().equals(TODAY.atStartOfDay(IST).toInstant()));
        assertThat(run.stocks().getFirst().mover().previousSession()).isNotNull();
    }

    @Test
    void comparesAStockWithoutUsableCandlesOnTheFileAlone() {
        historyFailures.add("G1");
        LevelOneRun run = levelOne("09:10", 50);
        assertThat(sentGainers.getFirst().previousSession()).isNull();
        assertThat(sentGainers.get(1).previousSession()).isNotNull();
        assertThat(run.warnings()).anyMatch(warning -> warning.startsWith("No usable previous-session candles for G1,"));
    }

    @Test
    void keepsTenOfEachSideAndIgnoresInventedAndRepeatedSymbols() {
        levelOneAnswer = Stream.concat(IntStream.rangeClosed(1, 12)
                        .mapToObj(index -> new Selection("G" + index, Direction.LONG, 90 - index, "ok")),
                Stream.of(new Selection("G1", Direction.LONG, 99, "repeat"), new Selection("MADEUP", Direction.LONG, 99, "no"),
                        new Selection("L1", Direction.SHORT, 50, "ok"))).toList();
        LevelOneRun run = levelOne("09:10", 50);
        assertThat(run.stocks()).filteredOn(stock -> stock.mover().side() == Side.GAINER).hasSize(10);
        assertThat(run.stocks()).extracting(stock -> stock.mover().symbol()).doesNotContain("MADEUP", "G11", "G12")
                .contains("L1");
        assertThat(run.warnings()).anyMatch(warning -> warning.contains("11 usable stocks instead of 20"));
    }

    @Test
    void marksThePhaseFromTheClockAndAPastDateAsReview() {
        assertThat(levelOne("09:20", 50).phase()).isEqualTo(Phase.WINDOW_OPEN);
        assertThat(levelOne("09:45", 50).phase()).isEqualTo(Phase.REVIEW_ONLY);

        fileDate = TODAY.minusDays(1);
        LevelOneRun past = service("09:10").runLevelOne(USER, "account", Broker.FYERS, 50, fileDate);
        assertThat(past.phase()).isEqualTo(Phase.REVIEW_ONLY);
        assertThat(past.warnings()).anyMatch(warning -> warning.contains("is a past date"));
    }

    @Test
    void plansBeforeTheOpenFromThePreOpenFileAndThreeSessions() {
        ScalpPlan plan = planFirstGainer("09:12");

        assertThat(plan.symbol()).isEqualTo("G1");
        assertThat(plan.riskReward()).isEqualByComparingTo("2");
        assertThat(plan.sessions()).isEqualTo(3);
        assertThat(plan.todayIntervalMinutes()).isNull();
        StockContext context = levelTwoStocks.getFirst();
        assertThat(context.today()).isNull();
        assertThat(context.previousSession().date()).isEqualTo(TODAY.minusDays(1));
        assertThat(context.previousCandles()).hasSize(75);
        assertThat(context.previousCandles().getFirst().start()).isEqualTo("09:15");
        assertThat(context.previousCandles().getLast().start()).isEqualTo("15:25");
        assertThat(context.earlierSessions()).extracting(session -> session.summary().date())
                .containsExactly(TODAY.minusDays(2), TODAY.minusDays(3));
        assertThat(context.earlierSessions()).allMatch(session -> session.candles().size() == 75);
        assertThat(levelTwoRequests()).singleElement().matches(request -> request.interval() == CandleInterval.FIVE_MINUTES
                && !request.to().isAfter(TODAY.atStartOfDay(IST).toInstant()));
    }

    @Test
    void addsTodaysCompletedOneMinuteCandlesBefore918() {
        ScalpPlan plan = planFirstGainer("09:17:30");

        var today = levelTwoStocks.getFirst().today();
        assertThat(today.intervalMinutes()).isEqualTo(1);
        assertThat(today.quote()).isEqualTo(quote);
        // The 9:17 candle is still forming, so it is left out.
        assertThat(today.candles()).extracting(PreOpenScalp.IntradayCandle::start).containsExactly("09:15", "09:16");
        assertThat(plan.todayIntervalMinutes()).isEqualTo(1);
        assertThat(plan.todayCandles()).isEqualTo(2);
        assertThat(levelTwoRequests()).anyMatch(request -> request.interval() == CandleInterval.MINUTE);
    }

    @Test
    void addsTodaysCompletedThreeMinuteCandlesFrom918() {
        planFirstGainer("09:20:30");
        var today = levelTwoStocks.getFirst().today();
        assertThat(today.intervalMinutes()).isEqualTo(3);
        assertThat(today.candles()).extracting(PreOpenScalp.IntradayCandle::start).containsExactly("09:15");
    }

    @Test
    void plansWithoutTodaysDataWhenTheBrokerHasNone() {
        quote = null;
        historyFailures.add("TODAY");
        ScalpPlan plan = planFirstGainer("09:30");
        assertThat(levelTwoStocks.getFirst().today()).isNull();
        assertThat(plan.todayIntervalMinutes()).isNull();
    }

    @Test
    void neverAddsLiveDataToAPastDate() {
        fileDate = TODAY.minusDays(1);
        var service = service("10:00");
        var run = service.runLevelOne(USER, "account", Broker.FYERS, 50, fileDate);
        historyRequests.clear();
        ScalpPlan plan = service.runLevelTwo(USER, "account", run, "G1").plan();
        assertThat(plan.todayIntervalMinutes()).isNull();
        assertThat(levelTwoStocks.getFirst().today()).isNull();
        assertThat(levelTwoStocks.getFirst().previousSession().date()).isEqualTo(fileDate.minusDays(1));
        assertThat(historyRequests).allMatch(request -> request.interval() == CandleInterval.FIVE_MINUTES);
    }

    @Test
    void checksTheEntryAgainstTheLastPriceOnceTheMarketIsOpen() {
        quote = new LiveQuote(new BigDecimal("110"), null, null, null, null, null, null, null, null);
        draft = plan(Direction.LONG, "109.5", "109", "111");
        assertThat(planFirstGainer("09:30").decision()).isEqualTo(Direction.LONG);
        assertThat(planFirstGainer("09:12").trigger()).contains("more than 5% away from the pre-open price");
    }

    @Test
    void givesEveryStockItsCircuitFromTheCompleteBandList() {
        completeList = new NsePriceBandList.DailyList(TODAY, Map.of("G1", new BigDecimal("2")), Set.of("G2"),
                Instant.EPOCH);
        var service = service("09:12");
        LevelOneRun run = service.runLevelOne(USER, "account", Broker.FYERS, 50, TODAY);
        assertThat(run.warnings()).noneMatch(warning -> warning.contains("price band"));

        ScalpPlan banded = service.runLevelTwo(USER, "account", run, "G1").plan();
        assertThat(banded.circuitLimits().upper()).isEqualByComparingTo("102");
        assertThat(banded.circuitRisk()).isNotNull();
        assertThat(levelTwoStocks.getLast().circuitLimits().bandPercent()).isEqualByComparingTo("2");
        // NSE lists G2 without a fixed band, so its circuit is not known.
        assertThat(service.runLevelTwo(USER, "account", run, "G2").plan().circuitLimits()).isNull();
    }

    @Test
    void prefersTheCompleteListOverTheChangeReport() {
        completeList = new NsePriceBandList.DailyList(TODAY, Map.of("G1", new BigDecimal("2")), Set.of(),
                Instant.EPOCH);
        bandReport = bands(band("G1", "EQ", "5", "10"));
        ScalpPlan plan = planFirstGainer("09:12");
        assertThat(plan.circuitLimits().bandPercent()).isEqualByComparingTo("2");
    }

    @Test
    void carriesEachBandChangeAsEvidence() {
        bandReport = bands(band("G1", "EQ", "5", "10"));
        LevelOneRun run = levelOne("09:10", 50);
        assertThat(sentGainers.getFirst().priceBand().priority()).isEqualTo(NsePriceBandChanges.Priority.MEDIUM);
        assertThat(run.warnings()).anyMatch(warning -> warning.contains("No NSE complete price band list"));
    }

    @Test
    void keepsAPlanThatRunsIntoTheCircuitAndFlagsItAsAStrongRisk() {
        bandReport = bands(band("G1", "EQ", "5", "2"));
        draft = plan(Direction.LONG, "101", "100", "103");
        ScalpPlan pastTheCircuit = planFirstGainer("09:12");
        assertThat(pastTheCircuit.decision()).isEqualTo(Direction.LONG);
        assertThat(pastTheCircuit.entry()).isEqualByComparingTo("101");
        assertThat(pastTheCircuit.circuitLimits().upper()).isEqualByComparingTo("102");
        assertThat(pastTheCircuit.circuitRisk().side()).isEqualTo(PreOpenScalp.CircuitSide.UPPER);
        assertThat(pastTheCircuit.circuitRisk().warning()).startsWith("Strong risk: this LONG trade is at its upper circuit of ₹102.00")
                .contains("The target ₹103.00 is beyond the upper circuit");

        draft = plan(Direction.LONG, "101.8", "101", "102");
        ScalpPlan tooLittleRoom = planFirstGainer("09:12");
        assertThat(tooLittleRoom.decision()).isEqualTo(Direction.LONG);
        assertThat(tooLittleRoom.circuitRisk().room()).isEqualByComparingTo("0.2");
        assertThat(tooLittleRoom.circuitRisk().warning()).contains("only ₹0.20 (0.20%) of room above the entry")
                .contains("less than the ₹0.80 risk to the stop")
                .contains("does not have sufficient room for profit");

        draft = plan(Direction.SHORT, "99", "100", "97");
        assertThat(planFirstGainer("09:12").circuitRisk().warning()).contains("SHORT trade is at its lower circuit of ₹98.00")
                .contains("The target ₹97.00 is beyond the lower circuit");

        draft = plan(Direction.LONG, "101", "100.5", "102");
        assertThat(planFirstGainer("09:12").circuitRisk()).isNull();
    }

    @Test
    void turnsInconsistentPricesIntoNoTrade() {
        for (PlanDraft wrong : List.of(plan(Direction.LONG, "101", "102", "103"),
                plan(Direction.SHORT, "101", "102", "103"), plan(Direction.LONG, "200", "199", "203"),
                plan(Direction.LONG, null, "99", "103"))) {
            draft = wrong;
            ScalpPlan plan = planFirstGainer("09:12");
            assertThat(plan.decision()).isEqualTo(Direction.NO_TRADE);
            assertThat(plan.entry()).isNull();
            assertThat(plan.trigger()).startsWith("No trade. Level 2");
        }
    }

    @Test
    void keepsAPlanThatConflictsWithLevelOneAndItsReason() {
        conflict = "The gap runs into the previous high.";
        draft = plan(Direction.SHORT, "103", "104", "101");
        ScalpPlan plan = planFirstGainer("09:12");
        assertThat(plan.decision()).isEqualTo(Direction.SHORT);
        assertThat(plan.entry()).isEqualByComparingTo("103");
        assertThat(plan.levelOneBias()).isEqualTo(Direction.LONG);
        assertThat(plan.levelOneConflict()).isEqualTo(conflict);

        conflict = " ";
        draft = plan(Direction.SHORT, "103", "104", "101");
        assertThat(planFirstGainer("09:12").levelOneConflict()).isEqualTo("Level 2 did not explain the difference.");
    }

    @Test
    void showsNoConflictWhenBothLevelsAgree() {
        conflict = "Same direction.";
        draft = plan(Direction.LONG, "103", "102", "105");
        assertThat(planFirstGainer("09:12").levelOneConflict()).isNull();
    }

    @Test
    void refusesAStockOutsideTheRanking() {
        var service = service("09:12");
        var levelOne = service.runLevelOne(USER, "account", Broker.FYERS, 50, TODAY);
        assertThatThrownBy(() -> service.runLevelTwo(USER, "account", levelOne, "OUTSIDE"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(levelTwoStocks).isEmpty();
    }

    @Test
    void rejectsCandlesOnADifferentPriceBasis() {
        previousClose = 200;
        assertThatThrownBy(() -> planFirstGainer("09:12"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("corporate action");
        assertThat(levelTwoStocks).isEmpty();
    }

    private LevelOneRun levelOne(String time, int universe) {
        return service(time).runLevelOne(USER, "account", Broker.FYERS, universe, TODAY);
    }

    private ScalpPlan planFirstGainer(String time) {
        var service = service(time);
        var run = service.runLevelOne(USER, "account", Broker.FYERS, 50, TODAY);
        historyRequests.clear();
        levelTwoStocks.clear();
        return service.runLevelTwo(USER, "account", run, "G1").plan();
    }

    private List<HistoricalDataRequest> levelTwoRequests() { return List.copyOf(historyRequests); }

    private PreOpenScalpService service(String time) {
        Clock clock = Clock.fixed(TODAY.atTime(LocalTime.parse(time)).atZone(IST).toInstant(), IST);
        var approvals = new FyersIntradayApprovals(new FyersIntradayApprovals.Store() {
            @Override public void save(UUID user, FyersIntradayApprovals.DailyList list) { }
            @Override public Optional<FyersIntradayApprovals.DailyList> findLatestOnOrBefore(UUID user, LocalDate date) {
                return Optional.ofNullable(approved);
            }
        }, clock);
        var bands = new NsePriceBandChanges(new NsePriceBandChanges.Store() {
            @Override public void save(UUID user, NsePriceBandChanges.DailyChanges changes) { }
            @Override public Optional<NsePriceBandChanges.DailyChanges> find(UUID user, LocalDate date) {
                return Optional.ofNullable(bandReport).filter(report -> report.effectiveDate().equals(date));
            }
        }, clock);
        var bandList = new NsePriceBandList(new NsePriceBandList.Store() {
            @Override public void save(UUID user, NsePriceBandList.DailyList list) { }
            @Override public Optional<NsePriceBandList.DailyList> find(UUID user, LocalDate date) {
                return Optional.ofNullable(completeList).filter(list -> list.effectiveDate().equals(date));
            }
        }, clock);
        return new PreOpenScalpService((user, date) -> date.equals(fileDate) ? rows : List.of(), approvals, bands,
                bandList, user -> {
            levelOneUser = user;
            return levelOne();
        }, levelTwo(), (context, instruments) -> instruments.stream()
                .map(instrument -> new LiveMarketDataInstrument(instrument, "NSE:" + instrument.symbol() + "-EQ",
                        MarketDataInstrumentKind.EQUITY)).toList(), (context, request) -> {
            historyRequests.add(request);
            return candles(request);
        }, () -> (user, symbol) -> Optional.ofNullable(quote), clock, Duration.ZERO);
    }

    private PreOpenLevelOnePort levelOne() {
        return new PreOpenLevelOnePort() {
            @Override public String model() { return levelOneModel; }
            @Override public List<Selection> select(List<Mover> gainers, int gainerCount, List<Mover> losers,
                    int loserCount) {
                sentGainers = gainers;
                sentLosers = losers;
                if (levelOneAnswer != null) return levelOneAnswer;
                var result = new ArrayList<Selection>();
                gainers.stream().limit(gainerCount).forEach(mover ->
                        result.add(new Selection(mover.symbol(), Direction.LONG, 90 - result.size(), "gap")));
                losers.stream().limit(loserCount).forEach(mover ->
                        result.add(new Selection(mover.symbol(), Direction.SHORT, 95 - result.size(), "gap")));
                return result;
            }
        };
    }

    private PreOpenLevelTwoPort levelTwo() {
        return new PreOpenLevelTwoPort() {
            @Override public String model() { return "openrouter:test"; }
            @Override public PlanDraft plan(LocalDate tradingDate, StockContext stock) {
                levelTwoStocks.add(stock);
                return draft;
            }
        };
    }

    private PlanDraft plan(Direction direction, String entry, String stop, String target) {
        return new PlanDraft(direction, number(entry), number(stop), number(target), Conviction.MEDIUM,
                "Break of 101", "Previous high", "Gap fill", conflict);
    }

    private static NsePriceBandChanges.DailyChanges bands(NsePriceBandChanges.BandChange... changes) {
        return new NsePriceBandChanges.DailyChanges(TODAY, List.of(changes), Instant.EPOCH);
    }

    private static NsePriceBandChanges.BandChange band(String symbol, String series, String from, String to) {
        return NsePriceBandChanges.BandChange.of(symbol, series, symbol, new BigDecimal(from), new BigDecimal(to));
    }

    private static BigDecimal number(String value) { return value == null ? null : new BigDecimal(value); }

    private static Set<String> symbols(int gainers, int losers) {
        return Stream.concat(IntStream.rangeClosed(1, gainers).mapToObj(index -> "G" + index),
                IntStream.rangeClosed(1, losers).mapToObj(index -> "L" + index)).collect(Collectors.toSet());
    }

    /** G1 and L1 move most. Moves stay within 3 percent, so the test plans are near the pre-open price. */
    private static List<PreOpenRow> rows(int gainers, int losers) {
        var rows = new ArrayList<PreOpenRow>();
        for (int index = 1; index <= gainers; index++) {
            BigDecimal change = BigDecimal.valueOf(31 - index).movePointLeft(1);
            rows.add(row("G" + index, "100", BigDecimal.valueOf(100).add(change).toPlainString(), change.toPlainString()));
        }
        for (int index = 1; index <= losers; index++) {
            BigDecimal change = BigDecimal.valueOf(31 - index).movePointLeft(1);
            rows.add(row("L" + index, "100", BigDecimal.valueOf(100).subtract(change).toPlainString(),
                    change.negate().toPlainString()));
        }
        return rows;
    }

    private static PreOpenRow row(String symbol, String previousClose, String price, String percentChange) {
        var detail = new PreOpenAuctionDetail(new BigDecimal(previousClose), new BigDecimal(price), 500L,
                new BigDecimal(price), 400L, new BigDecimal(price), 1000L, null, number(percentChange),
                new BigDecimal(price), 1000L, null, null, null, null, new BigDecimal("150"), new BigDecimal("80"));
        return new PreOpenRow(UUID.randomUUID(), TODAY, symbol, 1, "{}", detail, UPLOADED);
    }

    /**
     * Five-minute requests get three earlier sessions, a pre-open candle that must be ignored, and today's candle that
     * must never be used. One- and three-minute requests get today's candles up to the request's end, the last one
     * still forming.
     */
    private List<Candle> candles(HistoricalDataRequest request) {
        String symbol = request.instrument().symbol();
        boolean today = request.interval() != CandleInterval.FIVE_MINUTES;
        if (historyFailures.contains(today ? "TODAY" : symbol)) throw new IllegalStateException("History unavailable");
        var candles = new ArrayList<Candle>();
        if (today) {
            long minutes = request.interval() == CandleInterval.MINUTE ? 1 : 3;
            for (var start = request.from(); start.isBefore(request.to()); start = start.plus(Duration.ofMinutes(minutes)))
                candles.add(candle(request, start));
            return candles;
        }
        LocalDate before = request.to().atZone(IST).toLocalDate();
        for (int day = 3; day >= 1; day--) {
            var start = before.minusDays(day).atTime(9, 15).atZone(IST);
            candles.add(candle(request, start.minusMinutes(10).toInstant()));
            for (int index = 0; index < 75; index++) candles.add(candle(request, start.plusMinutes(5L * index).toInstant()));
        }
        candles.add(candle(request, before.atTime(9, 15).atZone(IST).toInstant()));
        return candles;
    }

    private Candle candle(HistoricalDataRequest request, Instant time) {
        BigDecimal close = BigDecimal.valueOf(previousClose);
        return new Candle(request.instrument(), time, close, close.add(BigDecimal.ONE), close.subtract(BigDecimal.ONE),
                close, 100, null);
    }
}
