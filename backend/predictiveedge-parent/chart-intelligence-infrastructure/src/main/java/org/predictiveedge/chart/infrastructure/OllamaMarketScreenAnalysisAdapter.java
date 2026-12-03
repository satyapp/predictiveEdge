package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.predictiveedge.broker.spi.BrokerContext;
import org.predictiveedge.chart.application.MarketScreenHistoricalAnalysisService;
import org.predictiveedge.chart.application.MarketScreenOllamaAnalysisPort;
import org.predictiveedge.chart.application.PreOpenOllamaAnalysis;
import org.predictiveedge.chart.application.ScreenerRunRecorder;
import org.predictiveedge.chart.application.StageOneActivityStore;
import org.predictiveedge.chart.application.StageOneAiResult;
import org.predictiveedge.chart.domain.IntradaySetupAction;

/** Provider-neutral Stage-1 interpretation of deterministic Top Gainer/Loser historical evidence. */
public final class OllamaMarketScreenAnalysisAdapter implements MarketScreenOllamaAnalysisPort {
    private final ObjectMapper json; private final StructuredChatCompletionTransport transport;
    private final String model;
    private final LevelOneCommand command;
    private final int contextTokens;
    private final int outputTokens; private final Clock clock;
    private final StageOneIntelligenceEvidenceCollector intelligence;
    private final StageOneGoldenCopyFactory goldenCopies;
    private final StageOneActivityStore store;

    /** {@code store} may be null, in which case no run is saved even when the caller names one. */
    OllamaMarketScreenAnalysisAdapter(ObjectMapper json, StructuredChatCompletionTransport transport,
            String model, int outputTokens, int contextTokens, Clock clock,
            StageOneIntelligenceEvidenceCollector intelligence, StageOneGoldenCopyFactory goldenCopies,
            StageOneActivityStore store, LevelOneCommand command) {
        this.json = Objects.requireNonNull(json); this.transport = Objects.requireNonNull(transport);
        this.model = required(model, "Model");
        this.command = Objects.requireNonNull(command);
        this.contextTokens = contextTokens;
        this.outputTokens = outputTokens; this.clock = Objects.requireNonNull(clock);
        this.intelligence = Objects.requireNonNull(intelligence);
        this.goldenCopies = Objects.requireNonNull(goldenCopies);
        this.store = store;
    }

    /**
     * Fetches evidence for every candidate in parallel, collates each stock from its stored evidence, then asks the
     * model. With a run, the candidates are saved as selections of that run before fetching, and each candidate's
     * analysis is saved after the model answers.
     */
    @Override
    public StageOneAiResult analyze(UUID userId, String brokerAccountId,
            MarketScreenHistoricalAnalysisService.Result result, ScreenerRunRecorder.ScreenerRun run) {
        BrokerContext brokerContext = BrokerContext.withoutCredentials(userId, brokerAccountId);
        StageOneStoreEvidenceWriter saved = run == null || store == null ? null
                : new StageOneStoreEvidenceWriter(store, json, run.searchId(), userId, run.category(),
                        clock.instant());
        EvidenceStage stage = saved == null ? new InMemoryEvidenceStage() : saved;
        // A saved search gives each selected stock its pre-open row for the trading day as pre-open evidence.
        StageOneIntelligenceEvidenceCollector collector = saved == null ? intelligence
                : intelligence.withPreOpenRows(store, userId, run.searchId());
        // Each analysed stock's FYERS candles, already loaded for the analysis, become a compact intraday summary that
        // serves as its market-data and historical evidence. The full history never reaches the model.
        Map<String, ObjectNode> analysedSummaries = new LinkedHashMap<>();
        result.analyses().forEach(value -> analysedSummaries.put(
                value.observation().symbol().trim().toUpperCase(Locale.ROOT),
                IntradaySessionSummary.build(json, value.candles(), result.analysisCutoff(), value.assessment())));
        ObjectNode evidence = collector.collect(
                result.ranking().candidates().stream().map(value -> value.symbol()).toList(),
                result.analysisCutoff(), brokerContext, stage, analysedSummaries);
        Map<String, String> expected = new LinkedHashMap<>();
        result.ranking().candidates().forEach(value -> expected.put(value.symbol(), "INSUFFICIENT_EVIDENCE"));
        result.analyses().forEach(value -> expected.put(value.assessment().symbol(), stance(value.assessment().action())));
        try {
            var outcome = command.analyze(result, evidence, expected, run != null, transport, model,
                    outputTokens, contextTokens);
            var cautions = new ArrayList<String>();
            outcome.analysis().path("warnings").forEach(warning -> cautions.add(warning.asText()));
            var candidates = new ArrayList<PreOpenOllamaAnalysis.CandidateInterpretation>();
            for (JsonNode stock : outcome.analysis().path("stockAnalyses")) {
                var recommendation = stock.path("recommendation");
                String stance = switch (recommendation.path("action").asText()) {
                    case "BUY" -> "LONG_WATCH";
                    case "SELL" -> "SHORT_WATCH";
                    case "INSUFFICIENT_DATA" -> "INSUFFICIENT_EVIDENCE";
                    default -> recommendation.path("action").asText();
                };
                var warnings = new ArrayList<String>();
                stock.path("warnings").forEach(warning -> warnings.add(warning.asText()));
                candidates.add(new PreOpenOllamaAnalysis.CandidateInterpretation(stock.path("symbol").asText(),
                        stance, stock.path("summary").asText(), recommendation.path("entryTrigger").asText(),
                        String.join(" ", warnings)));
            }
            var markets = outcome.analysis().path("marketAssessments");
            String tone = markets.isEmpty() ? "NO_SETUP" : markets.path(0).path("marketTrend").asText();
            var summaries = new java.util.LinkedHashSet<String>();
            for (JsonNode market : markets) {
                if (!tone.equals(market.path("marketTrend").asText())) tone = "MIXED";
                summaries.add(market.path("summary").asText());
            }
            String overview = summaries.isEmpty() ? "No candidates with sufficient evidence for Level 1 analysis."
                    : String.join(" ", summaries);
            var analysis = new PreOpenOllamaAnalysis(model, clock.instant(), outcome.invoked(), tone,
                    overview, candidates, cautions);
            if (saved != null) saved.recordAnalyses(analysis);
            return goldenCopies.freeze(result.screenType().name(), command.version(),
                    json.writeValueAsString(outcome.snapshot()), analysis, json.writeValueAsString(outcome.analysis()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException(transport.provider() + " returned invalid structured analysis", failure);
        }
    }

    /** Keeps deterministic identity and direction authoritative without discarding useful model explanations. */
    static List<PreOpenOllamaAnalysis.CandidateInterpretation> reconcileCandidates(
            JsonNode content, Map<String, String> expected, List<String> cautions) {
        return reconcileCandidates(content, expected, cautions, "Ollama");
    }

    private static List<PreOpenOllamaAnalysis.CandidateInterpretation> reconcileCandidates(
            JsonNode content, Map<String, String> expected, List<String> cautions, String provider) {
        String label = "openrouter".equalsIgnoreCase(provider) ? "OpenRouter" : provider;
        Map<String, PreOpenOllamaAnalysis.CandidateInterpretation> accepted = new LinkedHashMap<>();
        for (JsonNode value : content.path("candidates")) {
            String rawSymbol = value.path("symbol").asText();
            String symbol = normalizeSymbol(rawSymbol);
            if (!expected.containsKey(symbol)) {
                cautions.add(label + " returned unknown symbol " + rawSymbol + "; it was ignored.");
                continue;
            }
            if (accepted.containsKey(symbol)) {
                cautions.add(label + " duplicated " + symbol + "; only the first explanation was retained.");
                continue;
            }
            String deterministicStance = expected.get(symbol);
            String proposedStance = value.path("stance").asText().trim().toUpperCase(Locale.ROOT);
            if (!deterministicStance.equals(proposedStance)) {
                cautions.add(label + " proposed " + proposedStance + " for " + symbol
                        + "; deterministic stance " + deterministicStance + " was retained.");
            }
            accepted.put(symbol, new PreOpenOllamaAnalysis.CandidateInterpretation(symbol,
                    deterministicStance, value.path("thesis").asText(),
                    value.path("confirmation").asText(), value.path("risk").asText()));
        }
        var reconciled = new ArrayList<PreOpenOllamaAnalysis.CandidateInterpretation>();
        expected.forEach((symbol, stance) -> {
            var candidate = accepted.get(symbol);
            if (candidate != null) {
                reconciled.add(candidate);
                return;
            }
            cautions.add(label + " omitted " + symbol + "; a deterministic-only row was retained.");
            reconciled.add(new PreOpenOllamaAnalysis.CandidateInterpretation(symbol, stance,
                    label + " returned no explanation for this stock; only deterministic screening evidence is available.",
                    "Review the deterministic confirmation rule before taking any action.",
                    "AI interpretation is missing; treat this row as incomplete evidence."));
        });
        return List.copyOf(reconciled);
    }

    private static String normalizeSymbol(String value) {
        String symbol = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if (symbol.startsWith("NSE:")) symbol = symbol.substring(4);
        if (symbol.endsWith("-EQ")) symbol = symbol.substring(0, symbol.length() - 3);
        return symbol;
    }

    private static String stance(IntradaySetupAction value) { return switch (value) {
        case BUY_CANDIDATE -> "LONG_WATCH"; case SELL_CANDIDATE -> "SHORT_WATCH"; case WAIT -> "WAIT";
        case NO_TRADE -> "NO_TRADE"; case INSUFFICIENT_EVIDENCE -> "INSUFFICIENT_EVIDENCE"; }; }
    private static String required(String value, String label) { if (value == null || value.isBlank()) throw new IllegalStateException(label + " is missing"); return value.trim(); }
}
