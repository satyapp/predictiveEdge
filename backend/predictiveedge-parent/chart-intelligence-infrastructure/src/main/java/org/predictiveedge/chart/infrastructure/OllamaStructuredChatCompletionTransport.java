package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;

/** Ollama implementation retained for local development and explicit provider selection. */
final class OllamaStructuredChatCompletionTransport implements StructuredChatCompletionTransport {
    private final ObjectMapper json;
    private final HttpClient http;
    private final URI endpoint;
    private final Duration timeout;
    private final int contextTokens;

    OllamaStructuredChatCompletionTransport(ObjectMapper json, HttpClient http, URI endpoint,
            Duration timeout, int contextTokens) {
        this.json = Objects.requireNonNull(json);
        this.http = Objects.requireNonNull(http);
        this.endpoint = Objects.requireNonNull(endpoint);
        this.timeout = Objects.requireNonNull(timeout);
        this.contextTokens = contextTokens;
    }

    @Override public String provider() { return "ollama"; }

    @Override
    public String complete(String model, String systemPrompt, String userPrompt,
            ObjectNode schema, int maximumOutputTokens) {
        ObjectNode request = json.createObjectNode();
        request.put("model", model).put("stream", false).put("think", false);
        var messages = request.putArray("messages");
        messages.addObject().put("role", "system").put("content", systemPrompt);
        messages.addObject().put("role", "user").put("content", userPrompt);
        request.set("format", schema);
        request.putObject("options").put("temperature", 0)
                .put("num_ctx", contextTokens).put("num_predict", maximumOutputTokens);
        try {
            HttpRequest httpRequest = HttpRequest.newBuilder(endpoint).timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(request))).build();
            HttpResponse<String> response = http.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300)
                throw new IllegalStateException("Ollama returned HTTP " + response.statusCode());
            String content = responseBody(response.body());
            if (content == null || content.isBlank()) throw new IllegalStateException("Ollama content is missing");
            return content;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ollama analysis was interrupted", failure);
        } catch (IOException failure) {
            throw new IllegalStateException("Ollama analysis is unavailable", failure);
        }
    }

    private String responseBody(String raw) throws IOException {
        return json.readTree(raw).path("message").path("content").asText(null);
    }
}
