package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** Provider-neutral boundary for a non-streaming, JSON-schema constrained chat completion. */
interface StructuredChatCompletionTransport {
    String provider();

    String complete(String model, String systemPrompt, String userPrompt,
            ObjectNode schema, int maximumOutputTokens);
}
