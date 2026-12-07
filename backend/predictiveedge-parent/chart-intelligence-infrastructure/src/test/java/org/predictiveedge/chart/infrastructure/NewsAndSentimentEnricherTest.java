package org.predictiveedge.chart.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class NewsAndSentimentEnricherTest {
    private final ObjectMapper json = new ObjectMapper();
    private final NewsAndSentimentEnricher enricher = new NewsAndSentimentEnricher(json);
    private final Instant cutoff = Instant.parse("2026-12-04T04:41:02Z");
    private final LocalDate analysisDate = LocalDate.parse("2026-12-04");

    @Test
    void unwrapsOnceCleansClassifiesDeduplicatesAndRemovesProviderNoise() throws Exception {
        String news = """
                {"news":[
                  {"postId":101,"NSEcode":"DEMO","pubDate":"2026-12-04 09:30:00","source":"BSE India",
                   "title":"Demo wins major order","description":"<p>Company won an order worth ₹500 crore.</p>",
                   "descriptionHTML":"<a data-app='x'>duplicate html</a>","currentPrice":99,"dayChangeP":-1.2,
                   "insight":"Stock trades above its moving averages"},
                  {"postId":102,"NSEcode":"DEMO","pubDate":"2026-12-04 09:31:00","source":"Economic Times",
                   "title":"Press release: Demo wins major order","description":"Company won an order worth ₹500 crore."},
                  {"postId":103,"NSEcode":"OTHER","pubDate":"2026-12-04 09:32:00","source":"BSE India",
                   "title":"Other company wins order","description":"Unrelated."}
                ]}
                """;
        var payload = json.createObjectNode();
        payload.putObject("structuredContent").put("result", news);
        payload.putArray("content").addObject().put("type", "text").put("text", news);

        var result = enricher.enrich(payload, "TRENDLYNE", "DEMO", analysisDate, cutoff, cutoff);

        assertThat(result.at("/coverage/recordsReceived").asInt()).isEqualTo(3);
        assertThat(result.at("/coverage/duplicatesConsolidated").asInt()).isEqualTo(1);
        assertThat(result.path("qualifiedEvents")).as(result.toPrettyString()).hasSize(1);
        assertThat(result.at("/qualifiedEvents/0/eventType").asText()).isEqualTo("ORDER");
        assertThat(result.at("/qualifiedEvents/0/sourceReferences")).hasSize(2);
        String compact = result.toString();
        assertThat(compact).doesNotContain("descriptionHTML", "currentPrice", "dayChangeP", "moving averages", "<p>");
    }

    @Test
    void keepsIncompleteRatingPendingAndRejectsFutureDatedNews() throws Exception {
        var payload = json.readTree("""
                {"items":[
                  {"postId":201,"NSEcode":"DEMO","pubDate":"2026-12-04 09:44:00","source":"BSE India",
                   "title":"Company intimates ESG rating","description":"Company has received an ESG rating."},
                  {"postId":202,"NSEcode":"DEMO","pubDate":"2026-12-05 09:30:00","source":"BSE India",
                   "title":"Future result","description":"Net profit increased 20%."}
                ]}
                """);

        var result = enricher.enrich(payload, "TRENDLYNE", "DEMO", analysisDate, cutoff, cutoff);

        assertThat(result.path("qualifiedEvents")).isEmpty();
        assertThat(result.path("pendingEvents")).hasSize(1);
        assertThat(result.at("/pendingEvents/0/eventType").asText()).isEqualTo("ESG_RATING");
        assertThat(result.at("/pendingEvents/0/sentiment").asText()).isEqualTo("UNKNOWN");
        assertThat(result.at("/pendingEvents/0/scoringEligible").asBoolean()).isFalse();
        assertThat(result.at("/coverage/futureDatedRejected").asInt()).isEqualTo(1);
        assertThat(result.path("freshMaterialCatalystConfirmed").asBoolean()).isFalse();
    }

    @Test
    void consolidatesDifferentlyTitledReportsOfTheSameEarningsEvent() throws Exception {
        var payload = json.readTree("""
                {"news":[
                  {"postId":211,"NSEcode":"DEMO","pubDate":"2026-12-04 10:00:00","source":"BSE India",
                   "title":"Quarterly financial results","description":"Net profit increased 12% to ₹150 crore."},
                  {"postId":212,"NSEcode":"DEMO","pubDate":"2026-12-04 10:05:00","source":"Economic Times",
                   "title":"Demo Q2 profit grows 12%","description":"Quarterly net profit increased 12% to ₹150 crore."},
                  {"postId":213,"NSEcode":"DEMO","pubDate":"2026-11-20 10:00:00","source":"BSE India",
                   "title":"Older quarterly financial results","description":"Net profit increased 8% to ₹130 crore."}
                ]}
                """);

        var result = enricher.enrich(payload, "TRENDLYNE", "DEMO", analysisDate, cutoff, cutoff);

        assertThat(result.at("/coverage/duplicatesConsolidated").asInt()).isEqualTo(1);
        assertThat(result.at("/qualifiedEvents/0/eventType").asText()).isEqualTo("EARNINGS");
        assertThat(result.at("/qualifiedEvents/0/sourceReferences")).hasSize(2);
    }

    @Test
    void excludesPriorDateNewsEvenIfRecentOrMaterial() throws Exception {
        var payload = json.readTree("""
                {"data":[
                  {"postId":301,"NSEcode":"DEMO","pubDate":"2026-12-03T18:29:59Z","source":"BSE India",
                   "title":"Annual general meeting transcript","description":"Routine AGM transcript."},
                  {"postId":302,"NSEcode":"DEMO","pubDate":"2026-11-20 10:00:00","source":"Reuters",
                   "title":"Company reports loan fraud exposure","description":"Company reported a ₹1,322 crore loan fraud exposure."}
                ]}
                """);

        var result = enricher.enrich(payload, "TRENDLYNE", "DEMO", analysisDate, cutoff, cutoff);

        assertThat(result.path("qualifiedEvents")).isEmpty();
        assertThat(result.path("pendingEvents")).isEmpty();
        assertThat(result.path("dataStatus").asText()).isEqualTo("UNAVAILABLE");
        assertThat(result.at("/coverage/publishedOnAnalysisDate").asInt()).isZero();
    }
}
