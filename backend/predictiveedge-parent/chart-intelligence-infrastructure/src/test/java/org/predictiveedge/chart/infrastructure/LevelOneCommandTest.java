package org.predictiveedge.chart.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.predictiveedge.chart.application.MarketScreenHistoricalAnalysisService;
import org.predictiveedge.chart.domain.IntradaySetupAction;
import org.predictiveedge.chart.domain.MarketScreenCandidateRanker;
import org.predictiveedge.chart.domain.MarketScreenObservation;
import org.predictiveedge.chart.domain.MarketScreenTechnicalAssessment;
import org.predictiveedge.chart.domain.MarketScreenType;

class LevelOneCommandTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final LevelOneCommand command = new LevelOneCommand(json, " \n");
    private final Instant cutoff = Instant.parse("2026-12-03T05:00:00Z");

    @Test
    void sendsVersionedJsonAndPreventsModelFromBypassingRewardRisk() throws Exception {
        var transport = new FixtureTransport(false);
        var result = command.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"), false,
                transport, "test-model", 4096, 65536);
        assertThat(result.invoked()).isTrue();
        assertThat(transport.systemPrompt).contains("You are the Level 1 advisory analyst");
        assertThat(transport.request.path("analysisConfiguration").path("analysisCutoffTime").asText())
                .isEqualTo(cutoff.toString());
        assertThat(transport.request.path("stockCandidates").path(0).path("evidence").size()).isEqualTo(11);
        assertThat(transport.request.path("analysisConfiguration").path("externalDataRetrievalAllowed").asBoolean())
                .isFalse();
        var stock = result.analysis().path("stockAnalyses").path(0);
        assertThat(stock.path("setupScore").decimalValue()).isEqualByComparingTo("90");
        assertThat(stock.path("recommendation").path("action").asText()).isEqualTo("NO_TRADE");
        assertThat(stock.path("recommendation").path("executionEligible").asBoolean()).isFalse();
        assertThat(result.analysis().path("consolidatedOpportunities").isEmpty()).isTrue();
    }

    @Test
    void rejectsInventedEvidenceReferences() {
        var transport = new FixtureTransport(true);
        assertThatThrownBy(() -> command.analyze(screen(), evidence(), Map.of("DEMO", "LONG_WATCH"),
                false, transport, "test-model", 4096, 65536))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("evidence reference");
    }

    @Test
    void sendsConfiguredMultilinePromptVerbatimAndRecordsItsFingerprint() throws Exception {
        String override = "POC prompt.\n\nUse only supplied evidence.";
        var transport = new FixtureTransport(false);
        var result = new LevelOneCommand(json, override).analyze(screen(), evidence(),
                Map.of("DEMO", "LONG_WATCH"), false, transport, "test-model", 4096, 65536);
        assertThat(transport.systemPrompt).isEqualTo(override);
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
        var result = new LevelOneCommand(json, "", strategies).analyze(screen(), evidence(),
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
        assertThatThrownBy(() -> new LevelOneCommand(json, "", "[" + strategy + "," + strategy + "]"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unique");
        assertThatThrownBy(() -> new LevelOneCommand(json, "", "[]"))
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
                    .isEqualTo("INSUFFICIENT_DATA");
        }
        assertThat(transport.request).isNull();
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
        root.putArray("stocks").addObject().put("symbol", "DEMO").putObject("evidence_by_domain")
                .putArray("HISTORICAL_AND_PREDICTIVE").addObject().put("source", "FYERS").put("status", "SUCCESS")
                .put("fetched_at", cutoff.toString()).put("detail", "Session summary built from this run")
                .putObject("payload").put("completed_bars", 30);
        return root;
    }

    private final class FixtureTransport implements StructuredChatCompletionTransport {
        private final boolean inventReference;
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
                request = json.readTree(userPrompt);
                this.systemPrompt = systemPrompt;
                this.schema = schema;
                assertThat(schema.path("properties").has("stockAnalyses")).isTrue();
                var response = json.createObjectNode();
                for (String key : List.of("requestId", "snapshotId", "schemaVersion", "analysisLevel"))
                    response.set(key, request.get(key));
                response.putObject("marketAssessment").put("marketTrend", "BULLISH").put("summary", "Fixture");
                response.putArray("warnings");
                var candidate = request.path("stockCandidates").path(0).path("evidence");
                var stock = response.putArray("stockAnalyses").addObject().put("symbol", "DEMO").put("summary", "Fixture");
                stock.putArray("warnings");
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
                    strategy.putArray("evidenceRefs").add(candidate.path("marketData").path(0).path("evidenceId").asText());
                }
                var trade = stock.putObject("recommendation").put("action", "BUY").put("direction", "LONG")
                        .put("primaryStrategy", strategies.get(0).path("strategyId").asText()).put("entryPrice", 100)
                        .put("entryTrigger", "Volume confirmation").put("stopLoss", 90)
                        .put("target1", 105).put("target2", 120).put("holdingPeriod", "INTRADAY")
                        .put("invalidationCondition", "Below stop");
                trade.putObject("entryRange").put("minimum", 99).put("maximum", 101);
                var scores = stock.putObject("scoreBreakdown");
                request.path("scoringConfiguration").fieldNames().forEachRemaining(key -> scores.put(key, 90));
                var coverage = stock.putObject("evidenceAssessment");
                candidate.fields().forEachRemaining(field -> {
                    boolean present = !field.getValue().isEmpty();
                    var row = coverage.putObject(field.getKey()).put("status", present ? "ANALYZED" : "MISSING")
                            .put("signal", present ? "BULLISH" : "UNKNOWN").put("impact", "LOW")
                            .put("summary", "Fixture");
                    var refs = row.putArray("evidenceRefs");
                    if (present) refs.add(inventReference ? "UNKNOWN" : field.getValue().get(0).path("evidenceId").asText());
                });
                return json.writeValueAsString(response);
            } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
                throw new AssertionError(failure);
            }
        }
    }
}
