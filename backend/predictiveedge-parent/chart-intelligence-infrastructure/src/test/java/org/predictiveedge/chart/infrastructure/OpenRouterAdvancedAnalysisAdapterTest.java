package org.predictiveedge.chart.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.predictiveedge.chart.application.PreOpenOllamaAnalysis;
import org.predictiveedge.chart.application.StageOneAnalysisBundle;
import org.predictiveedge.chart.application.StageOneGoldenCopy;

class OpenRouterAdvancedAnalysisAdapterTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @Test
    void bindsAdvancedResultToAuthoritativeStageOneFingerprint() {
        var transport = new CapturingTransport();
        Instant now = Instant.parse("2026-12-02T06:00:00Z");
        var adapter = new OpenRouterAdvancedAnalysisAdapter(json, transport, "openai/gpt-6.2-sol", 4096,
                Clock.fixed(now, ZoneOffset.UTC));
        var analysis = new PreOpenOllamaAnalysis("anthropic/claude-haiku-5.5", now.minusSeconds(2), true,
                "MIXED", "Overview", List.of(), List.of("Caution"));
        var goldenCopy = new StageOneGoldenCopy("v1", "TOP_GAINERS", now.minusSeconds(1),
                "abc123", "{\"module\":\"evidence\"}", analysis, "OPTIONAL_ON_REQUEST");

        var result = adapter.analyze(new StageOneAnalysisBundle(UUID.randomUUID(), UUID.randomUUID(), goldenCopy));

        assertThat(result.modelId()).isEqualTo("openrouter:openai/gpt-6.2-sol");
        assertThat(result.inputFingerprint()).isEqualTo("abc123");
        assertThat(result.confidencePercent()).isEqualByComparingTo(new BigDecimal("82.5"));
        assertThat(transport.userPrompt).contains("abc123", "stage_one_analysis", "intelligence_evidence");
        assertThat(transport.schema.path("required")).hasSize(5);
    }

    private static final class CapturingTransport implements StructuredChatCompletionTransport {
        private String userPrompt;
        private ObjectNode schema;

        @Override public String provider() { return "openrouter"; }

        @Override
        public String complete(String model, String systemPrompt, String userPrompt,
                ObjectNode schema, int maximumOutputTokens) {
            this.userPrompt = userPrompt;
            this.schema = schema;
            return """
                    {"recommendation":"KEEP WATCHLIST","confidence_percent":82.5,
                     "rationale":"Evidence is consistent.","enhancements":["Add breadth"],
                     "risks":["Opening confirmation remains pending"]}
                    """;
        }
    }
}
