package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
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
            EvidenceDomain.MACRO_AND_ECONOMIC, EvidenceDomain.CORPORATE_ACTIONS, EvidenceDomain.FUNDAMENTAL_ANALYSIS,
            EvidenceDomain.CHART_PATTERNS, EvidenceDomain.INSTITUTIONAL_FLOWS);
    private static final List<EvidenceDomain> FETCHED_DOMAINS = Arrays.stream(EvidenceDomain.values())
            .filter(domain -> !NOT_FETCHED_FOR_INTRADAY.contains(domain)).toList();
    /** Calendar days of daily candles requested for historical evidence (FYERS allows up to 366 per call). */
    static final int DAILY_HISTORY_DAYS = 90;
    /** Completed sessions before the cutoff's session whose five-minute bars go with the market data. */
    static final int PRIOR_SESSIONS = 3;
    /** Calendar days searched for those sessions: enough to span weekends and exchange holidays. */
    static final int PRIOR_SESSION_LOOKBACK_DAYS = 10;
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    private static final LocalTime NSE_EQUITY_OPEN = LocalTime.of(9, 15);
    private static final LocalTime NSE_EQUITY_CLOSE = LocalTime.of(15, 30);
    private static final DateTimeFormatter BAR_TIME = DateTimeFormatter.ofPattern("HH:mm");
    record IntradayInterval(CandleInterval candleInterval, int minutes) {
        private static final LocalTime SWITCH_TIME = LocalTime.of(11, 30);

        static IntradayInterval at(Instant requestedAt) {
            return requestedAt.atZone(MARKET_ZONE).toLocalTime().isAfter(SWITCH_TIME)
                    ? new IntradayInterval(CandleInterval.FIVE_MINUTES, 5)
                    : new IntradayInterval(CandleInterval.THREE_MINUTES, 3);
        }

        String label() { return minutes + "M"; }
        Duration duration() { return Duration.ofMinutes(minutes); }
    }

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
        return collect(symbols, cutoff, brokerContext, stage, false);
    }

    ObjectNode collect(Collection<String> symbols, Instant cutoff, BrokerContext brokerContext, EvidenceStage stage,
            boolean realTime) {
        return collect(symbols, cutoff, brokerContext, stage, realTime, IntradayInterval.at(cutoff));
    }

    ObjectNode collect(Collection<String> symbols, Instant cutoff, BrokerContext brokerContext, EvidenceStage stage,
            boolean realTime, IntradayInterval interval) {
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
        runParallel(distinct, cutoff, brokerContext, stage, realTime, interval).forEach(stocks::add);
        return root;
    }

    private List<ObjectNode> runParallel(List<String> symbols, Instant cutoff, BrokerContext brokerContext,
            EvidenceStage stage, boolean realTime, IntradayInterval interval) {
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
                            () -> fetchAndWrite(symbol, domain, cutoff, brokerContext, stage, realTime, interval),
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
            BrokerContext brokerContext, EvidenceStage stage, boolean realTime, IntradayInterval interval) {
        ArrayNode values = json.createArrayNode();
        HistoricalDataRequest history = switch (domain) {
            case HISTORICAL_AND_PREDICTIVE -> dailyHistoryRequest(symbol, cutoff, brokerContext);
            case MARKET_DATA -> sessionIntradayRequest(symbol, cutoff, brokerContext, interval);
            default -> null;
        };
        var results = connector.fetch(domain, new EvidenceQuery(symbol, query(domain, symbol), cutoff, brokerContext,
                history, Map.of()));
        ObjectNode priorSessions = domain == EvidenceDomain.MARKET_DATA && history != null
                ? priorSessions(symbol, cutoff, brokerContext) : null;
        results.forEach(value -> {
            ObjectNode row = provider(value, cutoff, realTime, interval);
            if (priorSessions != null && row.path("payload") instanceof ObjectNode payload
                    && payload.has("bar_status_reference")) payload.set("prior_sessions", priorSessions.deepCopy());
            values.add(row);
        });
        stage.write(symbol, domain, values);
    }

    /**
     * Five-minute bars of the last {@link #PRIOR_SESSIONS} completed sessions before the cutoff's session, or null
     * when no source returned them. They are fetched separately from the session's own bars, which may be 3-minute.
     */
    private ObjectNode priorSessions(String symbol, Instant cutoff, BrokerContext brokerContext) {
        HistoricalDataRequest request = priorSessionsRequest(symbol, cutoff, brokerContext);
        if (request == null) return null;
        var results = connector.fetch(EvidenceDomain.MARKET_DATA, new EvidenceQuery(symbol,
                query(EvidenceDomain.MARKET_DATA, symbol), cutoff, brokerContext, request, Map.of()));
        for (ProviderEvidence value : results) {
            if (value.status() == EvidenceFetchStatus.SUCCESS && value.payload() instanceof List<?> rows
                    && !rows.isEmpty() && rows.getFirst() instanceof Candle) {
                return priorSessionsView(rows.stream().map(Candle.class::cast).toList(),
                        LocalDate.ofInstant(cutoff, MARKET_ZONE));
            }
        }
        return null;
    }

    /** Five-minute candles from {@link #PRIOR_SESSION_LOOKBACK_DAYS} days back up to this session's open. */
    private HistoricalDataRequest priorSessionsRequest(String symbol, Instant cutoff, BrokerContext brokerContext) {
        if (instruments == null || brokerContext == null) return null;
        LocalDate session = LocalDate.ofInstant(cutoff, MARKET_ZONE);
        Instant from = session.minusDays(PRIOR_SESSION_LOOKBACK_DAYS).atTime(NSE_EQUITY_OPEN).atZone(MARKET_ZONE).toInstant();
        Instant to = session.atTime(NSE_EQUITY_OPEN).atZone(MARKET_ZONE).toInstant();
        try {
            var resolved = instruments.resolve(brokerContext, List.of(new Instrument("NSE", symbol))).getFirst();
            return new HistoricalDataRequest(resolved.instrument(), resolved.providerInstrumentId(),
                    CandleInterval.FIVE_MINUTES, from, to, false, false);
        } catch (RuntimeException unresolved) {
            return null;
        }
    }

    /**
     * Regular-session five-minute bars of the latest completed sessions before {@code session}, oldest first. Each
     * session lists its own high, low and close next to its bars, with bar times in IST.
     */
    private ObjectNode priorSessionsView(List<Candle> candles, LocalDate session) {
        TreeMap<LocalDate, List<Candle>> byDate = candles.stream()
                .filter(candle -> {
                    var at = candle.timestamp().atZone(MARKET_ZONE);
                    return at.toLocalDate().isBefore(session) && !at.toLocalTime().isBefore(NSE_EQUITY_OPEN)
                            && at.toLocalTime().isBefore(NSE_EQUITY_CLOSE);
                })
                .sorted(Comparator.comparing(Candle::timestamp))
                .collect(Collectors.groupingBy(candle -> LocalDate.ofInstant(candle.timestamp(), MARKET_ZONE),
                        TreeMap::new, Collectors.toList()));
        if (byDate.isEmpty()) return null;
        while (byDate.size() > PRIOR_SESSIONS) byDate.pollFirstEntry();
        ObjectNode view = json.createObjectNode();
        view.put("bar_interval", "5M");
        view.put("bar_format", "[bar start time IST, open, high, low, close, volume]");
        view.put("usage", "Completed earlier sessions, oldest first, for multi-day context such as prior highs and"
                + " lows, tested levels, trend and typical volume. They are not part of the current session: do not"
                + " use them for session VWAP, the opening range or current-session bar counts.");
        ArrayNode sessions = view.putArray("sessions");
        byDate.forEach((date, bars) -> {
            ObjectNode day = sessions.addObject();
            day.put("date", date.toString());
            day.put("bar_count", bars.size());
            day.put("open", price(bars.getFirst().open()));
            day.put("high", bars.stream().map(Candle::high).max(BigDecimal::compareTo).map(StageOneIntelligenceEvidenceCollector::price).orElseThrow());
            day.put("low", bars.stream().map(Candle::low).min(BigDecimal::compareTo).map(StageOneIntelligenceEvidenceCollector::price).orElseThrow());
            day.put("close", price(bars.getLast().close()));
            day.put("volume", bars.stream().mapToLong(Candle::volume).sum());
            ArrayNode rows = day.putArray("bars");
            bars.forEach(candle -> rows.addArray()
                    .add(candle.timestamp().atZone(MARKET_ZONE).toLocalTime().format(BAR_TIME))
                    .add(price(candle.open())).add(price(candle.high())).add(price(candle.low()))
                    .add(price(candle.close())).add(candle.volume()));
        });
        return view;
    }

    private static BigDecimal price(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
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
    private static List<Candle> sessionBars(List<Candle> candles, Instant cutoff, Instant availableBy,
            boolean realTime, Duration barLength) {
        if (candles == null || candles.isEmpty()) return List.of();
        LocalDate marketDate = LocalDate.ofInstant(cutoff, MARKET_ZONE);
        Instant sessionOpen = marketDate.atTime(9, 15).atZone(MARKET_ZONE).toInstant();
        Instant sessionClose = marketDate.atTime(NSE_EQUITY_CLOSE).atZone(MARKET_ZONE).toInstant();
        return candles.stream()
                .filter(candle -> !candle.timestamp().isBefore(sessionOpen) && candle.timestamp().isBefore(sessionClose))
                .filter(candle -> !(realTime ? candle.timestamp() : candle.timestamp().plus(barLength)).isAfter(availableBy))
                .toList();
    }

    /** Candles at the selected interval from this session's open up to the cutoff. */
    private HistoricalDataRequest sessionIntradayRequest(String symbol, Instant cutoff, BrokerContext brokerContext,
            IntradayInterval interval) {
        if (instruments == null || brokerContext == null) return null;
        Instant sessionOpen = cutoff.atZone(MARKET_ZONE).toLocalDate().atTime(9, 15).atZone(MARKET_ZONE).toInstant();
        if (!sessionOpen.isBefore(cutoff)) return null;
        try {
            var resolved = instruments.resolve(brokerContext, List.of(new Instrument("NSE", symbol))).getFirst();
            return new HistoricalDataRequest(resolved.instrument(), resolved.providerInstrumentId(),
                    interval.candleInterval(), sessionOpen, cutoff, false, false);
        } catch (RuntimeException unresolved) {
            return null;
        }
    }

    private ObjectNode intradayView(List<Candle> candles, Instant reference, IntradayInterval interval) {
        if (candles.isEmpty()) return null;
        ObjectNode view = json.createObjectNode();
        view.put("bar_interval", interval.label());
        view.put("bar_format", "[bar start timestamp, open, high, low, close, volume]");
        view.put("bar_status_reference", reference.toString());
        var sorted = candles.stream().sorted(Comparator.comparing(Candle::timestamp)).toList();
        var closed = sorted.stream().map(candle -> candle.timestamp().plus(interval.duration()))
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

    private ObjectNode provider(ProviderEvidence value, Instant cutoff, boolean realTime, IntradayInterval interval) {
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
                    ? intradayView(sessionBars(candles, cutoff, knownBy, realTime, interval.duration()), knownBy, interval)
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
