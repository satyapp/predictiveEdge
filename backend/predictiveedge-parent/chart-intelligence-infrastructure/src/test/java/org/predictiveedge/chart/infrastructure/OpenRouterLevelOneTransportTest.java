package org.predictiveedge.chart.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class OpenRouterLevelOneTransportTest {
    @Test
    void sendsStrictJsonSchemaToConfiguredEndpointAndReturnsUsage() throws Exception {
        var json = new ObjectMapper();
        var client = new StubClient();
        client.body = """
                {"choices":[{"finish_reason":"stop","message":{"content":"{}"}}],
                 "usage":{"prompt_tokens":45,"completion_tokens":3}}
                """;
        URI endpoint = URI.create("https://example.test/api/v1/chat/completions");
        var transport = new OpenRouterStructuredChatCompletionTransport(json, client, endpoint,
                Duration.ofSeconds(5), "test-key", "", "", true);
        var schema = json.createObjectNode().put("type", "object");
        var reply = transport.completeWithUsage("fixture", "System instructions", "{\"snapshotId\":\"test\"}", schema, 2000);
        var http = client.request;
        var body = json.readTree(body(http));
        assertThat(http.uri()).isEqualTo(endpoint);
        assertThat(http.headers().firstValue("Authorization")).contains("Bearer test-key");
        assertThat(body.path("messages").path(0).path("content").asText()).isEqualTo("System instructions");
        assertThat(body.path("messages").path(1).path("content").asText()).isEqualTo("{\"snapshotId\":\"test\"}");
        assertThat(body.at("/response_format/json_schema/strict").asBoolean()).isTrue();
        assertThat(body.at("/response_format/json_schema/schema")).isEqualTo(schema);
        assertThat(body.at("/provider/require_parameters").asBoolean()).isTrue();
        assertThat(body.has("temperature")).isFalse();
        assertThat(reply.usage().path("prompt_tokens").asInt()).isEqualTo(45);

        client.body = """
                {"choices":[{"finish_reason":"length","message":{"content":"{}"}}]}
                """;
        assertThatThrownBy(() -> transport.complete("fixture", "System instructions", "{}", schema, 2000))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("2000-token output limit");
    }

    @Test
    void retriesWithSameModelAndSchemaInPromptWhenStrictRoutingIsRejected() throws Exception {
        var json = new ObjectMapper();
        var client = new StubClient();
        client.firstResponse = new StubResponse(null, """
                {"error":{"message":"No endpoints found that can handle the requested parameters."}}
                """, 404);
        client.body = """
                {"choices":[{"finish_reason":"stop","message":{"content":"{}"}}]}
                """;
        var transport = new OpenRouterStructuredChatCompletionTransport(json, client,
                URI.create("https://example.test/api/v1/chat/completions"), Duration.ofSeconds(5),
                "test-key", "", "", true);
        var schema = json.createObjectNode().put("type", "object");

        assertThat(transport.complete("fixture", "System instructions", "Synthetic input", schema, 2000))
                .isEqualTo("{}");
        var retry = json.readTree(body(client.request));
        assertThat(retry.path("model").asText()).isEqualTo("fixture");
        assertThat(retry.at("/response_format/type").asText()).isEqualTo("json_object");
        assertThat(retry.at("/messages/0/content").asText()).contains("System instructions", schema.toString());
        assertThat(retry.at("/messages/1/content").asText()).isEqualTo("Synthetic input");
    }

    @Test
    void startsHaikuLevelOneInJsonObjectModeAndIdentifiesRoutingFailures() throws Exception {
        var json = new ObjectMapper();
        var client = new StubClient();
        client.firstResponse = new StubResponse(null, """
                {"error":{"message":"No endpoints found that can handle the requested parameters."}}
                """, 404);
        var transport = new OpenRouterStructuredChatCompletionTransport(json, client,
                URI.create("https://example.test/api/v1/chat/completions"), Duration.ofSeconds(5),
                "test-key", "", "", true);
        var schema = json.createObjectNode().put("type", "object");

        assertThatThrownBy(() -> transport.complete("anthropic/claude-haiku-5.5",
                "System instructions", "Synthetic input", schema, 2000))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HTTP 404 in json_object mode")
                .hasMessageContaining("no provider route");
        var request = json.readTree(body(client.request));
        assertThat(request.at("/response_format/type").asText()).isEqualTo("json_object");
        assertThat(request.at("/reasoning/effort").asText()).isEqualTo("low");
        assertThat(request.at("/messages/0/content").asText()).contains(schema.toString());
    }

    private static String body(HttpRequest request) throws Exception {
        var bytes = new ByteArrayOutputStream();
        var result = new CompletableFuture<String>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer item) {
                byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                bytes.writeBytes(chunk);
            }
            @Override public void onError(Throwable error) { result.completeExceptionally(error); }
            @Override public void onComplete() { result.complete(bytes.toString(StandardCharsets.UTF_8)); }
        });
        return result.get(1, TimeUnit.SECONDS);
    }

    private static final class StubClient extends HttpClient {
        private HttpRequest request;
        private String body;
        private StubResponse firstResponse;

        @Override
        @SuppressWarnings("unchecked")
        public <T> HttpResponse<T> send(HttpRequest sent, HttpResponse.BodyHandler<T> handler) {
            request = sent;
            if (firstResponse != null) {
                var response = firstResponse;
                firstResponse = null;
                return (HttpResponse<T>) response;
            }
            return (HttpResponse<T>) new StubResponse(sent, body, 200);
        }

        @Override public Optional<java.net.CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<java.net.ProxySelector> proxy() { return Optional.empty(); }
        @Override public javax.net.ssl.SSLContext sslContext() { throw new UnsupportedOperationException(); }
        @Override public javax.net.ssl.SSLParameters sslParameters() { throw new UnsupportedOperationException(); }
        @Override public Optional<java.net.Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<java.util.concurrent.Executor> executor() { return Optional.empty(); }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest req, HttpResponse.BodyHandler<T> handler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest req, HttpResponse.BodyHandler<T> handler,
                HttpResponse.PushPromiseHandler<T> pushHandler) {
            throw new UnsupportedOperationException();
        }
    }

    private record StubResponse(HttpRequest request, String body, int statusCode) implements HttpResponse<String> {
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        @Override public java.net.http.HttpHeaders headers() {
            return java.net.http.HttpHeaders.of(java.util.Map.of(), (name, value) -> true);
        }
        @Override public Optional<javax.net.ssl.SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return request.uri(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }
}
