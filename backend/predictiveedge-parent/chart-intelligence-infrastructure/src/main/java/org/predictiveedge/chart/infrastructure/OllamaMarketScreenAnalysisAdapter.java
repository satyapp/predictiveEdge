package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.predictiveedge.broker.spi.BrokerContext;
import org.predictiveedge.chart.application.FiaReviewEvidence;
import org.predictiveedge.chart.application.MarketScreenHistoricalAnalysisService;
import org.predictiveedge.chart.application.MarketScreenOllamaAnalysisPort;
import org.predictiveedge.chart.application.PreOpenOllamaAnalysis;
import org.predictiveedge.chart.application.ScreenerRunRecorder;
import org.predictiveedge.chart.application.StageOneActivityStore;
import org.predictiveedge.chart.application.StageOneAiResult;
import org.predictiveedge.chart.application.StockAnalysisViews;
import org.predictiveedge.chart.domain.IntradaySetupAction;
import org.predictiveedge.chart.domain.MarketScreenType;
import org.predictiveedge.chart.infrastructure.StageOneIntelligenceEvidenceCollector.IntradayInterval;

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
    private final JdbcStockAnalysisViewStore views;

    /** {@code store} may be null, in which case no run is saved even when the caller names one. */
    OllamaMarketScreenAnalysisAdapter(ObjectMapper json, StructuredChatCompletionTransport transport,
            String model, int outputTokens, int contextTokens, Clock clock,
            StageOneIntelligenceEvidenceCollector intelligence, StageOneGoldenCopyFactory goldenCopies,
            StageOneActivityStore store, LevelOneCommand command, JdbcStockAnalysisViewStore views) {
        this.json = Objects.requireNonNull(json); this.transport = Objects.requireNonNull(transport);
        this.model = required(model, "Model");
        this.command = Objects.requireNonNull(command);
        this.contextTokens = contextTokens;
        this.outputTokens = outputTokens; this.clock = Objects.requireNonNull(clock);
        this.intelligence = Objects.requireNonNull(intelligence);
        this.goldenCopies = Objects.requireNonNull(goldenCopies);
        this.store = store;
        this.views = views;
    }

    /**
     * Fetches evidence for every candidate in parallel, collates each stock from its stored evidence, then asks the
     * model. With a run, the candidates are saved as selections of that run before fetching, and each candidate's
     * analysis is saved after the model answers.
     */
    @Override
    public StageOneAiResult analyze(UUID userId, String brokerAccountId,
            MarketScreenHistoricalAnalysisService.Result result, ScreenerRunRecorder.ScreenerRun run) {
        return analyze(userId, brokerAccountId, result, run, -1);
    }

    @Override
    public StageOneAiResult analyze(UUID userId, String brokerAccountId,
            MarketScreenHistoricalAnalysisService.Result result, ScreenerRunRecorder.ScreenerRun run,
            long marketPreparationMillis) {
        return analyze(userId, brokerAccountId, result, run, marketPreparationMillis, null);
    }

    @Override
    public StageOneAiResult analyze(UUID userId, String brokerAccountId,
            MarketScreenHistoricalAnalysisService.Result result, ScreenerRunRecorder.ScreenerRun run,
            long marketPreparationMillis, FiaReviewEvidence fiaReview) {
        return analyze(userId, brokerAccountId, result, run, marketPreparationMillis, fiaReview, result.analysisCutoff());
    }

    @Override
    public StageOneAiResult analyze(UUID userId, String brokerAccountId,
            MarketScreenHistoricalAnalysisService.Result result, ScreenerRunRecorder.ScreenerRun run,
            long marketPreparationMillis, FiaReviewEvidence fiaReview, Instant analysisRequestedAt) {
        return analyze(userId, brokerAccountId, result, run, marketPreparationMillis, fiaReview, analysisRequestedAt, null);
    }

    @Override
    public StageOneAiResult analyze(UUID userId, String brokerAccountId,
            MarketScreenHistoricalAnalysisService.Result result, ScreenerRunRecorder.ScreenerRun run,
            long marketPreparationMillis, FiaReviewEvidence fiaReview, Instant analysisRequestedAt,
            PreviousRecommendation previous) {
        var diagnostics = new AnalysisRunDiagnostics();
        var interval = IntradayInterval.at(analysisRequestedAt);
        diagnostics.duration("marketPreparation", marketPreparationMillis);
        long evidenceStarted = System.nanoTime();
        BrokerContext brokerContext = BrokerContext.withoutCredentials(userId, brokerAccountId);
        StageOneStoreEvidenceWriter saved = run == null || store == null ? null
                : new StageOneStoreEvidenceWriter(store, json, run.searchId(), userId, run.category(),
                        clock.instant());
        EvidenceStage stage = saved == null ? new InMemoryEvidenceStage() : saved;
        // A saved search gives each selected stock its pre-open row for the trading day as pre-open evidence.
        StageOneIntelligenceEvidenceCollector collector = saved == null ? intelligence
                : intelligence.withPreOpenRows(store, userId, run.searchId());
        Map<String, String> expected = new LinkedHashMap<>();
        result.ranking().candidates().forEach(value -> expected.put(value.symbol(), "INSUFFICIENT_EVIDENCE"));
        result.analyses().forEach(value -> expected.put(value.assessment().symbol(), stance(value.assessment().action())));
        try {
            ObjectNode evidence = null;
            try {
                evidence = collector.collect(result.ranking().candidates().stream().map(value -> value.symbol()).toList(),
                        result.analysisCutoff(), brokerContext, stage, run != null, interval);
            } catch (IllegalStateException failure) {
                if (!liveRun(result, run)) throw failure;
                diagnostics.fail(StockAnalysisViews.FailureStage.EVIDENCE, "EVIDENCE_COLLECTION_FAILED",
                        "The application could not finish collecting or saving the evidence.");
            } finally {
                diagnostics.elapsed("evidenceCollection", evidenceStarted);
            }
            var outcome = evidence == null ? fallback(result, expected)
                    : runCommand(result, evidence, expected, run, diagnostics, fiaReview, interval, previous);
            var cautions = new ArrayList<String>();
            outcome.analysis().path("warnings").forEach(warning -> cautions.add(warning.asText()));
            var candidates = new ArrayList<PreOpenOllamaAnalysis.CandidateInterpretation>();
            for (JsonNode stock : outcome.analysis().path("stockAnalyses")) {
                candidates.add(toCandidateInterpretation(stock));
            }
            String overview = candidates.isEmpty() ? "No candidates were available for Level 1 analysis."
                    : candidates.stream().map(candidate -> candidate.symbol() + ": " + candidate.thesis())
                            .collect(java.util.stream.Collectors.joining(" "));
            var analysis = new PreOpenOllamaAnalysis(model, clock.instant(), outcome.invoked(), "UNASSESSED",
                    overview, candidates, cautions);
            if (saved != null) {
                saved.recordAnalyses(analysis);
                var selections = saved.selectionIds();
                var stockAnalyses = outcome.analysis().path("stockAnalyses");
                for (int index = 0; index < candidates.size(); index++) {
                    var candidate = candidates.get(index);
                    UUID selectionId = selections.get(candidate.symbol());
                    if (selectionId != null)
                        views.save(selectionId, intradayView(stockAnalyses.get(index), candidate, analysis,
                                diagnostics, expected.get(candidate.symbol())));
                }
            }
            return goldenCopies.freeze(result.screenType().name(), command.version(),
                    json.writeValueAsString(outcome.snapshot()), analysis, json.writeValueAsString(outcome.analysis()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException(transport.provider() + " returned invalid structured analysis", failure);
        }
    }

    private LevelOneCommand.Result runCommand(MarketScreenHistoricalAnalysisService.Result result,
            ObjectNode evidence, Map<String, String> expected, ScreenerRunRecorder.ScreenerRun run,
            AnalysisRunDiagnostics diagnostics, FiaReviewEvidence fiaReview, IntradayInterval interval,
            PreviousRecommendation previous)
            throws com.fasterxml.jackson.core.JsonProcessingException {
        try {
            return command.analyze(result, evidence, expected, run != null, transport, model,
                    outputTokens, contextTokens, diagnostics, fiaReview, clock.instant(), interval, previous);
        } catch (IllegalStateException | com.fasterxml.jackson.core.JsonProcessingException failure) {
            if (!liveRun(result, run)) throw failure;
            if (!diagnostics.hasFailure()) diagnostics.fail(StockAnalysisViews.FailureStage.REQUEST,
                    "REQUEST_PREPARATION_FAILED", "The application could not prepare or validate the AI request.");
            return fallback(result, expected);
        }
    }

    private static boolean liveRun(MarketScreenHistoricalAnalysisService.Result result, ScreenerRunRecorder.ScreenerRun run) {
        return run != null && result.screenType() == MarketScreenType.INTRADAY_OPPORTUNITY;
    }

    private LevelOneCommand.Result fallback(MarketScreenHistoricalAnalysisService.Result result, Map<String, String> expected) {
        String reason = "Fresh AI analysis unavailable. Showing the current screener assessment.";
        var fallback = json.createObjectNode();
        fallback.putArray("warnings").add(reason);
        var stockAnalyses = fallback.putArray("stockAnalyses");
        for (String symbol : expected.keySet()) {
            var assessment = result.analyses().stream().filter(item -> symbol.equals(item.assessment().symbol()))
                    .map(MarketScreenHistoricalAnalysisService.InstrumentAnalysis::assessment).findFirst();
            String summary = assessment.filter(item -> !item.reasons().isEmpty())
                    .map(item -> String.join(" ", item.reasons())).orElse("No usable technical assessment was available.");
            var stock = stockAnalyses.addObject().put("symbol", symbol);
            stock.putArray("warnings").add(reason);
            stock.putObject("recommendation").put("action", "UNAVAILABLE").put("summary", summary)
                    .put("entryTrigger", "No fresh AI recommendation was validated.");
        }
        return new LevelOneCommand.Result(json.createObjectNode().put("analysisCutoff", result.analysisCutoff().toString()),
                fallback, false);
    }

    private StockAnalysisViews.View intradayView(JsonNode stock,
            PreOpenOllamaAnalysis.CandidateInterpretation candidate, PreOpenOllamaAnalysis analysis,
            AnalysisRunDiagnostics diagnostics, String screenerAction) throws com.fasterxml.jackson.core.JsonProcessingException {
        var trade = stock.path("recommendation");
        var action = StockAnalysisViews.Action.valueOf(trade.path("action").asText());
        var warnings = new ArrayList<String>();
        stock.path("warnings").forEach(value -> warnings.add(value.asText()));
        var evidence = new ArrayList<String>();
        trade.at("/validity/conditionsMet").forEach(item -> evidence.add(item.asText()));
        var primaryStrategy = trade.path("primaryStrategy").asText("");
        var strategies = new ArrayList<String>();
        var matches = trade.path("strategyMatches");
        for (int index = 0; index < matches.size(); index++) {
            String strategy = command.strategyIds().get(index);
            strategies.add(strategy + (matches.get(index).asBoolean() ? " · Confirmed" : " · Not confirmed")
                    + (strategy.equals(primaryStrategy) ? " · Primary" : ""));
        }
        boolean analysed = analysis.invoked() && trade.has("validity") && !stock.has("diagnosticFailure");
        var status = !analysed ? StockAnalysisViews.Status.EVIDENCE_ONLY
                : warnings.isEmpty() && action != StockAnalysisViews.Action.INSUFFICIENT_DATA
                        ? StockAnalysisViews.Status.COMPLETE : StockAnalysisViews.Status.PARTIAL;
        boolean hasPricePlan = switch (action) {
            case BUY, SELL, CONDITIONAL_BUY, CONDITIONAL_SELL -> true;
            default -> false;
        };
        var range = trade.path("entryRange");
        var entryRange = hasPricePlan && range.path("minimum").isNumber() && range.path("maximum").isNumber()
                ? new StockAnalysisViews.EntryRange(number(range.path("minimum")), number(range.path("maximum"))) : null;
        var detail = diagnostics.snapshot();
        if (stock.has("diagnosticFailure")) {
            var failure = json.treeToValue(stock.get("diagnosticFailure"), StockAnalysisViews.Failure.class);
            detail = new StockAnalysisViews.Diagnostics(StockAnalysisViews.AiResponse.NOT_REQUESTED, failure,
                    detail.elapsedMillis(), detail.aiRequests(), detail.previousFailures());
        }
        return new StockAnalysisViews.View(StockAnalysisViews.Horizon.INTRADAY, status, action, candidate.thesis(),
                candidate.confirmation(), candidate.risk(), analysed ? analysis.model() : null, analysis.generatedAt(),
                null, hasPricePlan ? number(trade.path("entryPrice")) : null,
                hasPricePlan ? number(trade.path("stopLoss")) : null, hasPricePlan ? number(trade.path("target1")) : null,
                hasPricePlan ? number(trade.path("target2")) : null, List.copyOf(evidence), List.copyOf(warnings),
                List.copyOf(strategies), detail, screenerAction, entryRange);
    }

    private static java.math.BigDecimal number(JsonNode value) {
        return value.isNumber() ? value.decimalValue() : null;
    }

    static PreOpenOllamaAnalysis.CandidateInterpretation toCandidateInterpretation(JsonNode stock) {
        var recommendation = stock.path("recommendation");
        String stance = switch (recommendation.path("action").asText()) {
            case "BUY" -> "LONG_WATCH";
            case "SELL" -> "SHORT_WATCH";
            case "INSUFFICIENT_DATA" -> "INSUFFICIENT_EVIDENCE";
            default -> recommendation.path("action").asText();
        };
        var warnings = new ArrayList<String>();
        stock.path("warnings").forEach(warning -> {
            String text = warning.asText("");
            if (!text.isBlank()) warnings.add(text);
        });
        String summary = recommendation.path("summary")
                .asText(recommendation.at("/validity/explanation").asText(stock.path("summary").asText()));
        String confirmation = recommendation.path("entryTrigger").asText("");
        if (confirmation.isBlank()) {
            // The structured result can lack a trigger when there is no actionable setup.
            confirmation = warnings.isEmpty() ? "No entry trigger was provided." : warnings.getFirst();
        }
        String invalidation = recommendation.path("invalidationCondition").asText("");
        if (!invalidation.isBlank() && !warnings.contains(invalidation)) warnings.add(invalidation);
        String risk = String.join(" ", warnings);
        if (risk.isBlank()) risk = "No candidate-specific risk warning was provided.";
        return new PreOpenOllamaAnalysis.CandidateInterpretation(stock.path("symbol").asText(), stance,
                summary.isBlank() ? "No candidate summary was provided." : summary, confirmation, risk);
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
