package org.predictiveedge.chart.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.predictiveedge.broker.domain.Candle;
import org.predictiveedge.broker.domain.Instrument;
import org.predictiveedge.broker.domain.LiveMarketDataInstrument;
import org.predictiveedge.broker.domain.MarketDataInstrumentKind;
import org.predictiveedge.broker.spi.BrokerContext;
import org.predictiveedge.chart.application.MarketScreenHistoricalAnalysisService;
import org.predictiveedge.chart.domain.IntradaySetupAction;
import org.predictiveedge.chart.domain.MarketScreenCandidateRanker;
import org.predictiveedge.chart.domain.MarketScreenObservation;
import org.predictiveedge.chart.domain.MarketScreenTechnicalAssessment;
import org.predictiveedge.chart.domain.MarketScreenType;
import org.predictiveedge.intelligence.connector.CompositeIntelligenceDataConnector;
import org.predictiveedge.intelligence.connector.EvidenceDomain;
import org.predictiveedge.intelligence.connector.EvidenceSource;
import org.predictiveedge.intelligence.connector.HistoricalCandleEvidenceConnector;

class LevelOneCommandTest {
    private static final String TEST_PROMPT = "You are the Level 1 advisory analyst. Return structured JSON.";
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final LevelOneCommand command = new LevelOneCommand(json, TEST_PROMPT);
    private final Instant cutoff = Instant.parse("2026-12-03T05:00:00Z");

    @Test
    void usesConfiguredFileAheadOfInlinePromptAndReportsIndependentVersions(@TempDir Path directory) throws Exception {
        String prompt = "Version 1.4 fixture system prompt";
        Path file = Files.writeString(directory.resolve("level1-system-prompt-v1.4.txt"), prompt);
        var configured = new ChartIntelligenceInfrastructureConfiguration()
                .levelOneCommand(json, "Old inline prompt", file.toString(), "");
        var transport = new FixtureTransport(false);

        var result = configured.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);

        assertThat(transport.systemPrompt).isEqualTo(prompt);
        assertThat(transport.request.path("promptVersion").asText()).isEqualTo("1.4.0");
        assertThat(transport.request.path("schemaVersion").asText()).isEqualTo("2.0.0");
        assertThat(transport.schema.at("/properties/schemaVersion/enum/0").asText()).isEqualTo("2.0.0");
        assertThat(result.analysis().path("schemaVersion").asText()).isEqualTo("2.0.0");
        assertThat(result.snapshot().path("promptVersion").asText()).isEqualTo("1.4.0");
    }

    @Test
    void sendsCollectedDailyHistoryForAFileCutoffAndOmitsTheUnfinishedSession() throws Exception {
        var instrument = new Instrument("NSE", "DEMO");
        var priorDay = Instant.parse("2026-12-02T03:45:00Z");
        var currentDay = Instant.parse("2026-12-03T03:45:00Z");
        var price = BigDecimal.valueOf(100);
        var source = new HistoricalCandleEvidenceConnector(EvidenceSource.FYERS,
                Set.of(EvidenceDomain.HISTORICAL_AND_PREDICTIVE),
                (context, request) -> List.of(
                        new Candle(instrument, priorDay, price, price, price, price, 1000, null),
                        new Candle(instrument, currentDay, price, price, price, price, 1000, null)));
        var broker = BrokerContext.withoutCredentials(UUID.randomUUID(), "demo");
        var connector = new CompositeIntelligenceDataConnector(List.of(source),
                Clock.fixed(cutoff.plusSeconds(300), ZoneOffset.UTC));
        var collector = new StageOneIntelligenceEvidenceCollector(connector, json,
                (context, instruments) -> List.of(
                        new LiveMarketDataInstrument(instrument, "NSE:DEMO-EQ", MarketDataInstrumentKind.EQUITY)));
        var transport = new FixtureTransport(false);

        command.analyze(screen(), collector.collect(List.of("DEMO"), cutoff, broker), Map.of("DEMO", "LONG_WATCH"),
                false, transport, "test-model", 4096, 65536);

        var history = transport.request.at("/stockCandidates/0/evidence/historicalAndPredictive/0");
        assertThat(history.path("observedAt").asText()).isEqualTo("2026-12-02T10:00:00Z");
        assertThat(history.at("/payload/bars")).hasSize(1);
    }

    @Test
    void sendsRequestTimedDepthForTheSelectedLiveDateEvenAfterASlowResponse() throws Exception {
        var input = evidence();
        var domains = (ObjectNode) input.at("/stocks/0/evidence_by_domain");
        var row = domains.putArray("MARKET_DEPTH").addObject().put("source", "FYERS").put("status", "SUCCESS")
                .put("fetched_at", cutoff.plusSeconds(900).toString());
        var book = row.putObject("payload").put("observedAt", cutoff.plusSeconds(300).toString())
                .put("observedAtSource", "REQUEST_TIME");
        book.putArray("bids").addObject().put("price", 100);
        var transport = new FixtureTransport(false);
        String depth = "/stockCandidates/0/evidence/marketDepth";

        command.analyze(screen(), input, Map.of("DEMO", "LONG_WATCH"), true, transport, "test-model", 4096, 65536);
        assertThat(transport.request.at(depth + "/0/payload/bids/0/price").asInt()).isEqualTo(100);

        command.analyze(screen(), input, Map.of("DEMO", "LONG_WATCH"), false, transport, "test-model", 4096, 65536);
        assertThat(transport.request.at(depth).isMissingNode()).isTrue();

        row.put("fetched_at", cutoff.plusSeconds(87_300).toString());
        book.put("observedAt", cutoff.plusSeconds(86_400).toString());
        command.analyze(screen(), input, Map.of("DEMO", "LONG_WATCH"), true, transport, "test-model", 4096, 65536);
        assertThat(transport.request.at(depth).isMissingNode()).isTrue();
    }

    @Test
    void acceptsSlowSameDateLiveEvidenceAndPreservesStoredPreOpenContext() throws Exception {
        var input = evidence();
        var domains = (ObjectNode) input.at("/stocks/0/evidence_by_domain");
        var technical = (ObjectNode) domains.path("TECHNICAL_ANALYSIS").get(0);
        ((ObjectNode) technical.path("payload")).remove("observedAt");
        technical.put("fetched_at", cutoff.plusSeconds(900).toString());
        var preOpen = domains.putArray("PRE_OPEN_ANALYSIS").addObject().put("source", "NSE").put("status", "SUCCESS")
                .put("fetched_at", cutoff.minusSeconds(3600).toString())
                .putObject("payload").put("kind", "PRE_OPEN_SEARCH_RESULT").put("trading_date", "2026-12-03");
        var transport = new FixtureTransport(false);
        String candidate = "/stockCandidates/0/evidence/";

        command.analyze(screen(), input, Map.of("DEMO", "LONG_WATCH"), true, transport, "test-model", 4096, 65536);
        assertThat(transport.request.at("/analysisConfiguration/liveEvidenceToleranceSeconds").isMissingNode()).isTrue();
        assertThat(transport.request.at("/analysisConfiguration/openingRangeMinutes").asInt()).isEqualTo(15);
        assertThat(transport.request.at(candidate + "technicalAnalysis/0/observedAt").isNull()).isTrue();
        assertThat(transport.request.at(candidate + "preOpen/0").isObject()).isTrue();

        command.analyze(screen(), input, Map.of("DEMO", "LONG_WATCH"), false, transport, "test-model", 4096, 65536);
        assertThat(transport.request.at(candidate + "technicalAnalysis").isMissingNode()).isTrue();
        assertThat(transport.request.at(candidate + "preOpen/0").isObject()).isTrue();

        ((ObjectNode) technical.path("payload")).put("observedAt", cutoff.plusSeconds(300).toString());
        command.analyze(screen(), input, Map.of("DEMO", "LONG_WATCH"), true, transport, "test-model", 4096, 65536);
        assertThat(transport.request.at(candidate + "technicalAnalysis/0").isObject()).isTrue();
        command.analyze(screen(), input, Map.of("DEMO", "LONG_WATCH"), false, transport, "test-model", 4096, 65536);
        assertThat(transport.request.at(candidate + "technicalAnalysis").isMissingNode()).isTrue();

        ((ObjectNode) technical.path("payload")).remove("observedAt");
        technical.put("fetched_at", cutoff.plusSeconds(86_400).toString());
        preOpen.put("trading_date", "2026-12-02");
        command.analyze(screen(), input, Map.of("DEMO", "LONG_WATCH"), true, transport, "test-model", 4096, 65536);
        assertThat(transport.request.at(candidate + "technicalAnalysis").isMissingNode()).isTrue();
        assertThat(transport.request.at(candidate + "preOpen").isMissingNode()).isTrue();
    }

    @Test
    void refusesToStartWithoutAConfiguredSystemPrompt() {
        assertThatThrownBy(() -> new LevelOneCommand(json, " \n"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PE_AI_LEVEL1_SYSTEM_PROMPT");
    }

    @Test
    void sendsVersionedJsonAndPreventsModelFromBypassingRewardRisk() throws Exception {
        var transport = new FixtureTransport(false);
        var result = command.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);
        assertThat(result.invoked()).isTrue();
        assertThat(transport.systemPrompt).contains("You are the Level 1 advisory analyst");
        assertThat(transport.request.path("analysisConfiguration").path("analysisCutoffTime").asText())
                .isEqualTo(cutoff.toString());
        assertThat(transport.request.path("stockCandidates").path(0).path("evidence").size()).isPositive();
        assertThat(transport.request.path("analysisConfiguration").path("externalDataRetrievalAllowed").asBoolean())
                .isFalse();
        var stock = result.analysis().path("stockAnalyses").path(0);
        assertThat(stock.path("setupScore").decimalValue()).isEqualByComparingTo("90");
        assertThat(stock.path("recommendation").path("action").asText()).isEqualTo("NO_TRADE");
        assertThat(stock.path("recommendation").path("executionEligible").asBoolean()).isFalse();
        assertThat(result.analysis().path("consolidatedOpportunities").isEmpty()).isTrue();
    }

    @Test
    void sendsEnrichedNewsInsteadOfTheRawMcpEnvelope() throws Exception {
        var transport = new FixtureTransport(false);
        var evidence = evidence();
        var domain = (ObjectNode) evidence.at("/stocks/0/evidence_by_domain");
        String raw = """
                {"news":[{"postId":901,"NSEcode":"DEMO","pubDate":"2026-12-03 09:45:00",
                "source":"BSE India","title":"Demo wins major order",
                "description":"<p>Demo won an order worth ₹500 crore.</p>","currentPrice":100,"dayChangeP":2}]}
                """;
        domain.putArray("NEWS_AND_SENTIMENT").addObject().put("source", "TRENDLYNE").put("status", "SUCCESS")
                .put("fetched_at", cutoff.toString()).put("detail", "").putObject("payload")
                .putObject("structuredContent").put("result", raw);

        command.analyze(screen(), evidence, Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);

        var payload = transport.request.at("/stockCandidates/0/evidence/newsAndSentiment/0/payload");
        assertThat(payload.path("schemaVersion").asText()).isEqualTo("news-intelligence-v1");
        assertThat(payload.path("qualifiedEvents")).hasSize(1);
        assertThat(payload.toString()).doesNotContain("structuredContent", "currentPrice", "description");
    }

    @Test
    void sendsNewsPublishedAfterRunStartForLiveAnalysisOnly() throws Exception {
        var input = evidence();
        var domains = (ObjectNode) input.at("/stocks/0/evidence_by_domain");
        String raw = """
                {"news":[{"postId":902,"NSEcode":"DEMO","pubDate":"2026-12-03 10:35:00",
                "source":"BSE India","title":"Demo wins major order",
                "description":"<p>Demo won an order worth ₹500 crore.</p>"}]}
                """;
        domains.putArray("NEWS_AND_SENTIMENT").addObject().put("source", "TRENDLYNE").put("status", "SUCCESS")
                .put("fetched_at", cutoff.plusSeconds(900).toString()).putObject("payload")
                .putObject("structuredContent").put("result", raw);
        var transport = new FixtureTransport(false);
        String news = "/stockCandidates/0/evidence/newsAndSentiment";

        command.analyze(screen(), input, Map.of("DEMO", "LONG_WATCH"), true, transport, "test-model", 4096, 65536);
        assertThat(transport.request.at(news + "/0/payload/qualifiedEvents")).hasSize(1);

        command.analyze(screen(), input, Map.of("DEMO", "LONG_WATCH"), false, transport, "test-model", 4096, 65536);
        assertThat(transport.request.at(news).isMissingNode()).isTrue();
    }

    @Test
    void withholdsMacroAndCorporateActionEvidenceFromTheModel() throws Exception {
        var input = evidence();
        var domains = (ObjectNode) input.path("stocks").path(0).path("evidence_by_domain");
        domains.putArray("MACRO_AND_ECONOMIC").addObject().put("source", "NSE").put("status", "SUCCESS")
                .put("fetched_at", cutoff.toString()).put("detail", "").putObject("payload").put("index", "Nifty 50");
        domains.putArray("CORPORATE_ACTIONS").addObject().put("source", "NSE").put("status", "SUCCESS")
                .put("fetched_at", cutoff.toString()).put("detail", "").putObject("payload").put("event", "Dividend");
        var transport = new FixtureTransport(false);
        var result = command.analyze(screen(), input, Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);
        assertThat(result.invoked()).isTrue();
        var evidence = transport.request.path("stockCandidates").path(0).path("evidence");
        assertThat(evidence.path("macroAndEconomic").size()).isZero();
        assertThat(evidence.path("corporateActions").size()).isZero();
        assertThat(evidence.path("historicalAndPredictive").size()).isEqualTo(1);
        for (JsonNode shared : transport.request.path("sharedEvidence"))
            assertThat(shared.path("evidenceType").asText()).isNotEqualTo("macroAndEconomic");
        assertThat(transport.request.path("stockCandidates").path(0).path("sharedEvidenceRefs").size()).isZero();
    }

    @Test
    void analysesWithoutTechnicalEvidenceAndMarksTheRecommendationPartial() throws Exception {
        var input = evidence();
        ((ObjectNode) input.path("stocks").path(0).path("evidence_by_domain")).remove("TECHNICAL_ANALYSIS");
        var transport = new FixtureTransport(false);
        var result = command.analyze(screen(), input, Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);

        assertThat(result.invoked()).isTrue();
        var stock = result.analysis().path("stockAnalyses").path(0);
        assertThat(stock.path("evidenceAssessment").path("technicalAnalysis").path("status").asText())
                .isEqualTo("MISSING");
        assertThat(stock.path("recommendation").path("evidenceCoverage").asText()).isEqualTo("PARTIAL");
    }

    @Test
    void sendsOnlyEvidenceTypesThatHaveRowsAndNoEmptyArrays() throws Exception {
        var transport = new FixtureTransport(false);
        var result = command.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);

        var evidence = transport.request.path("stockCandidates").path(0).path("evidence");
        assertThat(evidence.size()).isPositive();
        evidence.fields().forEachRemaining(type -> {
            assertThat(type.getValue().isEmpty()).as("evidence type %s must not be empty", type.getKey()).isFalse();
        });
        assertThat(evidence.has("macroAndEconomic")).isFalse();
        assertThat(evidence.has("corporateActions")).isFalse();
        assertThat(evidence.has("chartPatterns")).isFalse();
        assertThat(evidence.has("marketDepth")).isFalse();
        // Types that were not supplied are recorded by the system as MISSING, not reported by the model.
        var coverage = result.analysis().path("stockAnalyses").path(0).path("evidenceAssessment");
        assertThat(coverage.path("marketDepth").path("status").asText()).isEqualTo("MISSING");
        assertThat(coverage.path("marketDepth").path("signal").asText()).isEqualTo("UNKNOWN");
        assertThat(coverage.propertyStream().map(Map.Entry::getKey)).containsExactlyInAnyOrderElementsOf(EVIDENCE_TYPES);
        var properties = transport.schema.at("/properties/stockAnalyses/items/properties/evidenceAssessment/properties");
        assertThat(properties.propertyStream().map(Map.Entry::getKey))
                .containsExactlyInAnyOrderElementsOf(EVIDENCE_TYPES);
    }

    @Test
    void neverSendsOurOwnScreenerObservationOrTechnicalAssessment() throws Exception {
        var transport = new FixtureTransport(false);
        command.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);
        var evidence = transport.request.path("stockCandidates").path(0).path("evidence");
        for (String domain : List.of("marketData", "technicalAnalysis"))
            for (JsonNode item : evidence.path(domain))
                assertThat(item.path("provider").asText()).isNotEqualTo("PREDICTIVEEDGE");
        assertThat(evidence.path("technicalAnalysis").size()).isEqualTo(1);
        assertThat(evidence.path("technicalAnalysis").get(0).path("provider").asText()).isEqualTo("TRENDLYNE");
    }

    @Test
    void rejectsInventedEvidenceReferences() {
        var transport = new FixtureTransport(true);
        assertThatThrownBy(() -> command.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"),
                false, transport, "test-model", 4096, 65536))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("evidence reference");
        assertThat(transport.calls).isEqualTo(2);
    }

    @Test
    void retriesAnOutOfCategoryCitationWithTheAllowedIds() throws Exception {
        var transport = new FixtureTransport(false);
        transport.crossCategoryOnFirstCall = true;
        var result = command.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);

        assertThat(transport.calls).isEqualTo(2);
        var allowed = transport.request.at("/stockCandidates/0/evidence/historicalAndPredictive/0/evidenceId");
        assertThat(transport.systemPrompt).contains("DEMO in evidenceAssessment.historicalAndPredictive",
                "choose relevant IDs only from: " + allowed.asText());
        assertThat(result.analysis().at("/stockAnalyses/0/evidenceAssessment/historicalAndPredictive/evidenceRefs/0"))
                .isEqualTo(allowed);
    }

    @Test
    void retriesSchemaViolationsWithTheRelevantFieldAndRule() throws Exception {
        var transport = new FixtureTransport(false);
        transport.wrongPriceTypeOnFirstCall = true;
        var result = command.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);

        assertThat(transport.calls).isEqualTo(2);
        assertThat(transport.systemPrompt).contains("response schema violations", "target1", "type");
        assertThat(result.analysis().at("/stockAnalyses/0/recommendation/target1").isNumber()).isTrue();
    }

    @Test
    void turnsBuyWithoutAStopLossIntoNoTradeWithAWarning() throws Exception {
        var transport = new FixtureTransport(false);
        transport.missingStopLoss = true;
        var result = command.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);
        var stock = result.analysis().path("stockAnalyses").path(0);
        assertThat(stock.path("recommendation").path("action").asText()).isEqualTo("NO_TRADE");
        assertThat(stock.path("warnings").toString()).contains("BUY or SELL is not issued");
    }

    @Test
    void rejectsAnEntryWhoseSquareOffFallsAfterTheRegularSession() throws Exception {
        var transport = new FixtureTransport(false);
        transport.lateSquareOff = true;
        var result = command.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);
        var stock = result.analysis().path("stockAnalyses").path(0);
        assertThat(stock.path("recommendation").path("action").asText()).isEqualTo("NO_TRADE");
        assertThat(stock.path("warnings").toString()).contains("regular session");
    }

    @Test
    void retriesRequestIdMismatchWithTheExactTrustedIdentifiers() throws Exception {
        var transport = new FixtureTransport(false);
        transport.wrongRequestIdOnFirstCall = true;
        var result = command.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);

        assertThat(result.invoked()).isTrue();
        assertThat(transport.calls).isEqualTo(2);
        assertThat(transport.systemPrompt).contains("Copy requestId " + transport.request.path("requestId").asText(),
                "and snapshotId " + transport.request.path("snapshotId").asText() + " exactly.");
    }

    @Test
    void sendsConfiguredMultilinePromptVerbatimAndRecordsItsFingerprint() throws Exception {
        String override = "POC prompt.\n\nUse only supplied evidence.";
        var transport = new FixtureTransport(false);
        var result = new LevelOneCommand(json, override).analyze(screen(), evidence(),
                Map.of("DEMO", "LONG_WATCH"), false, transport, "test-model", 4096, 65536);
        assertThat(transport.systemPrompt).isEqualTo(override);
        assertThat(transport.request.path("promptVersion").asText()).isEqualTo("custom");
        assertThat(result.snapshot().path("promptFingerprint").asText())
                .isEqualTo(StageOneGoldenCopyFactory.sha256(override));
        assertThat(result.analysis().path("promptFingerprint")).isEqualTo(result.snapshot().path("promptFingerprint"));
    }

    @Test
    void usesCustomStrategyInTheRequestAndResponseSchema() throws Exception {
        String strategies = """
                [{"strategyId":"OPENING_RANGE_BREAKOUT","priority":1,"instructions":"Check the supplied opening range."}]
                """;
        var transport = new FixtureTransport(false);
        var result = new LevelOneCommand(json, TEST_PROMPT, strategies).analyze(screen(), evidence(),
                Map.of("DEMO", "LONG_WATCH"), false, transport, "test-model", 4096, 65536);
        assertThat(transport.request.at("/strategyConfiguration/enabledStrategies")).isEqualTo(json.readTree(strategies));
        assertThat(transport.schema.at(
                "/properties/stockAnalyses/items/properties/strategyEvaluations/items/properties/strategyId/enum"))
                .isEqualTo(json.createArrayNode().add("OPENING_RANGE_BREAKOUT"));
        assertThat(result.analysis().at("/stockAnalyses/0/strategyEvaluations/0/strategyId").asText())
                .isEqualTo("OPENING_RANGE_BREAKOUT");
    }

    @Test
    void rejectsDuplicateIdsAndEmptyStrategyListsAtStartup() {
        String strategy = """
                {"strategyId":"TEST","priority":1,"instructions":"Use supplied evidence."}
                """;
        assertThatThrownBy(() -> new LevelOneCommand(json, TEST_PROMPT, "[" + strategy + "," + strategy + "]"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unique");
        assertThatThrownBy(() -> new LevelOneCommand(json, TEST_PROMPT, "[]"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at least one strategy");
    }

    @Test
    void skipsProviderForInsufficientEvidenceOrOversizedSingleCandidate() throws Exception {
        var transport = new FixtureTransport(false);
        for (int context : List.of(65536, 4096)) {
            var result = command.analyze(screen(), context == 4096 ? evidence() : json.createObjectNode(),
                    Map.of("DEMO", "LONG_WATCH"), false, transport, "test-model", 4096, context);
            assertThat(result.invoked()).isFalse();
            assertThat(result.analysis().path("stockAnalyses").path(0).path("recommendation").path("action").asText())
                    .isEqualTo(context == 4096 ? "UNAVAILABLE" : "INSUFFICIENT_DATA");
            var stock = result.analysis().at("/stockAnalyses/0");
            var candidate = OllamaMarketScreenAnalysisAdapter.toCandidateInterpretation(stock);
            assertThat(candidate.stance()).isEqualTo(context == 4096 ? "UNAVAILABLE" : "INSUFFICIENT_EVIDENCE");
            assertThat(stock.path("diagnosticFailure").path("stage").asText())
                    .isEqualTo(context == 4096 ? "REQUEST" : "EVIDENCE");
            assertThat(candidate.confirmation()).isEqualTo(stock.at("/warnings/0").asText());
        }
        assertThat(transport.request).isNull();
    }

    @Test
    void reportsAReceivedResponseThatTheApplicationCouldNotValidate() {
        var transport = new FixtureTransport(true);
        var diagnostics = new AnalysisRunDiagnostics();
        assertThatThrownBy(() -> command.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"),
                false, transport, "test-model", 4096, 65536, diagnostics))
                .isInstanceOf(IllegalStateException.class);
        var detail = diagnostics.snapshot();
        assertThat(detail.aiResponse()).isEqualTo(org.predictiveedge.chart.application.StockAnalysisViews.AiResponse.RECEIVED);
        assertThat(detail.failure().code()).isEqualTo("RESPONSE_VALIDATION_FAILED");
        assertThat(detail.aiRequests()).isEqualTo(2);
        assertThat(detail.elapsedMillis()).containsKeys("requestPreparation", "aiProvider", "responseProcessing");
    }

    private MarketScreenHistoricalAnalysisService.Result screen() {
        var category = MarketScreenType.TOP_GAINERS;
        var hundred = BigDecimal.valueOf(100);
        var observation = new MarketScreenObservation(category, "NSE", "DEMO", "EQ", 1, hundred, hundred,
                hundred, hundred, hundred, BigDecimal.ZERO, 1000, hundred, "", cutoff);
        var assessment = new MarketScreenTechnicalAssessment("NSE", "DEMO", IntradaySetupAction.BUY_CANDIDATE,
                "Volume confirmation", BigDecimal.ZERO, hundred, hundred, hundred, hundred, 1000, hundred,
                hundred, hundred, hundred, hundred, cutoff, List.of(), List.of());
        return new MarketScreenHistoricalAnalysisService.Result("PRELIMINARY_NOT_FINAL", category, cutoff,
                1, List.of(), new MarketScreenCandidateRanker.RankedScreen("test", false, List.of()),
                List.of(new MarketScreenHistoricalAnalysisService.InstrumentAnalysis("mock", 30, observation,
                        assessment, List.of())), List.of());
    }

    private ObjectNode evidence() {
        var root = json.createObjectNode();
        var domains = root.putArray("stocks").addObject().put("symbol", "DEMO").putObject("evidence_by_domain");
        domains.putArray("MARKET_DATA").addObject().put("source", "FYERS").put("status", "SUCCESS")
                .put("fetched_at", cutoff.toString()).put("detail", "")
                .putObject("payload").put("observedAt", cutoff.toString()).put("completed_bars", 30);
        domains.putArray("HISTORICAL_AND_PREDICTIVE").addObject().put("source", "FYERS").put("status", "SUCCESS")
                .put("fetched_at", cutoff.toString()).put("detail", "")
                .putObject("payload").put("observedAt", cutoff.toString()).put("completed_bars", 30);
        domains.putArray("TECHNICAL_ANALYSIS").addObject().put("source", "TRENDLYNE").put("status", "SUCCESS")
                .put("fetched_at", cutoff.toString()).put("detail", "")
                .putObject("payload").put("observedAt", cutoff.toString()).put("ema20", 598.52);
        return root;
    }

    private static final List<String> EVIDENCE_TYPES = List.of(
            "fundamentalAnalysis", "historicalAndPredictive", "institutionalFlows", "marketData",
            "marketDepth", "newsAndSentiment", "technicalAnalysis", "preOpen");

    private final class FixtureTransport implements StructuredChatCompletionTransport {
        private final boolean inventReference;
        private boolean crossCategoryOnFirstCall;
        private boolean wrongPriceTypeOnFirstCall;
        private boolean lateSquareOff;
        private boolean missingStopLoss;
        private boolean wrongRequestIdOnFirstCall;
        private int calls;
        private JsonNode request;
        private String systemPrompt;
        private ObjectNode schema;

        private FixtureTransport(boolean inventReference) {
            this.inventReference = inventReference;
        }

        @Override public String provider() { return "openrouter"; }

        @Override
        public String complete(String model, String systemPrompt, String userPrompt, ObjectNode schema, int tokens) {
            try {
                calls++;
                request = json.readTree(userPrompt);
                this.systemPrompt = systemPrompt;
                this.schema = schema;
                assertThat(schema.path("properties").has("stockAnalyses")).isTrue();
                var response = json.createObjectNode();
                for (String key : List.of("requestId", "snapshotId", "schemaVersion", "analysisLevel"))
                    response.set(key, request.get(key));
                if (wrongRequestIdOnFirstCall && calls == 1) response.put("requestId", "wrong-request");
                response.putObject("marketAssessment").put("marketTrend", "BULLISH").put("summary", "Fixture");
                response.putArray("warnings");
                var candidate = request.path("stockCandidates").path(0).path("evidence");
                var strategyEvidence = candidate.has("marketData") ? candidate.path("marketData")
                        : candidate.path("historicalAndPredictive");
                var stock = response.putArray("stockAnalyses").addObject().put("symbol", "DEMO").put("summary", "Fixture");
                stock.putArray("warnings").add("No material warnings identified in the supplied evidence.");
                stock.putArray("level2ReviewItems");
                stock.putObject("signalAssessment").put("materialConflict", false).put("extendedEntry", false)
                        .put("liquidityAdequate", true).put("summary", "Fixture");
                var strategies = stock.putArray("strategyEvaluations");
                for (JsonNode definition : request.path("strategyConfiguration").path("enabledStrategies")) {
                    var strategy = strategies.addObject().put("strategyId", definition.path("strategyId").asText())
                            .put("qualified", true).put("direction", "LONG").put("score", 90)
                            .put("entryTrigger", "Volume confirmation").put("confirmation", "Fixture")
                            .put("invalidation", "Below stop").put("falseBreakoutRisk", "Low");
                    strategy.putArray("conflicts");
                    strategy.putArray("evidenceRefs").add(strategyEvidence.path(0).path("evidenceId").asText());
                }
                var trade = stock.putObject("recommendation").put("action", "BUY").put("direction", "LONG")
                        .put("primaryStrategy", strategies.get(0).path("strategyId").asText()).put("entryPrice", 100)
                        .put("entryTrigger", "Volume confirmation").put("stopLoss", 90)
                        .put("target1", 105).put("target2", 120).put("holdingPeriod", "INTRADAY")
                        .put("invalidationCondition", "Below stop");
                trade.putObject("entryRange").put("minimum", 99).put("maximum", 101);
                if (missingStopLoss) trade.putNull("stopLoss");
                var timing = trade.putObject("timing").put("newEntryCutoff", "11:30")
                        .put("squareOffTime", lateSquareOff ? "15:45" : "15:15");
                timing.putArray("favorableConditions").add("Volume confirmation holds above the opening range");
                var validity = trade.putObject("validity").put("explanation", "Fixture");
                validity.putArray("conditionsMet").add("Volume confirmation");
                validity.putArray("conditionsPending");
                validity.putArray("invalidators").add("Below stop");
                if (wrongPriceTypeOnFirstCall && calls == 1) trade.put("target1", "105");
                var scores = stock.putObject("scoreBreakdown");
                request.path("scoringConfiguration").fieldNames().forEachRemaining(key -> scores.put(key, 90));
                var coverage = stock.putObject("evidenceAssessment");
                // The response must cover every evidence type; types absent from the request are MISSING.
                for (String key : EVIDENCE_TYPES) {
                    var values = candidate.path(key);
                    boolean present = !values.isEmpty();
                    var row = coverage.putObject(key).put("status", present ? "ANALYZED" : "MISSING")
                            .put("signal", present ? "BULLISH" : "UNKNOWN").put("impact", "LOW")
                            .put("summary", "Fixture");
                    var refs = row.putArray("evidenceRefs");
                    if (present) {
                        String id = values.get(0).path("evidenceId").asText();
                        if (inventReference) id = "UNKNOWN";
                        if (crossCategoryOnFirstCall && calls == 1 && key.equals("historicalAndPredictive"))
                            id = candidate.at("/marketData/0/evidenceId").asText();
                        refs.add(id);
                    }
                }
                return json.writeValueAsString(response);
            } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
                throw new AssertionError(failure);
            }
        }
    }

}
