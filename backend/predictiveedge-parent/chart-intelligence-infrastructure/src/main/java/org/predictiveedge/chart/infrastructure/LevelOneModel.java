package org.predictiveedge.chart.infrastructure;

record LevelOneModel(StructuredChatCompletionTransport transport, String model, int outputTokens, int contextTokens) { }
