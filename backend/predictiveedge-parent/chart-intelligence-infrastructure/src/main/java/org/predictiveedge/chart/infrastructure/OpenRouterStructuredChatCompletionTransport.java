package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Objects;

/** OpenRouter chat-completions transport with strict structured output and no secret/body logging. */
final class OpenRouterStructuredChatCompletionTransport implements StructuredChatCompletionTransport {
    private final ObjectMapper json;
    private final HttpClient http;
    private final URI endpoint;
    private final Duration timeout;
    private final String apiKey;
    private final String applicationUrl;
    private final String applicationName;

    OpenRouterStructuredChatCompletionTransport(ObjectMapper json, HttpClient http, URI endpoint,
            Duration timeout, String apiKey, String applicationUrl, String applicationName) {
        this.json = Objects.requireNonNull(json);
        this.http = Objects.requireNonNull(http);
        this.endpoint = Objects.requireNonNull(endpoint);
        this.timeout = Objects.requireNonNull(timeout);
        this.apiKey = required(apiKey, "OpenRouter API key");
        this.applicationUrl = optional(applicationUrl);
        this.applicationName = optional(applicationName);
    }

    @Override public String provider() { return "openrouter"; }

    @Override
    public String complete(String model, String systemPrompt, String userPrompt,
            ObjectNode schema, int maximumOutputTokens) {
        return completeWithUsage(model, systemPrompt, userPrompt, schema, maximumOutputTokens).content();
    }

    @Override
    public Completion completeWithUsage(String model, String systemPrompt, String userPrompt,
            ObjectNode schema, int maximumOutputTokens) {
        ObjectNode request = json.createObjectNode();
        request.put("model", required(model, "OpenRouter model"));
        request.put("stream", false).put("temperature", 0).put("max_tokens", maximumOutputTokens);
        var messages = request.putArray("messages");
        messages.addObject().put("role", "system").put("content", systemPrompt);
        messages.addObject().put("role", "user").put("content", userPrompt);
        ObjectNode format = request.putObject("response_format");
        format.put("type", "json_schema");
        ObjectNode jsonSchema = format.putObject("json_schema");
        jsonSchema.put("name", "predictiveedge_analysis").put("strict", true).set("schema", schema);
        request.putObject("provider").put("require_parameters", true);
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint).timeout(timeout)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json");
            if (!applicationUrl.isEmpty()) builder.header("HTTP-Referer", applicationUrl);
            if (!applicationName.isEmpty()) builder.header("X-Title", applicationName);
            HttpResponse<String> response = http.send(builder
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(request))).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300)
                throw new IllegalStateException("OpenRouter returned HTTP " + response.statusCode());
            JsonNode body = json.readTree(response.body());
            JsonNode choice = body.path("choices").path(0);
            if (!choice.path("finish_reason").isMissingNode() && !"stop".equals(choice.path("finish_reason").asText()))
                throw new IllegalStateException("OpenRouter did not complete the structured response");
            JsonNode message = choice.path("message");
            if (!message.path("refusal").isMissingNode() && !message.path("refusal").isNull())
                throw new IllegalStateException("OpenRouter model refused the analysis request");
            String content = message.path("content").asText(null);
            if (content == null || content.isBlank())
                throw new IllegalStateException("OpenRouter returned no structured content");
            return new Completion(content, body.get("usage"));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("OpenRouter analysis was interrupted", failure);
        } catch (HttpTimeoutException failure) {
            throw new IllegalStateException("OpenRouter exceeded its " + timeout.toSeconds()
                    + " second timeout", failure);
        } catch (IOException failure) {
            throw new IllegalStateException("OpenRouter is unavailable", failure);
        }
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + " is required");
        return value.trim();
    }

    private static String optional(String value) { return value == null ? "" : value.trim(); }
}
