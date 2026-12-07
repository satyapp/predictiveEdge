package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.predictiveedge.chart.application.MarketScreenHistoricalAnalysisService;
import org.predictiveedge.chart.application.StockAnalysisViews.Failure;
import org.predictiveedge.chart.application.StockAnalysisViews.FailureStage;
import org.predictiveedge.intelligence.connector.EvidenceDomain;

/** Builds, validates and evaluates the v1.3 provider-independent Level 1 command. */
final class LevelOneCommand {
    private static final String RESOURCES = "/prompts/level1/";
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    private static final LocalTime SESSION_OPEN = LocalTime.of(9, 15);
    private static final LocalTime SESSION_CLOSE = LocalTime.of(15, 30);
    private static final int MAX_BATCH_SIZE = 5;
    private static final int REQUEST_OVERHEAD = 256;
    private static final int OUTPUT_BATCH_OVERHEAD = 512;
    private static final int OUTPUT_PER_CANDIDATE = 2200;
    private static final int OUTPUT_PER_STRATEGY = 300;
    private static final Set<String> UNKNOWN_STATUSES = Set.of("MISSING", "STALE", "INVALID", "NOT_APPLICABLE");
    /**
     * Important but not mandatory. A candidate is still analysed when these are missing; the recommendation is then
     * marked PARTIAL. Only ANALYZED or CONFLICTING for all of them makes the coverage COMPLETE.
     */
    private static final Set<String> IMPORTANT_EVIDENCE = Set.of("preOpen", "marketData",
            "historicalAndPredictive", "technicalAnalysis", "marketDepth");
    private static final Set<String> CREDENTIAL_FIELDS = Set.of("apikey", "accesstoken", "refreshtoken",
            "authorization", "clientsecret", "password", "sessiontoken", "cookie", "setcookie");
    private static final Map<EvidenceDomain, String> KEYS = Map.ofEntries(
            Map.entry(EvidenceDomain.FUNDAMENTAL_ANALYSIS, "fundamentalAnalysis"),
            Map.entry(EvidenceDomain.HISTORICAL_AND_PREDICTIVE, "historicalAndPredictive"),
            Map.entry(EvidenceDomain.INSTITUTIONAL_FLOWS, "institutionalFlows"),
            Map.entry(EvidenceDomain.MARKET_DATA, "marketData"),
            Map.entry(EvidenceDomain.MARKET_DEPTH, "marketDepth"),
            Map.entry(EvidenceDomain.NEWS_AND_SENTIMENT, "newsAndSentiment"),
            Map.entry(EvidenceDomain.TECHNICAL_ANALYSIS, "technicalAnalysis"),
            Map.entry(EvidenceDomain.PRE_OPEN_ANALYSIS, "preOpen"));

    private final ObjectMapper json;
    private final ObjectNode template;
    private final String systemPrompt;
    private final String promptVersion;
    private final String schemaVersion;
    private final String promptFingerprint;
    private final Set<String> enabledStrategyIds;
    private final ObjectNode responseSchema;
    private final Schema requestValidator;
    private final Schema responseValidator;
    private final NewsAndSentimentEnricher newsEnricher;

    LevelOneCommand(ObjectMapper json, String systemPromptOverride) {
        this(json, systemPromptOverride, "");
    }

    LevelOneCommand(ObjectMapper json, String systemPromptOverride, String enabledStrategiesOverride) {
        this(json, systemPromptOverride, enabledStrategiesOverride, "custom");
    }

    LevelOneCommand(ObjectMapper json, String systemPromptOverride, String enabledStrategiesOverride,
            String promptVersion) {
        this.json = json;
        template = resource("level1-command.json");
        this.promptVersion = promptVersion;
        if (systemPromptOverride == null || systemPromptOverride.isBlank())
            throw new IllegalStateException("Level 1 system prompt is not configured. Set PE_AI_LEVEL1_SYSTEM_PROMPT"
                    + " (predictiveedge.ai.level-one.system-prompt).");
        systemPrompt = systemPromptOverride;
        promptFingerprint = StageOneGoldenCopyFactory.sha256(systemPrompt);
        responseSchema = resource("response-schema.json");
        newsEnricher = new NewsAndSentimentEnricher(json);
        var registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
        var requestSchema = resource("request-schema.json");
        var versions = requestSchema.at("/properties/schemaVersion/enum");
        if (versions.size() != 1 || !versions.path(0).isTextual()
                || !versions.equals(responseSchema.at("/properties/schemaVersion/enum"))) {
            throw new IllegalStateException("Level 1 request and response schemas must specify the same version");
        }
        schemaVersion = versions.get(0).asText();
        Set<String> evidenceKeys = Set.copyOf(KEYS.values());
        var requestEvidence = requestSchema.at("/properties/stockCandidates/items/properties/evidence/properties");
        var responseEvidence = responseSchema.at("/properties/stockAnalyses/items/properties/evidenceAssessment/properties");
        var requestEvidenceTypes = new HashSet<String>();
        requestSchema.at("/$defs/evidence/properties/evidenceType/enum").forEach(type -> requestEvidenceTypes.add(type.asText()));
        if (!requestEvidenceTypes.equals(evidenceKeys)
                || !evidenceKeys.equals(propertyNames(requestEvidence))
                || !evidenceKeys.equals(propertyNames(responseEvidence))) {
            throw new IllegalStateException("Level 1 evidence categories must agree in the request, response and request builder");
        }
        var strategySchema = registry.getSchema(requestSchema.at("/properties/strategyConfiguration"));
        enabledStrategyIds = configureStrategies(enabledStrategiesOverride, strategySchema);
        requestValidator = registry.getSchema(requestSchema);
        responseValidator = registry.getSchema(responseSchema);
    }

    private static Set<String> propertyNames(JsonNode properties) {
        return properties.propertyStream().map(Map.Entry::getKey).collect(Collectors.toSet());
    }

    private Set<String> configureStrategies(String override, Schema schema) {
        var configuration = (ObjectNode) template.get("strategyConfiguration");
        if (override != null && !override.isBlank()) {
            try {
                configuration.set("enabledStrategies", json.reader()
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(override));
            } catch (JsonProcessingException failure) {
                throw new IllegalArgumentException("Level 1 enabled-strategies must be a JSON array");
            }
        }
        if (!schema.validate(configuration).isEmpty()) {
            throw new IllegalArgumentException(
                    "Level 1 requires at least one strategy with an uppercase ID, positive priority, and instructions");
        }
        var ids = new HashSet<String>();
        var stockProperties = responseSchema.at("/properties/stockAnalyses/items/properties");
        var evaluationIds = ((ObjectNode) stockProperties.at("/strategyEvaluations/items/properties/strategyId"))
                .putArray("enum");
        var primaryIds = ((ObjectNode) stockProperties.at("/recommendation/properties/primaryStrategy"))
                .putArray("enum");
        for (JsonNode strategy : configuration.get("enabledStrategies")) {
            String id = strategy.get("strategyId").asText();
            if (!ids.add(id)) throw new IllegalArgumentException("Level 1 strategy IDs must be unique");
            evaluationIds.add(id);
            primaryIds.add(id);
        }
        primaryIds.addNull();
        return Set.copyOf(ids);
    }

    String version() {
        return schemaVersion;
    }

    Result analyze(MarketScreenHistoricalAnalysisService.Result source, JsonNode collected,
            Map<String, String> stances, boolean realTime, StructuredChatCompletionTransport transport,
            String model, int outputTokens, int contextTokens) throws JsonProcessingException {
        return analyze(source, collected, stances, realTime, transport, model, outputTokens, contextTokens,
                new AnalysisRunDiagnostics());
    }

    Result analyze(MarketScreenHistoricalAnalysisService.Result source, JsonNode collected,
            Map<String, String> stances, boolean realTime, StructuredChatCompletionTransport transport,
            String model, int outputTokens, int contextTokens, AnalysisRunDiagnostics diagnostics)
            throws JsonProcessingException {
        long preparationStarted = System.nanoTime();
        Instant cutoff = source.analysisCutoff();
        String snapshotId = UUID.randomUUID().toString();
        var snapshot = json.createObjectNode();
        snapshot.put("snapshotId", snapshotId);
        snapshot.put("promptVersion", promptVersion);
        snapshot.put("promptFingerprint", promptFingerprint);
        JsonNode frozenEvidence = collected.deepCopy();
        redact(frozenEvidence);
        snapshot.set("collectedEvidence", frozenEvidence);
        var requests = snapshot.putArray("requests");
        var excludedCandidates = snapshot.putArray("excludedCandidates");

        var result = json.createObjectNode().put("snapshotId", snapshotId).put("schemaVersion", version())
                .put("promptVersion", promptVersion)
                .put("promptFingerprint", promptFingerprint).put("analysisLevel", "LEVEL_1")
                .put("analysisStatus", "COMPLETED").put("model", model).put("provider", transport.provider());
        var usage = result.putArray("providerUsage");
        var markets = result.putArray("marketAssessments");
        var warnings = result.putArray("warnings");
        var bySymbol = new LinkedHashMap<String, ObjectNode>();
        var candidates = json.createArrayNode();
        var shared = new LinkedHashMap<JsonNode, ObjectNode>();
        var stocks = new HashMap<String, JsonNode>();
        collected.path("stocks").forEach(stock -> stocks.put(stock.path("symbol").asText(), stock));
        var analyses = new HashMap<String, MarketScreenHistoricalAnalysisService.InstrumentAnalysis>();
        source.analyses().forEach(stock -> analyses.put(stock.assessment().symbol(), stock));
        var base = baseRequest(source, cutoff, snapshotId, realTime);
        int[] nextEvidenceId = {1};

        for (var entry : stances.entrySet()) {
            String symbol = entry.getKey();
            var analysis = analyses.get(symbol);
            var candidate = candidate(base, symbol, stocks.get(symbol), analysis,
                    cutoff, realTime, nextEvidenceId, shared);
            if ("INSUFFICIENT_EVIDENCE".equals(entry.getValue())) {
                excludedCandidates.add(candidate);
                String reason = analysis == null || analysis.assessment().reasons().isEmpty()
                        ? "No usable historical technical assessment was available."
                        : String.join(" ", analysis.assessment().reasons());
                bySymbol.put(symbol, excluded(candidate, reason, FailureStage.EVIDENCE, "TECHNICAL_EVIDENCE_MISSING"));
            } else if (IMPORTANT_EVIDENCE.stream().allMatch(key -> candidate.path("evidence").path(key).isEmpty())) {
                // Nothing to analyse: no important evidence at all, so the model is not called.
                excludedCandidates.add(candidate);
                bySymbol.put(symbol, excluded(candidate, "No important Level 1 evidence was supplied.",
                        FailureStage.EVIDENCE, "IMPORTANT_EVIDENCE_MISSING"));
            } else {
                candidates.add(candidate);
            }
        }

        int fixedBytes = bytes(systemPrompt) + bytes(write(responseSchema)) + REQUEST_OVERHEAD;
        int allowance = contextTokens - outputTokens - fixedBytes;
        diagnostics.elapsed("requestPreparation", preparationStarted);
        for (int offset = 0; offset < candidates.size();) {
            long requestStarted = System.nanoTime();
            var batch = json.createArrayNode();
            ObjectNode request = null;
            String requestJson = null;
            String requestId = UUID.randomUUID().toString();
            long outputPerCandidate = OUTPUT_PER_CANDIDATE + (long) OUTPUT_PER_STRATEGY * enabledStrategyIds.size();
            int batchLimit = (int) Math.clamp((outputTokens - OUTPUT_BATCH_OVERHEAD) / outputPerCandidate,
                    1, MAX_BATCH_SIZE);
            while (offset < candidates.size() && batch.size() < batchLimit) {
                var item = candidates.get(offset);
                batch.add(item);
                var trial = batchRequest(base, requestId, batch, shared);
                String trialJson = write(trial);
                if (bytes(trialJson) > allowance) {
                    batch.remove(batch.size() - 1);
                    if (!batch.isEmpty()) break;
                    excludedCandidates.add(item);
                    bySymbol.put(item.path("symbol").asText(),
                            excluded(item, "Evidence exceeds the configured model context budget.",
                                    FailureStage.REQUEST, "CONTEXT_BUDGET_EXCEEDED"));
                } else {
                    request = trial;
                    requestJson = trialJson;
                }
                offset++;
            }
            if (request == null) {
                diagnostics.elapsed("requestPreparation", requestStarted);
                continue;
            }
            boolean validRequest = requestValidator.validate(request).isEmpty();
            diagnostics.elapsed("requestPreparation", requestStarted);
            if (!validRequest)
                throw new IllegalStateException("Level 1 request does not match the configured schema");

            JsonNode response;
            try {
                response = completeAndValidate(transport, model, systemPrompt, request, requestJson,
                        outputTokens, usage, bySymbol, diagnostics);
            } catch (ResponseCorrectionException invalidResponse) {
                String correction = invalidResponse.correction();
                if (!"openrouter".equals(transport.provider())
                        || bytes(requestJson) + bytes(correction) > allowance) throw invalidResponse;
                response = completeAndValidate(transport, model, systemPrompt + correction, request, requestJson,
                        outputTokens, usage, bySymbol, diagnostics);
            }
            requests.add(request);
            markets.add(response.get("marketAssessment"));
            response.path("warnings").forEach(warnings::add);
        }

        var stockAnalyses = result.putArray("stockAnalyses");
        stances.keySet().forEach(symbol -> stockAnalyses.add(bySymbol.get(symbol)));
        rank(result, bySymbol);
        return new Result(snapshot, result, !requests.isEmpty());
    }

    private ObjectNode baseRequest(MarketScreenHistoricalAnalysisService.Result source, Instant cutoff,
            String snapshotId, boolean realTime) {
        var base = json.createObjectNode().put("snapshotId", snapshotId).put("analysisLevel", "LEVEL_1")
                .put("promptVersion", promptVersion).put("schemaVersion", schemaVersion);
        for (String key : java.util.List.of("strategyConfiguration",
                "riskConfiguration", "scoringConfiguration", "selectionConfiguration")) {
            base.set(key, template.get(key));
        }
        var marketTime = cutoff.atZone(MARKET_ZONE);
        LocalTime time = marketTime.toLocalTime();
        String session = !source.tradingDate().equals(marketTime.toLocalDate())
                || marketTime.getDayOfWeek().getValue() > 5
                || time.isBefore(LocalTime.of(9, 0)) || !time.isBefore(LocalTime.of(15, 30))
                ? "CLOSED" : time.isBefore(LocalTime.of(9, 15)) ? "PRE_OPEN" : "REGULAR";
        var config = base.putObject("analysisConfiguration").put("exchange", "NSE").put("segment", "EQUITY")
                .put("tradingStyle", "INTRADAY").put("analysisDate", source.tradingDate().toString())
                .put("analysisCutoffTime", cutoff.toString()).put("timezone", MARKET_ZONE.getId())
                .put("marketSession", session).put("universe", "NSE_EQUITY")
                .put("inputSource", realTime ? "REALTIME" : "FILE").put("externalDataRetrievalAllowed", false);
        config.set("openingRangeMinutes", template.get("openingRangeMinutes"));
        config.putArray("selectedScreeners").add(source.screenType().name());
        config.putArray("allowedDirections").add("LONG").add("SHORT");
        return base;
    }

    private ObjectNode candidate(ObjectNode base, String symbol, JsonNode stock,
            MarketScreenHistoricalAnalysisService.InstrumentAnalysis analysis, Instant cutoff,
            boolean realTime, int[] nextId, Map<JsonNode, ObjectNode> shared) {
        LocalDate analysisDate = LocalDate.parse(base.at("/analysisConfiguration/analysisDate").asText());
        Instant sessionDateEnd = analysisDate.plusDays(1).atStartOfDay(MARKET_ZONE).toInstant();
        var candidate = json.createObjectNode().put("symbol", symbol).put("exchange", "NSE");
        candidate.set("qualifiedScreenerCategories", base.path("analysisConfiguration").get("selectedScreeners"));
        var sharedRefs = candidate.putArray("sharedEvidenceRefs");
        var evidence = candidate.putObject("evidence");
        for (var domain : EvidenceDomain.values()) {
            String key = KEYS.get(domain);
            var bucket = json.createArrayNode();
            // An evidence type with no usable rows is left out of the request rather than sent as an empty array.
            if (stock == null || key == null) continue;
            for (JsonNode row : stock.path("evidence_by_domain").path(domain.name())) {
                if (!"SUCCESS".equals(row.path("status").asText()) || row.path("payload").isNull()
                        || row.path("payload").isMissingNode()) continue;
                String provider = row.path("source").asText();
                JsonNode payload = row.get("payload");
                Instant observedAt = observedAt(payload);
                Instant retrievedAt = Instant.parse(row.path("fetched_at").asText());
                if (domain == EvidenceDomain.NEWS_AND_SENTIMENT) {
                    Instant newsAsOf = realTime
                            ? (retrievedAt.isBefore(sessionDateEnd) ? retrievedAt : sessionDateEnd.minusNanos(1))
                            : cutoff;
                    payload = newsEnricher.enrich(payload, provider, symbol, newsAsOf, retrievedAt);
                    observedAt = latestNewsTimestamp(payload);
                }
                boolean depthRequestTime = domain == EvidenceDomain.MARKET_DEPTH && "FYERS".equals(provider)
                        && "REQUEST_TIME".equals(payload.path("observedAtSource").asText());
                boolean storedPreOpen = domain == EvidenceDomain.PRE_OPEN_ANALYSIS
                        && "PRE_OPEN_SEARCH_RESULT".equals(payload.path("kind").asText());
                if (storedPreOpen && !analysisDate.toString().equals(payload.path("trading_date").asText())) continue;
                if (!eligibleEvidence(domain, observedAt, retrievedAt, cutoff, analysisDate, realTime,
                        depthRequestTime, storedPreOpen))
                    continue;
                boolean marketScope = "NSE".equals(provider) && domain == EvidenceDomain.INSTITUTIONAL_FLOWS;
                var envelope = evidence(provider, key, marketScope ? null : symbol,
                        observedAt, retrievedAt, payload, row.path("detail").asText());
                if (marketScope) {
                    var identity = envelope.deepCopy();
                    identity.remove("retrievedAt");
                    var reused = shared.computeIfAbsent(identity,
                            ignored -> envelope.put("evidenceId", "E" + nextId[0]++));
                    sharedRefs.add(reused.path("evidenceId").asText());
                } else {
                    bucket.add(envelope.put("evidenceId", "E" + nextId[0]++));
                }
            }
            if (!bucket.isEmpty()) evidence.set(key, bucket);
        }
        // Only evidence from broker and external providers is sent to the AI. Our own screener observation and
        // technical assessment are not, so the AI sees the same inputs the screener used only through provider data.
        return candidate;
    }

    /** Marks the recommendation PARTIAL when any important evidence is not ANALYZED or CONFLICTING. */
    private static void markEvidenceCoverage(ObjectNode stock) {
        boolean complete = IMPORTANT_EVIDENCE.stream().allMatch(key -> {
            String status = stock.path("evidenceAssessment").path(key).path("status").asText();
            return "ANALYZED".equals(status) || "CONFLICTING".equals(status);
        });
        if (stock.path("recommendation").isObject())
            ((ObjectNode) stock.path("recommendation")).put("evidenceCoverage", complete ? "COMPLETE" : "PARTIAL");
    }

    private static Instant latestNewsTimestamp(JsonNode payload) {
        Instant latest = null;
        for (String bucket : java.util.List.of("qualifiedEvents", "pendingEvents")) {
            for (JsonNode event : payload.path(bucket)) {
                try {
                    Instant publishedAt = Instant.parse(event.path("publishedAt").asText());
                    if (latest == null || publishedAt.isAfter(latest)) latest = publishedAt;
                } catch (java.time.format.DateTimeParseException ignored) { }
            }
        }
        return latest;
    }

    private static Instant observedAt(JsonNode payload) {
        for (String key : java.util.List.of("observedAt", "observed_at", "publishedAt", "published_at", "asOf", "as_of")) {
            if (!payload.path(key).isTextual()) continue;
            try {
                return Instant.parse(payload.path(key).asText());
            } catch (java.time.format.DateTimeParseException invalidTimestamp) {
                return null;
            }
        }
        return null;
    }

    private static boolean eligibleEvidence(EvidenceDomain domain, Instant observedAt, Instant retrievedAt,
            Instant cutoff, LocalDate analysisDate, boolean realTime, boolean depthRequestTime, boolean storedPreOpen) {
        if (depthRequestTime && !realTime) return false;
        if (storedPreOpen) return realTime || !retrievedAt.isAfter(cutoff);
        if (observedAt != null) {
            if (observedAt.isAfter(retrievedAt) || (!realTime && observedAt.isAfter(cutoff))) return false;
            LocalDate observedDate = LocalDate.ofInstant(observedAt, MARKET_ZONE);
            return domain == EvidenceDomain.MARKET_DEPTH
                    ? observedDate.equals(analysisDate) : !observedDate.isAfter(analysisDate);
        }
        // For undated evidence, only a retrieval on the selected market date can anchor it to the live run.
        return realTime && domain != EvidenceDomain.MARKET_DEPTH
                && LocalDate.ofInstant(retrievedAt, MARKET_ZONE).equals(analysisDate);
    }

    private ObjectNode evidence(String provider, String key, String symbol, Instant observedAt, Instant retrievedAt,
            JsonNode payload, String detail) {
        var evidence = json.createObjectNode().put("provider", provider).put("evidenceType", key)
                .put("scope", symbol == null ? "MARKET" : "STOCK").put("symbol", symbol)
                .put("observedAt", observedAt == null ? null : observedAt.toString())
                .put("retrievedAt", retrievedAt.toString()).put("detail", detail);
        JsonNode copy = payload.deepCopy();
        redact(copy);
        evidence.set("payload", copy);
        return evidence;
    }

    static void redact(JsonNode value) {
        if (value.isObject()) {
            var fields = value.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                String key = field.getKey().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z]", "");
                if (CREDENTIAL_FIELDS.contains(key)) fields.remove();
                else redact(field.getValue());
            }
        } else if (value.isArray()) {
            value.forEach(LevelOneCommand::redact);
        }
    }

    private ObjectNode batchRequest(ObjectNode base, String requestId, ArrayNode batch,
            Map<JsonNode, ObjectNode> shared) {
        var request = base.deepCopy().put("requestId", requestId);
        request.set("stockCandidates", batch);
        var used = new HashSet<String>();
        batch.forEach(stock -> stock.path("sharedEvidenceRefs").forEach(ref -> used.add(ref.asText())));
        var common = request.putArray("sharedEvidence");
        shared.values().stream().filter(item -> used.contains(item.path("evidenceId").asText())).forEach(common::add);
        return request;
    }

    private JsonNode completeAndValidate(StructuredChatCompletionTransport transport, String model, String prompt,
            ObjectNode request, String requestJson, int outputTokens, ArrayNode usage, Map<String, ObjectNode> bySymbol,
            AnalysisRunDiagnostics diagnostics)
            throws JsonProcessingException {
        StructuredChatCompletionTransport.Completion completion;
        long providerStarted = System.nanoTime();
        diagnostics.requested();
        try {
            completion = transport.completeWithUsage(model, prompt, requestJson, responseSchema, outputTokens);
            diagnostics.received();
        } catch (IllegalStateException failure) {
            diagnostics.rejectedByProvider(failure);
            throw failure;
        } finally {
            diagnostics.elapsed("aiProvider", providerStarted);
        }
        if (completion.usage() != null) usage.add(completion.usage());
        long validationStarted = System.nanoTime();
        try {
            JsonNode response = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(completion.content());
            validateResponse(response, request, bySymbol);
            diagnostics.validated();
            return response;
        } catch (JsonProcessingException failure) {
            diagnostics.fail(FailureStage.RESPONSE_PROCESSING, "INVALID_JSON", "The AI responded, but its output was not valid JSON.");
            throw failure;
        } catch (IllegalStateException failure) {
            String detail = failure instanceof ResponseCorrectionException
                    ? failure.getMessage() : "The response did not pass the app's candidate, strategy, or evidence checks.";
            diagnostics.fail(FailureStage.RESPONSE_PROCESSING, "RESPONSE_VALIDATION_FAILED", detail);
            throw failure;
        } finally {
            diagnostics.elapsed("responseProcessing", validationStarted);
        }
    }

    private void validateResponse(JsonNode response, ObjectNode request, Map<String, ObjectNode> bySymbol) {
        var errors = responseValidator.validate(response);
        if (!errors.isEmpty()) {
            String issues = errors.stream().map(error -> {
                String detail = error.getKeyword() + " at " + error.getEvaluationPath();
                if ("required".equals(error.getKeyword()) && error.getProperty() != null)
                    detail += " (missing " + error.getProperty() + ")";
                return detail;
            }).distinct().sorted().limit(4).collect(java.util.stream.Collectors.joining("; "));
            throw new ResponseCorrectionException("Level 1 response failed schema validation: " + issues,
                    "Fix these response schema violations: " + issues + ". "
                    + "Use only schema fields, including all required fields with the specified types and allowed values.");
        }
        if (!request.get("requestId").equals(response.get("requestId"))
                || !request.get("snapshotId").equals(response.get("snapshotId"))) {
            String field = !request.get("requestId").equals(response.get("requestId")) ? "requestId" : "snapshotId";
            throw new ResponseCorrectionException("Level 1 response did not echo the request's " + field,
                    "Copy requestId " + request.path("requestId").asText()
                    + " and snapshotId " + request.path("snapshotId").asText() + " exactly.");
        }
        var expected = new HashMap<String, JsonNode>();
        var validated = new HashMap<String, ObjectNode>();
        request.path("stockCandidates").forEach(item -> expected.put(item.path("symbol").asText(), item));
        for (JsonNode item : response.path("stockAnalyses")) {
            String symbol = item.path("symbol").asText();
            JsonNode input = expected.remove(symbol);
            if (input == null) throw new IllegalStateException("Level 1 returned an unexpected or duplicate candidate");
            validateCoverage(item, input, request.path("sharedEvidence"));
            var result = (ObjectNode) item;
            result.set("qualifiedScreenerCategories", input.get("qualifiedScreenerCategories"));
            applyRisk(result, request.path("analysisConfiguration"));
            markEvidenceCoverage(result);
            validated.put(symbol, result);
        }
        if (!expected.isEmpty()) throw new IllegalStateException("Level 1 omitted one or more candidates");
        bySymbol.putAll(validated);
    }

    private void validateCoverage(JsonNode item, JsonNode input, JsonNode shared) {
        String symbol = input.path("symbol").asText();
        var allowedRefs = new HashMap<String, Set<String>>();
        var sharedIds = new HashSet<String>();
        var coverage = item.path("evidenceAssessment").isObject()
                ? (ObjectNode) item.path("evidenceAssessment") : ((ObjectNode) item).putObject("evidenceAssessment");
        input.path("sharedEvidenceRefs").forEach(ref -> sharedIds.add(ref.asText()));
        for (String key : KEYS.values()) {
            var ids = new HashSet<String>();
            input.path("evidence").path(key).forEach(e -> ids.add(e.path("evidenceId").asText()));
            for (JsonNode evidence : shared) {
                String id = evidence.path("evidenceId").asText();
                if (sharedIds.contains(id) && key.equals(evidence.path("evidenceType").asText())) ids.add(id);
            }
            allowedRefs.put(key, ids);
            if (ids.isEmpty()) {
                // Not supplied in the request: the system records it, so the model's entry is replaced here.
                coverage.set(key, notSuppliedCoverage());
                continue;
            }
            var assessment = item.path("evidenceAssessment").path(key);
            var refs = assessment.path("evidenceRefs");
            validateRefs(refs, ids, symbol, "evidenceAssessment." + key);
            String status = assessment.path("status").asText();
            if (status.isEmpty() || (!UNKNOWN_STATUSES.contains(status) && refs.isEmpty())
                    || (UNKNOWN_STATUSES.contains(status) && !"UNKNOWN".equals(assessment.path("signal").asText())))
                throw new IllegalStateException("Level 1 returned inconsistent evidence coverage");
        }
        var allRefs = new HashSet<String>();
        allowedRefs.values().forEach(allRefs::addAll);
        var pending = new HashSet<>(enabledStrategyIds);
        item.path("strategyEvaluations").forEach(strategy -> {
            if (!pending.remove(strategy.path("strategyId").asText()))
                throw new IllegalStateException("Level 1 returned an unexpected or duplicate strategy evaluation");
            var refs = strategy.path("evidenceRefs");
            validateRefs(refs, allRefs, symbol, "strategy " + strategy.path("strategyId").asText());
            if (strategy.path("qualified").asBoolean() && refs.isEmpty())
                throw new IllegalStateException("Qualified strategy has no supporting evidence");
        });
        if (!pending.isEmpty()) throw new IllegalStateException("Level 1 omitted a strategy evaluation");
    }

    private static void validateRefs(JsonNode refs, Set<String> allowed, String symbol, String field) {
        for (JsonNode ref : refs) {
            if (!allowed.contains(ref.asText()))
                throw invalidCitation(symbol, field, allowed);
        }
    }

    private static ResponseCorrectionException invalidCitation(String symbol, String field, Set<String> allowed) {
        String permitted = allowed.isEmpty() ? "Use an empty evidenceRefs array for this field."
                : "For this field, choose relevant IDs only from: "
                        + String.join(", ", allowed.stream().sorted().toList()) + ".";
        return new ResponseCorrectionException(
                "Level 1 returned an unresolved or out-of-scope evidence reference for " + symbol + " in " + field,
                "The previous reply had an invalid evidence citation for " + symbol + " in " + field + ". " + permitted
                + " In every evidenceRefs array, copy only exact evidenceId values from the request. "
                + "Use candidate evidence and shared evidence that candidate references. "
                + "For an evidence assessment, cite only IDs in its own category. "
                + "Reassess any conclusion that lacks support and preserve all required fields.");
    }

    private static final class ResponseCorrectionException extends IllegalStateException {
        private final String correction;

        private ResponseCorrectionException(String message, String guidance) {
            super(message);
            correction = "\n\nRegenerate the full response. " + guidance;
        }

        private String correction() {
            return correction;
        }
    }

    private void applyRisk(ObjectNode stock, JsonNode configuration) {
        var trade = (ObjectNode) stock.get("recommendation");
        String action = trade.path("action").asText();
        var risk = template.path("riskConfiguration");
        var weights = template.path("scoringConfiguration");
        BigDecimal score = BigDecimal.ZERO;
        var fields = weights.fields();
        while (fields.hasNext()) {
            var weight = fields.next();
            score = score.add(weight.getValue().decimalValue()
                    .multiply(stock.path("scoreBreakdown").path(weight.getKey()).decimalValue()).movePointLeft(2));
        }
        stock.put("setupScore", score);
        stock.put("confidenceClassification", score.compareTo(BigDecimal.valueOf(90)) >= 0 ? "EXCEPTIONAL"
                : score.compareTo(BigDecimal.valueOf(80)) >= 0 ? "STRONG"
                : score.compareTo(BigDecimal.valueOf(75)) >= 0 ? "ACCEPTABLE"
                : score.compareTo(BigDecimal.valueOf(60)) >= 0 ? "WEAK" : "POOR");
        trade.put("executionEligible", false).put("status", "NOT_QUALIFIED");
        trade.putNull("netRewardRiskRatio").putNull("quantity").putNull("rewardRiskRatioTarget1")
                .putNull("rewardRiskRatioTarget2").putNull("riskPerShare").putNull("rewardPerShareTarget1")
                .putNull("rewardPerShareTarget2");
        if (!"BUY".equals(action) && !"SELL".equals(action)) return;
        if ("REALTIME".equals(configuration.path("inputSource").asText())
                && !"REGULAR".equals(configuration.path("marketSession").asText())) {
            reject(stock, trade, "WAIT", "Awaiting same-session confirmation during regular market hours.");
            return;
        }
        if (missingTradeLevels(trade)) {
            reject(stock, trade, "NO_TRADE", "BUY or SELL is not issued: the entry price or complete entry range, "
                    + "stop loss, or targets are missing.");
            return;
        }
        boolean buy = "BUY".equals(action);
        String direction = buy ? "LONG" : "SHORT";
        var signals = stock.path("signalAssessment");
        if (!direction.equals(trade.path("direction").asText())
                || signals.path("materialConflict").asBoolean() || !signals.path("liquidityAdequate").asBoolean()
                || trade.path("entryTrigger").asText().isBlank() || !qualifiedStrategy(stock, trade, direction)) {
            reject(stock, trade, "NO_TRADE", "Setup failed direction, strategy, conflict or liquidity checks.");
            return;
        }
        if (signals.path("extendedEntry").asBoolean() || score.compareTo(risk.path("minimumSetupScore").decimalValue()) < 0) {
            reject(stock, trade, "WAIT", "Entry is extended or the setup score is below the configured minimum.");
            return;
        }
        BigDecimal low = price(trade.path("entryRange").path("minimum"));
        BigDecimal high = price(trade.path("entryRange").path("maximum"));
        BigDecimal entry = price(trade.path("entryPrice"));
        BigDecimal stop = price(trade.path("stopLoss"));
        BigDecimal target1 = price(trade.path("target1"));
        BigDecimal target2 = price(trade.path("target2"));
        if (low == null && high == null) { low = entry; high = entry; }
        if (low == null || high == null || stop == null || target1 == null || target2 == null
                || low.compareTo(high) > 0 || (entry != null && (entry.compareTo(low) < 0 || entry.compareTo(high) > 0))
                || (buy ? stop.compareTo(low) >= 0 || target2.compareTo(target1) < 0
                        : stop.compareTo(high) <= 0 || target2.compareTo(target1) > 0)) {
            reject(stock, trade, "NO_TRADE", "Invalid entry range, stop or targets.");
            return;
        }
        String timingFault = timingFault(trade, configuration);
        if (timingFault != null) {
            reject(stock, trade, "NO_TRADE", timingFault);
            return;
        }
        if (trade.path("validity").path("explanation").asText().isBlank()
                || trade.path("validity").path("invalidators").isEmpty()) {
            reject(stock, trade, "NO_TRADE", "The validity explanation or its invalidators are missing.");
            return;
        }
        BigDecimal worstEntry = buy ? high : low;
        BigDecimal loss = buy ? worstEntry.subtract(stop) : stop.subtract(worstEntry);
        BigDecimal reward1 = buy ? target1.subtract(worstEntry) : worstEntry.subtract(target1);
        BigDecimal reward2 = buy ? target2.subtract(worstEntry) : worstEntry.subtract(target2);
        BigDecimal ratio = reward1.divide(loss, MathContext.DECIMAL64);
        if (reward1.compareTo(loss.multiply(risk.path("minimumRewardRiskRatio").decimalValue())) < 0) {
            reject(stock, trade, "NO_TRADE", "Gross reward-to-risk is below the configured minimum.");
            return;
        }
        trade.put("riskPerShare", loss).put("rewardPerShareTarget1", reward1).put("rewardPerShareTarget2", reward2)
                .put("rewardRiskRatioTarget1", ratio).put("rewardRiskRatioTarget2", reward2.divide(loss, MathContext.DECIMAL64))
                .put("status", "CONDITIONAL");
        if (risk.path("includeTradingCosts").asBoolean()) {
            var costBps = risk.path("estimatedRoundTripCostBps");
            if (!costBps.isNumber()) {
                ((ArrayNode) stock.get("warnings")).add("Transaction costs and net reward-to-risk require backend validation.");
                return;
            }
            BigDecimal cost = worstEntry.multiply(costBps.decimalValue()).movePointLeft(4);
            BigDecimal netReward = reward1.subtract(cost);
            BigDecimal netRisk = loss.add(cost);
            trade.put("netRewardRiskRatio", netReward.divide(netRisk, MathContext.DECIMAL64));
            if (netReward.compareTo(netRisk.multiply(risk.path("minimumRewardRiskRatio").decimalValue())) < 0) {
                trade.put("status", "NOT_QUALIFIED");
                reject(stock, trade, "NO_TRADE", "Estimated costs put net reward-to-risk below the configured minimum.");
            }
        }
    }

    /** True when a BUY or SELL lacks an entry price or complete entry range, a stop loss, or a target. */
    private static boolean missingTradeLevels(JsonNode trade) {
        boolean entry = price(trade.path("entryPrice")) != null
                || (price(trade.path("entryRange").path("minimum")) != null
                        && price(trade.path("entryRange").path("maximum")) != null);
        return !entry || price(trade.path("stopLoss")) == null
                || price(trade.path("target1")) == null || price(trade.path("target2")) == null;
    }

    /** Returns why the proposed entry timing is unusable, or null when it is valid for the remaining session. */
    private static String timingFault(JsonNode trade, JsonNode configuration) {
        var timing = trade.path("timing");
        LocalTime cutoff = clock(timing.path("newEntryCutoff"));
        LocalTime squareOff = clock(timing.path("squareOffTime"));
        if (cutoff == null || squareOff == null) {
            return "The new-entry cutoff or square-off time is missing or not an IST HH:mm time.";
        }
        if (timing.path("favorableConditions").isEmpty()) {
            return "No favorable conditions were given for the entry.";
        }
        if (cutoff.isBefore(SESSION_OPEN) || !cutoff.isBefore(SESSION_CLOSE)
                || !squareOff.isAfter(cutoff) || squareOff.isAfter(SESSION_CLOSE)) {
            return "The new-entry cutoff and square-off time must fall in the regular session, in that order.";
        }
        LocalTime now = Instant.parse(configuration.path("analysisCutoffTime").asText()).atZone(MARKET_ZONE).toLocalTime();
        if (!cutoff.isAfter(now)) {
            return "No entry window remains: the new-entry cutoff is not after the analysis time.";
        }
        return null;
    }

    private static LocalTime clock(JsonNode value) {
        return value.isTextual() && value.asText().matches("([01]\\d|2[0-3]):[0-5]\\d")
                ? LocalTime.parse(value.asText()) : null;
    }

    private static boolean qualifiedStrategy(JsonNode stock, JsonNode trade, String direction) {
        for (JsonNode strategy : stock.path("strategyEvaluations")) {
            if (strategy.path("qualified").asBoolean() && direction.equals(strategy.path("direction").asText())
                    && strategy.path("strategyId").equals(trade.path("primaryStrategy"))) return true;
        }
        return false;
    }

    private static BigDecimal price(JsonNode value) {
        return value.isNumber() && value.decimalValue().signum() > 0 ? value.decimalValue() : null;
    }

    private static void reject(ObjectNode stock, ObjectNode trade, String action, String reason) {
        trade.put("action", action);
        ((ArrayNode) stock.get("warnings")).add(reason);
    }

    private ObjectNode excluded(JsonNode input, String reason, FailureStage stage, String code) {
        var result = insufficient(input, reason);
        result.set("diagnosticFailure", json.valueToTree(new Failure(stage, code, reason)));
        if (stage == FailureStage.REQUEST) ((ObjectNode) result.get("recommendation")).put("action", "UNAVAILABLE");
        return result;
    }

    private static ObjectNode notSuppliedCoverage() {
        var row = JsonNodeFactory.instance.objectNode();
        row.put("status", "MISSING").put("signal", "UNKNOWN").put("impact", "UNKNOWN")
                .put("summary", "No evidence of this type was supplied.");
        row.putArray("evidenceRefs");
        return row;
    }

    private ObjectNode insufficient(JsonNode input, String reason) {
        var result = json.createObjectNode().put("symbol", input.path("symbol").asText()).put("summary", reason);
        result.set("qualifiedScreenerCategories", input.get("qualifiedScreenerCategories"));
        result.putObject("recommendation").put("action", "INSUFFICIENT_DATA").put("executionEligible", false)
                .put("status", "NOT_QUALIFIED");
        result.putArray("warnings").add(reason);
        var coverage = result.putObject("evidenceAssessment");
        KEYS.values().forEach(key -> coverage.putObject(key)
                .put("status", input.path("evidence").path(key).isEmpty() ? "MISSING" : "NOT_APPLICABLE")
                .put("signal", "UNKNOWN").put("impact", "UNKNOWN").put("summary", reason).putArray("evidenceRefs"));
        return result;
    }

    private void rank(ObjectNode result, Map<String, ObjectNode> stocks) {
        var selection = template.path("selectionConfiguration");
        int perCategory = selection.path("maximumRecommendationsPerCategory").asInt();
        int max = selection.path("maximumConsolidatedRecommendations").asInt();
        var opportunities = result.putArray("consolidatedOpportunities");
        var categories = new HashMap<String, Integer>();
        var summary = result.putObject("analysisSummary").put("totalCandidates", stocks.size());
        var counts = new HashMap<String, Integer>();
        stocks.values().forEach(stock -> counts.merge(stock.path("recommendation").path("action").asText(), 1, Integer::sum));
        counts.forEach(summary::put);
        stocks.values().stream().filter(stock -> "CONDITIONAL".equals(stock.path("recommendation").path("status").asText()))
                .sorted(Comparator.<ObjectNode, BigDecimal>comparing(stock -> stock.path("setupScore").decimalValue())
                        .thenComparing(stock -> stock.path("recommendation").path("rewardRiskRatioTarget1").decimalValue())
                        .reversed().thenComparing(stock -> stock.path("symbol").asText()))
                .forEach(stock -> {
                    String category = stock.path("qualifiedScreenerCategories").path(0).asText();
                    if (opportunities.size() < max && categories.getOrDefault(category, 0) < perCategory) {
                        categories.merge(category, 1, Integer::sum);
                        int rank = opportunities.size() + 1;
                        opportunities.addObject().put("symbol", stock.path("symbol").asText())
                                .put("preliminaryRank", rank).put("setupScore", stock.path("setupScore").decimalValue())
                                .put("action", stock.path("recommendation").path("action").asText());
                    }
                });
    }

    private ObjectNode resource(String file) {
        try (var stream = LevelOneCommand.class.getResourceAsStream(RESOURCES + file)) {
            if (stream == null || !(json.readTree(stream) instanceof ObjectNode object))
                throw new IllegalStateException("Missing or invalid Level 1 resource " + file);
            return object;
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot read Level 1 resource " + file, failure);
        }
    }

    private String write(JsonNode node) throws JsonProcessingException {
        return json.writeValueAsString(node);
    }

    private static int bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    record Result(ObjectNode snapshot, ObjectNode analysis, boolean invoked) { }
}
