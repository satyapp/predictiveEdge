package org.predictiveedge.chart.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.predictiveedge.broker.domain.Candle;
import org.predictiveedge.broker.domain.HistoricalDataRequest;
import org.predictiveedge.broker.domain.LiveMarketDataInstrument;
import org.predictiveedge.broker.domain.MarketDataInstrumentKind;
import org.predictiveedge.chart.application.PreOpenQuoteSource.PreOpenQuote;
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

class PreOpenScalpServiceTest {
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);
    private static final UUID USER = UUID.randomUUID();

    private List<PreOpenQuote> quotes = quotes(30, 30);
    private FyersIntradayApprovals.DailyList approved;
    private NsePriceBandChanges.DailyChanges bandReport;
    private NsePriceBandList.DailyList completeList;
    private int previousClose = 100;
    private final List<HistoricalDataRequest> historyRequests = new ArrayList<>();
    private final List<StockContext> levelTwoStocks = new ArrayList<>();
    private Boolean sessionOpen;
    private String conflict = "";
    private PlanDraft draft = plan(Direction.LONG, "101", "100", "103");
    private List<Selection> levelOneAnswer;

    @Test
    void selectsTenGainersAndTenLosersAndRanksThemByScore() {
        LevelOneRun run = service("09:10").runLevelOne(USER);

        assertThat(run.phase()).isEqualTo(Phase.FINAL);
        assertThat(run.tradingDate()).isEqualTo(TODAY);
        assertThat(run.stocks()).hasSize(20);
        assertThat(run.stocks()).filteredOn(stock -> stock.mover().side() == Side.GAINER).hasSize(10);
        assertThat(run.stocks()).extracting(PreOpenScalp.SelectedStock::rank)
                .containsExactlyElementsOf(IntStream.rangeClosed(1, 20).boxed().toList());
        assertThat(run.stocks()).extracting(PreOpenScalp.SelectedStock::score)
                .isSortedAccordingTo(java.util.Comparator.reverseOrder());
        assertThat(run.warnings()).singleElement().asString().contains("No NSE price band list or band change report");
    }

    @Test
    void scansWidenedEquityStocksOutsideTheNiftyAndCarriesEachBandChange() {
        bandReport = bands(band("SMALL", "EQ", "5", "20"), band("TFT", "BE", "5", "20"), band("G1", "EQ", "5", "10"),
                band("NARROW", "EQ", "10", "5"));
        quotes.add(quote("SMALL", 104));
        quotes.add(quote("TFT", 104.5));
        quotes.add(quote("NARROW", 104.6));

        LevelOneRun run = service("09:10").runLevelOne(USER);

        assertThat(run.universeStocks()).isEqualTo(61);
        assertThat(run.stocks()).extracting(stock -> stock.mover().symbol()).contains("SMALL", "G1")
                .doesNotContain("TFT", "NARROW");
        assertThat(run.stocks()).filteredOn(stock -> stock.mover().symbol().equals("G1")).singleElement()
                .satisfies(stock -> assertThat(stock.mover().priceBand().priority())
                        .isEqualTo(NsePriceBandChanges.Priority.MEDIUM));
        assertThat(run.warnings()).anyMatch(warning -> warning.contains("outside the Nifty 500")
                && warning.contains("SMALL"));
    }

    @Test
    void givesEveryStockItsCircuitFromTheCompleteBandList() {
        completeList = new NsePriceBandList.DailyList(TODAY, java.util.Map.of("G1", new BigDecimal("2")), Set.of("G2"),
                Instant.EPOCH);
        draft = plan(Direction.LONG, "101", "100", "103");
        var service = service("09:12");
        LevelOneRun run = service.runLevelOne(USER);
        assertThat(run.warnings()).anyMatch(warning -> warning.contains("No NSE price band change report"));

        ScalpPlan banded = service.runLevelTwo(USER, "account", run, "G1").plan();
        assertThat(banded.circuitLimits().upper()).isEqualByComparingTo("102");
        assertThat(banded.circuitRisk()).isNotNull();
        assertThat(levelTwoStocks.getLast().circuitLimits().bandPercent()).isEqualByComparingTo("2");
        // NSE lists G2 without a fixed band, so its circuit is not known.
        assertThat(service.runLevelTwo(USER, "account", run, "G2").plan().circuitLimits()).isNull();
    }

    @Test
    void prefersTheCompleteListOverTheChangeReport() {
        completeList = new NsePriceBandList.DailyList(TODAY, java.util.Map.of("G1", new BigDecimal("2")), Set.of(),
                Instant.EPOCH);
        bandReport = bands(band("G1", "EQ", "5", "10"));
        ScalpPlan plan = planFirstGainer();
        assertThat(plan.circuitLimits().bandPercent()).isEqualByComparingTo("2");
    }

    @Test
    void keepsAPlanThatRunsIntoTheCircuitAndFlagsItAsAStrongRisk() {
        bandReport = bands(band("G1", "EQ", "5", "2"));
        draft = plan(Direction.LONG, "101", "100", "103");
        ScalpPlan pastTheCircuit = planFirstGainer();
        assertThat(pastTheCircuit.decision()).isEqualTo(Direction.LONG);
        assertThat(pastTheCircuit.entry()).isEqualByComparingTo("101");
        assertThat(pastTheCircuit.circuitLimits().upper()).isEqualByComparingTo("102");
        assertThat(pastTheCircuit.circuitRisk().side()).isEqualTo(PreOpenScalp.CircuitSide.UPPER);
        assertThat(pastTheCircuit.circuitRisk().warning()).startsWith("Strong risk: this LONG trade is at its upper circuit of ₹102.00")
                .contains("The target ₹103.00 is beyond the upper circuit");

        draft = plan(Direction.LONG, "101.8", "101", "102");
        ScalpPlan tooLittleRoom = planFirstGainer();
        assertThat(tooLittleRoom.decision()).isEqualTo(Direction.LONG);
        assertThat(tooLittleRoom.circuitRisk().room()).isEqualByComparingTo("0.2");
        assertThat(tooLittleRoom.circuitRisk().warning()).contains("only ₹0.20 (0.20%) of room above the entry")
                .contains("less than the ₹0.80 risk to the stop")
                .contains("does not have sufficient room for profit");

        draft = plan(Direction.SHORT, "99", "100", "97");
        assertThat(planFirstGainer().circuitRisk().warning()).contains("SHORT trade is at its lower circuit of ₹98.00")
                .contains("The target ₹97.00 is beyond the lower circuit");

        draft = plan(Direction.LONG, "101", "100.5", "102");
        assertThat(planFirstGainer().circuitRisk()).isNull();
    }

    @Test
    void fillsTheListFromTheOtherSideWhenOneSideIsShort() {
        quotes = quotes(30, 3);
        for (int index = 4; index <= 30; index++) quotes.add(quote("L" + index, 100));
        LevelOneRun run = service("09:10").runLevelOne(USER);
        assertThat(run.stocks()).hasSize(20).filteredOn(stock -> stock.mover().side() == Side.LOSER).hasSize(3);
    }

    @Test
    void ignoresInventedAndRepeatedSymbolsAndSaysTheListIsShort() {
        levelOneAnswer = List.of(new Selection("G1", Direction.LONG, 60, "ok"),
                new Selection("G1", Direction.LONG, 50, "repeat"), new Selection("MADEUP", Direction.LONG, 99, "no"));
        LevelOneRun run = service("09:10").runLevelOne(USER);
        assertThat(run.stocks()).extracting(stock -> stock.mover().symbol()).containsExactly("G1");
        assertThat(run.warnings()).anyMatch(warning -> warning.contains("1 usable stocks instead of 20"));
    }

    @Test
    void refusesToRankAPartialScan() {
        quotes = quotes(20, 20);
        assertThatThrownBy(() -> service("09:10").runLevelOne(USER)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("only 40 of 60 stocks");
    }

    @Test
    void refusesToRunBeforeThePreOpenSessionAndWarnsAroundIt() {
        assertThatThrownBy(() -> service("08:59").runLevelOne(USER)).isInstanceOf(IllegalArgumentException.class);
        assertThat(service("09:05").runLevelOne(USER).warnings()).anyMatch(warning -> warning.contains("indicative"));
        assertThat(sessionOpen).isFalse();
        assertThat(service("09:20").runLevelOne(USER).phase()).isEqualTo(Phase.WINDOW_OPEN);
        assertThat(sessionOpen).isTrue();
        assertThat(service("09:44").runLevelOne(USER).phase()).isEqualTo(Phase.WINDOW_OPEN);
        assertThat(service("09:45").runLevelOne(USER).phase()).isEqualTo(Phase.REVIEW_ONLY);
    }

    @Test
    void scansOnlyApprovedNiftyStocksWhenAnApprovalListWasUploaded() {
        approved = new FyersIntradayApprovals.DailyList(TODAY, Set.of("G1", "L1", "OUTSIDE"), Instant.EPOCH);
        LevelOneRun run = service("09:10").runLevelOne(USER);
        assertThat(run.universeStocks()).isEqualTo(2);
        assertThat(run.stocks()).extracting(stock -> stock.mover().symbol()).containsExactlyInAnyOrder("G1", "L1");
    }

    @Test
    void givesLevelTwoOneStockWithOnlyItsEarlierSessions() {
        ScalpPlan plan = planFirstGainer();

        assertThat(plan.symbol()).isEqualTo("G1");
        assertThat(plan.riskReward()).isEqualByComparingTo("2");
        assertThat(historyRequests).hasSize(1).allMatch(request -> request.instrument().symbol().equals("G1")
                && !request.to().isAfter(TODAY.atStartOfDay(IST).toInstant()));
        assertThat(levelTwoStocks).hasSize(1);
        StockContext context = levelTwoStocks.getFirst();
        assertThat(context.stock().mover().symbol()).isEqualTo("G1");
        assertThat(context.previousSession().date()).isEqualTo(TODAY.minusDays(1));
        assertThat(context.previousCandles()).hasSize(75);
        assertThat(context.previousCandles().getFirst().start()).isEqualTo("09:15");
        assertThat(context.previousCandles().getLast().start()).isEqualTo("15:25");
        assertThat(context.earlierSessions()).extracting(PreOpenScalp.SessionSummary::date)
                .containsExactly(TODAY.minusDays(2));
    }

    @Test
    void turnsInconsistentPricesIntoNoTrade() {
        for (PlanDraft wrong : List.of(plan(Direction.LONG, "101", "102", "103"),
                plan(Direction.SHORT, "101", "102", "103"), plan(Direction.LONG, "200", "199", "203"),
                plan(Direction.LONG, null, "99", "103"))) {
            draft = wrong;
            ScalpPlan plan = planFirstGainer();
            assertThat(plan.decision()).isEqualTo(Direction.NO_TRADE);
            assertThat(plan.entry()).isNull();
            assertThat(plan.trigger()).startsWith("No trade. Level 2");
        }
    }

    @Test
    void keepsAPlanThatConflictsWithLevelOneAndItsReason() {
        conflict = "The gap runs into the previous high.";
        draft = plan(Direction.SHORT, "103", "104", "101");
        ScalpPlan plan = planFirstGainer();
        assertThat(plan.decision()).isEqualTo(Direction.SHORT);
        assertThat(plan.entry()).isEqualByComparingTo("103");
        assertThat(plan.levelOneBias()).isEqualTo(Direction.LONG);
        assertThat(plan.levelOneConflict()).isEqualTo(conflict);

        conflict = " ";
        draft = plan(Direction.SHORT, "103", "104", "101");
        assertThat(planFirstGainer().levelOneConflict()).isEqualTo("Level 2 did not explain the difference.");
    }

    @Test
    void showsNoConflictWhenBothLevelsAgree() {
        conflict = "Same direction.";
        draft = plan(Direction.LONG, "103", "102", "105");
        assertThat(planFirstGainer().levelOneConflict()).isNull();
    }

    @Test
    void refusesAStockOutsideTheRanking() {
        var service = service("09:12");
        var levelOne = service.runLevelOne(USER);
        assertThatThrownBy(() -> service.runLevelTwo(USER, "account", levelOne, "OUTSIDE"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(levelTwoStocks).isEmpty();
    }

    @Test
    void rejectsCandlesOnADifferentPriceBasis() {
        previousClose = 200;
        assertThatThrownBy(this::planFirstGainer)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("corporate action");
        assertThat(levelTwoStocks).isEmpty();
    }

    private ScalpPlan planFirstGainer() {
        var service = service("09:12");
        return service.runLevelTwo(USER, "account", service.runLevelOne(USER), "G1").plan();
    }

    private PreOpenScalpService service(String time) {
        Clock clock = Clock.fixed(TODAY.atTime(LocalTime.parse(time)).atZone(IST).toInstant(), IST);
        Set<String> universe = IntStream.rangeClosed(1, 30).boxed()
                .flatMap(index -> java.util.stream.Stream.of("G" + index, "L" + index)).collect(Collectors.toSet());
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
        return new PreOpenScalpService(() -> universe, () -> (user, symbols, date, open) -> {
            sessionOpen = open;
            return quotes.stream().filter(quote -> symbols.contains(quote.symbol())).toList();
        }, approvals, bands, bandList, levelOne(), levelTwo(), (context, instruments) -> instruments.stream()
                .map(instrument -> new LiveMarketDataInstrument(instrument, "NSE:" + instrument.symbol() + "-EQ",
                        MarketDataInstrumentKind.EQUITY)).toList(), (context, request) -> {
            historyRequests.add(request);
            return candles(request);
        }, clock);
    }

    private PreOpenLevelOnePort levelOne() {
        return new PreOpenLevelOnePort() {
            @Override public String model() { return "ollama:test"; }
            @Override public List<Selection> select(List<Mover> gainers, int gainerCount, List<Mover> losers,
                    int loserCount) {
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

    /** Moves stay within 3 percent, so the test plans are near the pre-open price. */
    private static List<PreOpenQuote> quotes(int gainers, int losers) {
        var quotes = new ArrayList<PreOpenQuote>();
        for (int index = 1; index <= gainers; index++) quotes.add(quote("G" + index, 100 + (31 - index) * 0.1));
        for (int index = 1; index <= losers; index++) quotes.add(quote("L" + index, 100 - (31 - index) * 0.1));
        return quotes;
    }

    private static PreOpenQuote quote(String symbol, double price) {
        return new PreOpenQuote(symbol, BigDecimal.valueOf(100), BigDecimal.valueOf(price), 1000L, null, null);
    }

    /** Two earlier sessions, a pre-open candle that must be ignored, and today's candle that must never be used. */
    private List<Candle> candles(HistoricalDataRequest request) {
        var candles = new ArrayList<Candle>();
        for (int day = 2; day >= 1; day--) {
            var start = TODAY.minusDays(day).atTime(9, 15).atZone(IST);
            candles.add(candle(request, start.minusMinutes(10).toInstant()));
            for (int index = 0; index < 75; index++) candles.add(candle(request, start.plusMinutes(5L * index).toInstant()));
        }
        candles.add(candle(request, TODAY.atTime(9, 15).atZone(IST).toInstant()));
        return candles;
    }

    private Candle candle(HistoricalDataRequest request, Instant time) {
        BigDecimal close = BigDecimal.valueOf(previousClose);
        return new Candle(request.instrument(), time, close, close.add(BigDecimal.ONE), close.subtract(BigDecimal.ONE),
                close, 100, null);
    }
}
