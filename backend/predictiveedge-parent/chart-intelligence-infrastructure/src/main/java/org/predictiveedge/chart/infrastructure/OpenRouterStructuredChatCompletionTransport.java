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

/** OpenRouter chat-completions transport with JSON output and no secret/body logging. */
final class OpenRouterStructuredChatCompletionTransport implements StructuredChatCompletionTransport {
    private static final String HAIKU_55 = "anthropic/claude-haiku-5.5";
    private final ObjectMapper json;
    private final HttpClient http;
    private final URI endpoint;
    private final Duration timeout;
    private final String apiKey;
    private final String applicationUrl;
    private final String applicationName;
    private final boolean allowJsonObjectFallback;

    OpenRouterStructuredChatCompletionTransport(ObjectMapper json, HttpClient http, URI endpoint,
            Duration timeout, String apiKey, String applicationUrl, String applicationName,
            boolean allowJsonObjectFallback) {
        this.json = Objects.requireNonNull(json);
        this.http = Objects.requireNonNull(http);
        this.endpoint = Objects.requireNonNull(endpoint);
        this.timeout = Objects.requireNonNull(timeout);
        this.apiKey = required(apiKey, "OpenRouter API key");
        this.applicationUrl = optional(applicationUrl);
        this.applicationName = optional(applicationName);
        this.allowJsonObjectFallback = allowJsonObjectFallback;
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
        // Strict routing requires support for every sent parameter, including optional sampling controls.
        request.put("stream", false).put("max_tokens", maximumOutputTokens);
        var messages = request.putArray("messages");
        messages.addObject().put("role", "system").put("content", systemPrompt);
        messages.addObject().put("role", "user").put("content", userPrompt);
        ObjectNode format = request.putObject("response_format");
        format.put("type", "json_schema");
        ObjectNode jsonSchema = format.putObject("json_schema");
        jsonSchema.put("name", "predictiveedge_analysis").put("strict", true).set("schema", schema);
        request.putObject("provider").put("require_parameters", true);
        try {
            // Haiku rejects the compiled Level 1 schema. Level 1 validates the full schema locally.
            boolean jsonObjectMode = allowJsonObjectFallback && HAIKU_55.equals(request.path("model").asText());
            if (jsonObjectMode) {
                request.putObject("reasoning").put("effort", "low");
                useJsonObjectMode(request, systemPrompt
                        + "\nKeep each explanation brief while including every required field.", schema);
            }
            HttpResponse<String> response = send(request);
            if (!jsonObjectMode && allowJsonObjectFallback && rejectedStrictSchema(response)) {
                useJsonObjectMode(request, systemPrompt, schema);
                response = send(request);
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300)
                throw new IllegalStateException("OpenRouter returned HTTP " + response.statusCode()
                        + " in " + request.path("response_format").path("type").asText() + " mode"
                        + (response.statusCode() == 404 && noParameterRoute(errorBody(response))
                                ? ": no provider route supports these request parameters." : "."));
            JsonNode body = json.readTree(response.body());
            JsonNode choice = body.path("choices").path(0);
            JsonNode finish = choice.path("finish_reason");
            if ("length".equals(finish.asText())) {
                throw new IllegalStateException("OpenRouter did not complete the structured response: "
                        + "hit the " + maximumOutputTokens + "-token output limit.");
            }
            if (!finish.isMissingNode() && !"stop".equals(finish.asText()))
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

    private void useJsonObjectMode(ObjectNode request, String systemPrompt, ObjectNode schema)
            throws com.fasterxml.jackson.core.JsonProcessingException {
        request.putObject("response_format").put("type", "json_object");
        ((ObjectNode) request.path("messages").path(0)).put("content", systemPrompt
                + "\n\nReturn a JSON object that conforms to this response schema:\n"
                + json.writeValueAsString(schema));
    }

    private HttpResponse<String> send(ObjectNode request) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint).timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json");
        if (!applicationUrl.isEmpty()) builder.header("HTTP-Referer", applicationUrl);
        if (!applicationName.isEmpty()) builder.header("X-Title", applicationName);
        return http.send(builder.POST(HttpRequest.BodyPublishers.ofString(
                json.writeValueAsString(request))).build(), HttpResponse.BodyHandlers.ofString());
    }

    private boolean rejectedStrictSchema(HttpResponse<String> response) {
        int status = response.statusCode();
        if (status != 400 && status != 404) return false;
        JsonNode error = errorBody(response);
        if (status == 404) return noParameterRoute(error);
        String details = error.path("metadata").path("raw").asText();
        return details.contains("The compiled grammar is too large")
                || details.contains("output_config.format.schema: Invalid schema");
    }

    private static boolean noParameterRoute(JsonNode error) {
        return error.path("message").asText().startsWith("No endpoints found that can handle the requested parameters");
    }

    private JsonNode errorBody(HttpResponse<String> response) {
        try {
            return json.readTree(response.body()).path("error");
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalidError) {
            return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
        }
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + " is required");
        return value.trim();
    }

    private static String optional(String value) { return value == null ? "" : value.trim(); }
}
