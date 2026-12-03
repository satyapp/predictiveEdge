package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.JsonNode;

/** Provider-neutral boundary for a non-streaming, JSON-schema constrained chat completion. */
interface StructuredChatCompletionTransport {
    String provider();

    String complete(String model, String systemPrompt, String userPrompt,
            ObjectNode schema, int maximumOutputTokens);

    default Completion completeWithUsage(String model, String systemPrompt, String userPrompt,
            ObjectNode schema, int maximumOutputTokens) {
        return new Completion(complete(model, systemPrompt, userPrompt, schema, maximumOutputTokens), null);
    }

    record Completion(String content, JsonNode usage) { }
}
