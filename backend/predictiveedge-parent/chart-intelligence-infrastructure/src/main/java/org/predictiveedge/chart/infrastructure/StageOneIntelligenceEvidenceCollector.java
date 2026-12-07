package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import org.predictiveedge.chart.application.StageOneActivityStore;
import org.predictiveedge.decision.domain.DecisionResourceType;
import org.predictiveedge.broker.domain.Candle;
import org.predictiveedge.broker.domain.CandleInterval;
import org.predictiveedge.broker.domain.HistoricalDataRequest;
import org.predictiveedge.broker.domain.Instrument;
import org.predictiveedge.broker.spi.BrokerContext;
import org.predictiveedge.broker.spi.LiveMarketDataInstrumentResolver;
import org.predictiveedge.intelligence.connector.EvidenceDomain;
import org.predictiveedge.intelligence.connector.EvidenceFetchStatus;
import org.predictiveedge.intelligence.connector.EvidenceQuery;
import org.predictiveedge.intelligence.connector.EvidenceRoute;
import org.predictiveedge.intelligence.connector.EvidenceSource;
import org.predictiveedge.intelligence.connector.IntelligenceDataConnector;
import org.predictiveedge.intelligence.connector.IntelligenceSourcePlan;
import org.predictiveedge.intelligence.connector.ProviderEvidence;

/**
 * Builds the complete twelve-module evidence envelope used by Stage-1 and preserved for Stage-2.
 *
 * <p>The work runs in three kinds of threads. Each evidence domain (data type) has its own group of fetch workers,
 * and every (stock, domain) pair is fetched by exactly one worker. A worker writes its result to the
 * {@link EvidenceStage} before it finishes. When every domain for a stock has been written, a collator thread reads
 * that stock back from the stage and builds its package. In a persisted run the stage is the database, so the
 * package is built from stored rows, not from the fetch results held in memory. The envelope lists stocks in the
 * order they were given.</p>
 *
 * <p>A failed fetch or write stops the run: the first failure is rethrown after the running work has settled.</p>
 */
final class StageOneIntelligenceEvidenceCollector {
    static final String SCHEMA_VERSION = "stage-one-golden-copy-v1";
    static final int DEFAULT_WORKERS_PER_DATA_TYPE = 2;
    static final int COLLATOR_THREADS = 2;
    /**
     * Domains not requested for intraday analysis for now. They are not fetched, so no source is called for them; their
     * stored evidence stays empty. Re-enable them here when they are needed again.
     */
    static final Set<EvidenceDomain> NOT_FETCHED_FOR_INTRADAY = Set.of(
            EvidenceDomain.MACRO_AND_ECONOMIC, EvidenceDomain.CORPORATE_ACTIONS,
            EvidenceDomain.CHART_PATTERNS, EvidenceDomain.INSTITUTIONAL_FLOWS);
    private static final List<EvidenceDomain> FETCHED_DOMAINS = Arrays.stream(EvidenceDomain.values())
            .filter(domain -> !NOT_FETCHED_FOR_INTRADAY.contains(domain)).toList();
    /** Calendar days of daily candles requested for historical evidence (FYERS allows up to 366 per call). */
    static final int DAILY_HISTORY_DAYS = 90;
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    private static final LocalTime NSE_EQUITY_CLOSE = LocalTime.of(15, 30);
    private static final Duration SESSION_BAR_LENGTH = Duration.ofMinutes(5);

    private final IntelligenceDataConnector connector;
    private final ObjectMapper json;
    private final int workersPerDataType;
    /** Resolves the FYERS symbol for a daily-candle request. Null leaves historical fetches without a request. */
    private final LiveMarketDataInstrumentResolver instruments;

    StageOneIntelligenceEvidenceCollector(IntelligenceDataConnector connector, ObjectMapper json) {
        this(connector, json, DEFAULT_WORKERS_PER_DATA_TYPE);
    }

    StageOneIntelligenceEvidenceCollector(IntelligenceDataConnector connector, ObjectMapper json,
            int workersPerDataType) {
        this(connector, json, workersPerDataType, null);
    }

    StageOneIntelligenceEvidenceCollector(IntelligenceDataConnector connector, ObjectMapper json,
            LiveMarketDataInstrumentResolver instruments) {
        this(connector, json, DEFAULT_WORKERS_PER_DATA_TYPE, instruments);
    }

    StageOneIntelligenceEvidenceCollector(IntelligenceDataConnector connector, ObjectMapper json,
            int workersPerDataType, LiveMarketDataInstrumentResolver instruments) {
        this.connector = Objects.requireNonNull(connector, "Intelligence data connector is required");
        this.json = Objects.requireNonNull(json, "Object mapper is required");
        if (workersPerDataType < 1) throw new IllegalArgumentException("At least one worker per data type is required");
        this.workersPerDataType = workersPerDataType;
        this.instruments = instruments;
    }

    /**
     * The same collector, except that the pre-open evidence of each stock of the search comes from that stock's row
     * in the user's pre-open run for the search's trading day.
     */
    StageOneIntelligenceEvidenceCollector withPreOpenRows(StageOneActivityStore store, UUID userId, UUID searchId) {
        return new StageOneIntelligenceEvidenceCollector(
                new PreOpenRowEvidenceConnector(connector, store, userId, searchId), json, workersPerDataType, instruments);
    }

    ObjectNode collect(Collection<String> symbols, Instant cutoff) {
        return collect(symbols, cutoff, null);
    }

    /** Collects in memory, without saving. */
    ObjectNode collect(Collection<String> symbols, Instant cutoff, BrokerContext brokerContext) {
        return collect(symbols, cutoff, brokerContext, new InMemoryEvidenceStage());
    }

    /** Fetches every stock in parallel, stores each result in {@code stage}, and returns the collated envelope. */
    ObjectNode collect(Collection<String> symbols, Instant cutoff, BrokerContext brokerContext, EvidenceStage stage) {
        return collect(symbols, cutoff, brokerContext, stage, Map.of());
    }

    /**
     * As {@link #collect(Collection, Instant, BrokerContext, EvidenceStage)}, but a stock with candles in
     * {@code analysedCandles} (keyed by upper-case symbol) gets its FYERS market data from today's bars among them, with
     * no source call. Other stocks, or stocks without today's bars, are fetched through the connector.
     */
    ObjectNode collect(Collection<String> symbols, Instant cutoff, BrokerContext brokerContext, EvidenceStage stage,
            Map<String, List<Candle>> analysedCandles) {
        return collect(symbols, cutoff, brokerContext, stage, analysedCandles, false);
    }

    ObjectNode collect(Collection<String> symbols, Instant cutoff, BrokerContext brokerContext, EvidenceStage stage,
            Map<String, List<Candle>> analysedCandles, boolean realTime) {
        Objects.requireNonNull(analysedCandles, "Analysed candles are required");
        Objects.requireNonNull(cutoff, "Evidence cutoff is required");
        Objects.requireNonNull(stage, "Evidence stage is required");
        ObjectNode root = json.createObjectNode();
        root.put("schema_version", SCHEMA_VERSION);
        root.put("evidence_cutoff", cutoff.toString());
        root.put("required_module_count", DecisionResourceType.values().length);
        ArrayNode requiredModules = root.putArray("required_modules");
        for (DecisionResourceType resource : DecisionResourceType.values()) requiredModules.add(resource.name());
        ArrayNode stocks = root.putArray("stocks");
        List<String> distinct = symbols.stream()
                .map(symbol -> Objects.requireNonNull(symbol, "Symbol is required").trim().toUpperCase(Locale.ROOT))
                .distinct()
                .toList();
        if (distinct.isEmpty()) return root;
        stage.begin(distinct);
        runParallel(distinct, cutoff, brokerContext, stage, analysedCandles, realTime).forEach(stocks::add);
        return root;
    }

    private List<ObjectNode> runParallel(List<String> symbols, Instant cutoff, BrokerContext brokerContext,
            EvidenceStage stage, Map<String, List<Candle>> analysedCandles, boolean realTime) {
        Map<EvidenceDomain, ExecutorService> groups = new EnumMap<>(EvidenceDomain.class);
        ExecutorService collators = Executors.newFixedThreadPool(COLLATOR_THREADS, threads("stage1-collator"));
        try {
            for (EvidenceDomain domain : FETCHED_DOMAINS) {
                groups.put(domain, Executors.newFixedThreadPool(workersPerDataType,
                        threads("stage1-fetch-" + domain.name())));
            }
            List<CompletableFuture<ObjectNode>> packages = new ArrayList<>();
            for (String symbol : symbols) {
                Map<EvidenceDomain, CompletableFuture<Void>> writes = new EnumMap<>(EvidenceDomain.class);
                for (EvidenceDomain domain : FETCHED_DOMAINS) {
                    writes.put(domain, CompletableFuture.runAsync(
                            () -> fetchAndWrite(symbol, domain, cutoff, brokerContext, analysedCandles.get(symbol),
                                    stage, realTime),
                            groups.get(domain)));
                }
                packages.add(CompletableFuture.allOf(writes.values().toArray(CompletableFuture[]::new))
                        .thenApplyAsync(done -> collate(symbol, stage), collators));
            }
            awaitAll(packages);
            return packages.stream().map(CompletableFuture::join).toList();
        } finally {
            groups.values().forEach(ExecutorService::shutdownNow);
            collators.shutdownNow();
        }
    }

    private void fetchAndWrite(String symbol, EvidenceDomain domain, Instant cutoff,
            BrokerContext brokerContext, List<Candle> analysedCandles, EvidenceStage stage, boolean realTime) {
        ArrayNode values = json.createArrayNode();
        List<ProviderEvidence> results = null;
        if (domain == EvidenceDomain.MARKET_DATA) {
            List<Candle> bars = sessionBars(analysedCandles, cutoff, cutoff, realTime);
            if (!bars.isEmpty()) results = reusedSessionEvidence(domain, bars, cutoff);
        }
        if (results == null) {
            HistoricalDataRequest history = switch (domain) {
                case HISTORICAL_AND_PREDICTIVE -> dailyHistoryRequest(symbol, cutoff, brokerContext);
                case MARKET_DATA -> sessionIntradayRequest(symbol, cutoff, brokerContext);
                default -> null;
            };
            results = connector.fetch(domain, new EvidenceQuery(symbol, query(domain, symbol), cutoff, brokerContext,
                    history, Map.of()));
        }
        results.forEach(value -> values.add(provider(value, cutoff, realTime)));
        stage.write(symbol, domain, values);
    }

    /** Waits for every future, then rethrows the first failure with its original type. */
    private static void awaitAll(List<CompletableFuture<ObjectNode>> packages) {
        try {
            CompletableFuture.allOf(packages.toArray(CompletableFuture[]::new)).join();
        } catch (CompletionException failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("Stage-1 evidence collection failed", cause);
        }
    }

    private static ThreadFactory threads(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private ObjectNode collate(String symbol, EvidenceStage stage) {
        Map<EvidenceDomain, ArrayNode> stored = stage.read(symbol);
        Map<EvidenceDomain, ArrayNode> evidence = new EnumMap<>(EvidenceDomain.class);
        for (EvidenceDomain domain : EvidenceDomain.values()) {
            evidence.put(domain, stored.getOrDefault(domain, json.createArrayNode()));
        }

        ObjectNode stock = json.createObjectNode();
        stock.put("symbol", symbol);
        ObjectNode evidenceByDomain = stock.putObject("evidence_by_domain");
        for (EvidenceDomain domain : EvidenceDomain.values()) evidenceByDomain.set(domain.name(), evidence.get(domain));

        ArrayNode modules = stock.putArray("intelligence_modules");
        for (DecisionResourceType resource : DecisionResourceType.values()) {
            ObjectNode module = modules.addObject();
            module.put("module", resource.name());
            ArrayNode domains = module.putArray("evidence_domains");
            int available = 0;
            for (EvidenceDomain domain : IntelligenceSourcePlan.domainsFor(resource)) {
                domains.add(domain.name());
                if (hasSuccess(evidence.get(domain))) available++;
            }
            module.put("evidence_coverage", available == 0 ? "NO_EVIDENCE"
                    : available == domains.size() ? "ALL_DOMAINS_HAVE_EVIDENCE" : "PARTIAL_EVIDENCE");
            module.put("decision_resource_ready", false);
            module.put("readiness_detail", "Evidence coverage is not a governed decision-resource readiness result");
            module.put("available_domain_count", available);
            module.put("required_domain_count", domains.size());
        }
        return stock;
    }

    /** Daily candles for the last {@link #DAILY_HISTORY_DAYS} days up to the cutoff, from the FYERS instrument. */
    private HistoricalDataRequest dailyHistoryRequest(String symbol, Instant cutoff, BrokerContext brokerContext) {
        if (instruments == null || brokerContext == null) return null;
        try {
            var resolved = instruments.resolve(brokerContext, List.of(new Instrument("NSE", symbol))).getFirst();
            return new HistoricalDataRequest(resolved.instrument(), resolved.providerInstrumentId(),
                    CandleInterval.DAY, cutoff.minus(Duration.ofDays(DAILY_HISTORY_DAYS)), cutoff, false, false);
        } catch (RuntimeException unresolved) {
            // Without a resolved FYERS symbol the historical source is unavailable, and the plan falls through.
            return null;
        }
    }

    /** Live runs pass through the day's bars. File runs preserve their point-in-time view. */
    private static List<Candle> sessionBars(List<Candle> candles, Instant cutoff, Instant availableBy, boolean realTime) {
        if (candles == null || candles.isEmpty()) return List.of();
        LocalDate marketDate = LocalDate.ofInstant(cutoff, MARKET_ZONE);
        Instant sessionOpen = marketDate.atTime(9, 15).atZone(MARKET_ZONE).toInstant();
        return candles.stream()
                .filter(candle -> LocalDate.ofInstant(candle.timestamp(), MARKET_ZONE).equals(marketDate))
                .filter(candle -> realTime || (!candle.timestamp().isBefore(sessionOpen)
                        && !barEnd(candle).isAfter(availableBy)))
                .toList();
    }

    private static Instant barEnd(Candle candle) {
        return candle.timestamp().plus(SESSION_BAR_LENGTH);
    }

    /**
     * Today's FYERS bars that the analysis already loaded, recorded as the first source's evidence. FYERS is the first
     * source for market data, so the rest of the plan is recorded as SKIPPED, as the composite does once an earlier
     * source succeeds. Returns {@code null} when FYERS is not the first source.
     */
    private static List<ProviderEvidence> reusedSessionEvidence(EvidenceDomain domain, List<Candle> bars,
            Instant fetchedAt) {
        List<EvidenceRoute> routes = IntelligenceSourcePlan.routesFor(domain).stream()
                .sorted(Comparator.comparingInt(EvidenceRoute::priority)).toList();
        if (routes.isEmpty() || routes.get(0).source() != EvidenceSource.FYERS) return null;
        var results = new ArrayList<ProviderEvidence>();
        for (int index = 0; index < routes.size(); index++) {
            EvidenceRoute route = routes.get(index);
            results.add(index == 0
                    ? new ProviderEvidence(domain, route.source(), route.role(), EvidenceFetchStatus.SUCCESS,
                            fetchedAt, bars, "Today's FYERS bars from this run's analysis; no extra FYERS call")
                    : new ProviderEvidence(domain, route.source(), route.role(), EvidenceFetchStatus.SKIPPED,
                            fetchedAt, null, "Not called: an earlier source returned usable evidence"));
        }
        return List.copyOf(results);
    }

    /** Five-minute candles from this session's open up to the cutoff, from the FYERS instrument. */
    private HistoricalDataRequest sessionIntradayRequest(String symbol, Instant cutoff, BrokerContext brokerContext) {
        if (instruments == null || brokerContext == null) return null;
        Instant sessionOpen = cutoff.atZone(MARKET_ZONE).toLocalDate().atTime(9, 15).atZone(MARKET_ZONE).toInstant();
        if (!sessionOpen.isBefore(cutoff)) return null;
        try {
            var resolved = instruments.resolve(brokerContext, List.of(new Instrument("NSE", symbol))).getFirst();
            return new HistoricalDataRequest(resolved.instrument(), resolved.providerInstrumentId(),
                    CandleInterval.FIVE_MINUTES, sessionOpen, cutoff, false, false);
        } catch (RuntimeException unresolved) {
            return null;
        }
    }

    /** Five-minute bars as the broker supplied them: [timestamp, open, high, low, close, volume]. */
    private ObjectNode intradayView(List<Candle> candles, Instant reference) {
        if (candles.isEmpty()) return null;
        ObjectNode view = json.createObjectNode();
        view.put("bar_interval", "5M");
        view.put("bar_format", "[bar start timestamp, open, high, low, close, volume]");
        view.put("bar_status_reference", reference.toString());
        var sorted = candles.stream().sorted(Comparator.comparing(Candle::timestamp)).toList();
        var closed = sorted.stream().map(StageOneIntelligenceEvidenceCollector::barEnd)
                .filter(end -> !end.isAfter(reference)).toList();
        view.put("completed_bars", closed.size());
        if (!closed.isEmpty()) view.put("observedAt", closed.getLast().toString());
        ArrayNode bars = view.putArray("bars");
        sorted.forEach(candle -> bars.addArray()
                .add(candle.timestamp().toString()).add(candle.open()).add(candle.high()).add(candle.low())
                .add(candle.close()).add(candle.volume()));
        return view;
    }

    /** Compact daily view of candles: [market date, open, high, low, close, volume]. */
    private ObjectNode dailyView(List<Candle> candles, Instant cutoff) {
        var completed = candles.stream()
                .filter(candle -> !dailyClose(candle).isAfter(cutoff))
                .sorted(Comparator.comparing(Candle::timestamp)).toList();
        if (completed.isEmpty()) return null;
        ObjectNode view = json.createObjectNode();
        view.put("bar_interval", "1D");
        view.put("bar_format", "[market date, open, high, low, close, volume]");
        view.put("completed_bars", completed.size());
        view.put("observedAt", dailyClose(completed.getLast()).toString());
        ArrayNode bars = view.putArray("bars");
        completed.forEach(candle -> bars.addArray()
                .add(LocalDate.ofInstant(candle.timestamp(), MARKET_ZONE).toString())
                .add(candle.open().setScale(2, RoundingMode.HALF_UP))
                .add(candle.high().setScale(2, RoundingMode.HALF_UP))
                .add(candle.low().setScale(2, RoundingMode.HALF_UP))
                .add(candle.close().setScale(2, RoundingMode.HALF_UP))
                .add(candle.volume()));
        return view;
    }

    private static Instant dailyClose(Candle candle) {
        return LocalDate.ofInstant(candle.timestamp(), MARKET_ZONE)
                .atTime(NSE_EQUITY_CLOSE).atZone(MARKET_ZONE).toInstant();
    }

    private ObjectNode provider(ProviderEvidence value, Instant cutoff, boolean realTime) {
        ObjectNode evidence = json.createObjectNode();
        evidence.put("domain", value.domain().name());
        evidence.put("source", value.source().name());
        evidence.put("role", value.role().name());
        evidence.put("status", value.status().name());
        evidence.put("fetched_at", value.fetchedAt().toString());
        if (value.payload() == null) evidence.putNull("payload");
        else if (value.payload() instanceof List<?> rows && !rows.isEmpty() && rows.getFirst() instanceof Candle) {
            List<Candle> candles = rows.stream().map(Candle.class::cast).toList();
            Instant knownBy = cutoff.isBefore(value.fetchedAt()) ? cutoff : value.fetchedAt();
            var payload = value.domain() == EvidenceDomain.MARKET_DATA
                    ? intradayView(sessionBars(candles, cutoff, knownBy, realTime),
                            realTime ? value.fetchedAt() : knownBy)
                    : dailyView(candles, knownBy);
            if (payload == null) {
                return evidence.put("status", EvidenceFetchStatus.UNAVAILABLE.name()).putNull("payload")
                        .put("detail", "No candles were available for the selected analysis");
            }
            evidence.set("payload", payload);
        } else evidence.set("payload", json.valueToTree(value.payload()));
        evidence.put("detail", value.detail());
        return evidence;
    }

    private static boolean hasSuccess(ArrayNode evidence) {
        for (var value : evidence) {
            if (EvidenceFetchStatus.SUCCESS.name().equals(value.path("status").asText())) return true;
        }
        return false;
    }

    private static String query(EvidenceDomain domain, String symbol) {
        return switch (domain) {
            case TECHNICAL_ANALYSIS -> "technical analysis for " + symbol;
            case FUNDAMENTAL_ANALYSIS -> "SWOT strengths weaknesses opportunities threats for " + symbol;
            case MARKET_DEPTH -> "live bid ask market depth for " + symbol;
            case PRE_OPEN_ANALYSIS -> "current pre-open market state for " + symbol;
            default -> domain.name().replace('_', ' ').toLowerCase(Locale.ROOT) + " for " + symbol;
        };
    }
}
