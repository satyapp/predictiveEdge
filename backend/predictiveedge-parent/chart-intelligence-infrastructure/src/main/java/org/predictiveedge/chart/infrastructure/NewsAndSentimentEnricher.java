package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Converts provider news repositories into compact, cutoff-safe intraday news intelligence. */
final class NewsAndSentimentEnricher {
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    private static final int MAX_QUALIFIED_EVENTS = 5;
    private static final int MAX_PENDING_EVENTS = 3;
    private static final Pattern TAGS = Pattern.compile("(?s)<[^>]*>");
    private static final Pattern COMMENTS = Pattern.compile("(?s)<!--.*?-->");
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final Set<String> ARTICLE_ARRAY_NAMES = Set.of("news", "items", "articles", "data", "results");
    private static final List<DateTimeFormatter> LOCAL_TIMESTAMPS = List.of(
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
            DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm:ss", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm:ss", Locale.ENGLISH));

    private final ObjectMapper json;

    NewsAndSentimentEnricher(ObjectMapper json) {
        this.json = json;
    }

    ObjectNode enrich(JsonNode providerPayload, String provider, String symbol, LocalDate analysisDate,
            Instant cutoff, Instant retrievedAt) {
        JsonNode decoded = decode(providerPayload);
        List<JsonNode> records = articleRecords(decoded);
        List<Event> events = new ArrayList<>();
        int futureDated = 0;
        int onAnalysisDate = 0;
        for (JsonNode record : records) {
            Instant publishedAt = timestamp(record);
            if (publishedAt == null || publishedAt.isAfter(cutoff) || publishedAt.isAfter(retrievedAt)) {
                if (publishedAt != null && publishedAt.isAfter(cutoff)) futureDated++;
                continue;
            }
            if (!LocalDate.ofInstant(publishedAt, MARKET_ZONE).equals(analysisDate)) continue;
            onAnalysisDate++;
            long ageHours = Math.max(0, Duration.between(publishedAt, cutoff).toHours());
            Event event = event(record, provider, symbol, cutoff, publishedAt, ageHours);
            if (event != null) events.add(event);
        }

        List<Event> consolidated = consolidate(events);
        List<Event> ranked = consolidated.stream()
                .sorted(Comparator.comparingInt(Event::score).reversed()
                        .thenComparing(Comparator.comparing(Event::publishedAt).reversed()))
                .toList();

        var output = json.createObjectNode();
        output.put("schemaVersion", "news-intelligence-v1");
        output.put("provider", provider);
        output.put("scope", "STOCK");
        output.put("symbol", symbol);
        output.put("publicationDate", analysisDate.toString());
        output.put("asOf", cutoff.toString());
        var qualified = output.putArray("qualifiedEvents");
        var pending = output.putArray("pendingEvents");
        int excluded = 0;
        for (Event event : ranked) {
            if (event.score() >= 75 && event.scoringEligible() && !event.unresolvedMaterialRisk()
                    && qualified.size() < MAX_QUALIFIED_EVENTS) {
                qualified.add(toJson(event));
            } else if (((event.score() >= 50 && !"LONG_TERM".equals(event.impactHorizon())
                    && !"VERY_LOW".equals(event.impact())) || event.unresolvedMaterialRisk())
                    && pending.size() < MAX_PENDING_EVENTS) {
                pending.add(toJson(event));
            } else {
                excluded++;
            }
        }
        excluded += Math.max(0, ranked.size() - qualified.size() - pending.size() - excluded);

        var coverage = output.putObject("coverage");
        coverage.put("recordsReceived", records.size());
        coverage.put("publishedOnAnalysisDate", onAnalysisDate);
        coverage.put("futureDatedRejected", futureDated);
        coverage.put("duplicatesConsolidated", Math.max(0, events.size() - ranked.size()));
        coverage.put("qualifiedEvents", qualified.size());
        coverage.put("pendingEnrichment", pending.size());
        coverage.put("excludedEvents", excluded);
        output.put("dataStatus", onAnalysisDate == 0 ? "UNAVAILABLE"
                : qualified.isEmpty() && pending.isEmpty() ? "INSUFFICIENT" : pending.isEmpty() ? "COMPLETE" : "PARTIAL");
        output.put("overallSentiment", aggregateSentiment(qualified));
        output.put("freshMaterialCatalystConfirmed", hasFreshMaterialCatalyst(qualified, cutoff));
        return output;
    }

    private static List<Event> consolidate(List<Event> events) {
        var consolidated = new ArrayList<Event>();
        events.stream().sorted(Comparator.comparing(Event::publishedAt).reversed()).forEach(event -> {
            for (int index = 0; index < consolidated.size(); index++) {
                Event existing = consolidated.get(index);
                if (sameUnderlyingEvent(existing, event)) {
                    consolidated.set(index, existing.merge(event));
                    return;
                }
            }
            consolidated.add(event);
        });
        return List.copyOf(consolidated);
    }

    private static boolean sameUnderlyingEvent(Event left, Event right) {
        if (left.deduplicationKey().equals(right.deduplicationKey())) return true;
        return left.eventType().equals("EARNINGS") && right.eventType().equals("EARNINGS")
                && Duration.between(left.publishedAt(), right.publishedAt()).abs().compareTo(Duration.ofDays(5)) <= 0;
    }

    private Event event(JsonNode record, String provider, String symbol, Instant cutoff,
            Instant publishedAt, long ageHours) {
        String recordSymbol = text(record, "NSEcode", "nseCode", "symbol", "stockCode");
        if (!recordSymbol.isBlank() && !sameSymbol(recordSymbol, symbol)) return null;
        String title = clean(text(record, "title", "headline", "name"), 220);
        String description = clean(text(record, "description", "summary", "content", "descriptionHTML"), 600);
        if (title.isBlank() && description.isBlank()) return null;
        String eventType = eventType(title + " " + description, text(record, "postType", "type", "category"));
        int materiality = materiality(eventType, title + " " + description);
        int recency = recency(ageHours, publishedAt, cutoff, eventType);
        String source = clean(text(record, "source", "publisher", "newsSource"), 100);
        int reliability = reliability(source, provider);
        int completeness = completeness(eventType, title, description);
        int score = rounded(0.25 * 100 + 0.25 * materiality + 0.20 * recency
                + 0.15 * reliability + 0.10 * 100 + 0.05 * completeness);
        String sentiment = sentiment(eventType, title + " " + description, completeness);
        boolean unresolvedRisk = Set.of("FRAUD_OR_FINANCIAL_EXPOSURE", "REGULATORY_ACTION", "MATERIAL_LEGAL")
                .contains(eventType) && ageHours > 72 && ageHours <= 24L * 90;
        boolean eligible = completeness >= 50 && !"UNKNOWN".equals(sentiment)
                && !(Set.of("ESG_RATING", "CREDIT_RATING").contains(eventType) && completeness < 75);
        String postId = text(record, "postId", "id", "articleId");
        String idSeed = provider + "|" + (postId.isBlank() ? title + "|" + publishedAt : postId);
        String eventId = "NEWS-" + digest(idSeed).substring(0, 12).toUpperCase(Locale.ROOT);
        String deduplicationKey = eventType + "|" + normalizeTitle(title);
        var references = new ArrayList<SourceReference>();
        references.add(new SourceReference(postId, source, publishedAt));
        return new Event(eventId, deduplicationKey, publishedAt, source, eventType, title,
                facts(description, completeness), sentiment, impact(materiality), horizon(ageHours),
                verification(source, completeness), score, eligible, unresolvedRisk, references);
    }

    private ObjectNode toJson(Event event) {
        var node = json.createObjectNode();
        node.put("eventId", event.eventId());
        node.put("publishedAt", event.publishedAt().toString());
        node.put("source", event.source().isBlank() ? "UNKNOWN" : event.source());
        node.put("eventType", event.eventType());
        node.put("summary", event.summary());
        var facts = node.putArray("materialFacts");
        event.materialFacts().forEach(facts::add);
        node.put("sentiment", event.sentiment());
        node.put("impact", event.impact());
        node.put("impactHorizon", event.impactHorizon());
        node.put("novelty", event.references().size() > 1 ? "CONSOLIDATED" : "NEW");
        node.put("verificationStatus", event.verificationStatus());
        node.put("relevanceScore", event.score());
        node.put("confidence", confidence(event.verificationStatus()));
        node.put("scoringEligible", event.scoringEligible());
        var references = node.putArray("sourceReferences");
        event.references().forEach(reference -> {
            var item = references.addObject();
            if (!reference.postId().isBlank()) item.put("postId", reference.postId());
            item.put("source", reference.source().isBlank() ? "UNKNOWN" : reference.source());
            item.put("publishedAt", reference.publishedAt().toString());
        });
        return node;
    }

    /** Prefer structuredContent.result and deliberately ignore the duplicated content[0].text representation. */
    private JsonNode decode(JsonNode payload) {
        if (payload == null || payload.isNull()) return json.createObjectNode();
        JsonNode result = payload.path("structuredContent").path("result");
        JsonNode decoded = parseJson(result);
        if (decoded != null) return decoded;
        if (result.isContainerNode()) return result;
        for (JsonNode content : payload.path("content")) {
            decoded = parseJson(content.path("text"));
            if (decoded != null) return decoded;
        }
        return payload;
    }

    private JsonNode parseJson(JsonNode value) {
        if (!value.isTextual() || value.asText().isBlank()) return null;
        try {
            return json.readTree(value.asText());
        } catch (JsonProcessingException ignored) {
            return null;
        }
    }

    private List<JsonNode> articleRecords(JsonNode root) {
        var records = new ArrayList<JsonNode>();
        if (root.isArray() && looksLikeArticleArray(root)) {
            root.forEach(records::add);
            return records;
        }
        collectArticleArrays(root, records, new HashSet<>());
        return records;
    }

    private void collectArticleArrays(JsonNode node, List<JsonNode> records, Set<JsonNode> visited) {
        if (node == null || !node.isContainerNode() || !visited.add(node)) return;
        if (node.isObject()) {
            node.fields().forEachRemaining(field -> {
                JsonNode value = field.getValue();
                if (value.isArray() && (ARTICLE_ARRAY_NAMES.contains(field.getKey().toLowerCase(Locale.ROOT))
                        || looksLikeArticleArray(value))) value.forEach(records::add);
                else collectArticleArrays(value, records, visited);
            });
        } else {
            node.forEach(value -> collectArticleArrays(value, records, visited));
        }
    }

    private static boolean looksLikeArticleArray(JsonNode value) {
        if (value.isEmpty()) return false;
        JsonNode first = value.get(0);
        return first.isObject() && (first.has("pubDate") || first.has("publishedAt"))
                && (first.has("title") || first.has("headline"));
    }

    private static Instant timestamp(JsonNode record) {
        String raw = text(record, "publishedAt", "pubDate", "published_at", "date", "createdAt");
        if (raw.isBlank()) return null;
        try { return Instant.parse(raw); } catch (DateTimeParseException ignored) { }
        try { return OffsetDateTime.parse(raw).toInstant(); } catch (DateTimeParseException ignored) { }
        try { return java.time.ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant(); }
        catch (DateTimeParseException ignored) { }
        for (DateTimeFormatter formatter : LOCAL_TIMESTAMPS) {
            try { return LocalDateTime.parse(raw, formatter).atZone(MARKET_ZONE).toInstant(); }
            catch (DateTimeParseException ignored) { }
        }
        if (raw.matches("\\d{10,13}")) {
            try {
                long epoch = Long.parseLong(raw);
                return raw.length() == 13 ? Instant.ofEpochMilli(epoch) : Instant.ofEpochSecond(epoch);
            } catch (NumberFormatException ignored) { }
        }
        return null;
    }

    private static String eventType(String content, String suppliedType) {
        String value = (suppliedType + " " + content).toLowerCase(Locale.ROOT);
        if (contains(value, "fraud", "embezzl", "financial exposure")) return "FRAUD_OR_FINANCIAL_EXPOSURE";
        if (contains(value, "penalty", "regulatory action", "show cause", "sebi order", "rbi action")) return "REGULATORY_ACTION";
        if (contains(value, "court", "tribunal", "legal judgment", "arbitration")) return "MATERIAL_LEGAL";
        if (contains(value, "quarterly result", "financial result", "earnings", "net profit", "revenue")) return "EARNINGS";
        if (contains(value, "guidance", "outlook")) return "GUIDANCE";
        if (contains(value, "credit rating", "rating upgrade", "rating downgrade")) return "CREDIT_RATING";
        if (contains(value, "esg rating", "environmental social governance")) return "ESG_RATING";
        if (contains(value, "order win", "wins order", "wins major order", "won an order",
                "contract award", "order cancellation")) return "ORDER";
        if (contains(value, "merger", "acquisition", "amalgamation", "takeover")) return "M_AND_A";
        if (contains(value, "ceo", "cfo", "chief executive", "chief financial", "management", "director", "retirement", "resignation", "appointment")) return "MANAGEMENT_CHANGE";
        if (contains(value, "dividend", "buyback")) return "CAPITAL_DISTRIBUTION";
        if (contains(value, "investor meeting", "analyst meeting", "earnings call", "conference call")) return "INVESTOR_COMMUNICATION";
        if (contains(value, "trading window")) return "TRADING_WINDOW";
        if (contains(value, "compliance certificate", "postal ballot", "annual general meeting", "agm")) return "ROUTINE_COMPLIANCE";
        return "OTHER";
    }

    private static int materiality(String type, String content) {
        int base = switch (type) {
            case "FRAUD_OR_FINANCIAL_EXPOSURE", "REGULATORY_ACTION" -> 100;
            case "EARNINGS", "GUIDANCE", "MATERIAL_LEGAL" -> 90;
            case "ORDER", "M_AND_A", "CREDIT_RATING" -> 80;
            case "MANAGEMENT_CHANGE", "CAPITAL_DISTRIBUTION" -> 65;
            case "ESG_RATING" -> 35;
            case "INVESTOR_COMMUNICATION" -> 25;
            case "TRADING_WINDOW", "ROUTINE_COMPLIANCE" -> 5;
            default -> 30;
        };
        String lower = content.toLowerCase(Locale.ROOT);
        if (type.equals("MANAGEMENT_CHANGE") && contains(lower, "scheduled", "on attaining", "retirement")) base = 25;
        return base;
    }

    private static int recency(long ageHours, Instant publishedAt, Instant cutoff, String eventType) {
        if (sameTradingInformationWindow(publishedAt, cutoff)) return 100;
        if (ageHours <= 24) return 90;
        if (ageHours <= 72) return 75;
        if (ageHours <= 24 * 7) return 50;
        if (ageHours <= 24 * 30) return 25;
        return Set.of("FRAUD_OR_FINANCIAL_EXPOSURE", "REGULATORY_ACTION", "MATERIAL_LEGAL").contains(eventType) ? 20 : 0;
    }

    private static boolean sameTradingInformationWindow(Instant publishedAt, Instant cutoff) {
        var published = publishedAt.atZone(MARKET_ZONE);
        var current = cutoff.atZone(MARKET_ZONE);
        var sessionStart = current.toLocalDate().atTime(9, 0).atZone(MARKET_ZONE);
        while (sessionStart.getDayOfWeek().getValue() > 5) sessionStart = sessionStart.minusDays(1);
        var previousClose = sessionStart.minusDays(1).withHour(15).withMinute(30);
        while (previousClose.getDayOfWeek().getValue() > 5) previousClose = previousClose.minusDays(1);
        return !published.isBefore(previousClose) && !published.isAfter(current);
    }

    private static int reliability(String source, String provider) {
        String value = (source + " " + provider).toLowerCase(Locale.ROOT);
        if (contains(value, "nse", "bse", "sebi", "rbi", "company filing", "exchange filing")) return 100;
        if (contains(value, "reuters", "bloomberg", "economic times", "business line", "moneycontrol")) return 85;
        return source.isBlank() ? 50 : 70;
    }

    private static int completeness(String eventType, String title, String description) {
        int score = title.isBlank() ? 0 : 35;
        if (description.length() >= 80) score += 35;
        else if (!description.isBlank()) score += 20;
        String lower = (title + " " + description).toLowerCase(Locale.ROOT);
        if (lower.matches(".*[₹$%]|.*\\b\\d+(?:[.,]\\d+)?\\b.*")) score += 20;
        if (Set.of("ESG_RATING", "CREDIT_RATING").contains(eventType)
                && !contains(lower, "upgrade", "downgrade", "affirmed", "assigned", "rating of", "rating:")) return Math.min(score, 45);
        return Math.min(100, score + 10);
    }

    private static String sentiment(String eventType, String content, int completeness) {
        String value = content.toLowerCase(Locale.ROOT);
        if (completeness < 45 || Set.of("ESG_RATING", "OTHER", "ROUTINE_COMPLIANCE", "TRADING_WINDOW").contains(eventType))
            return "UNKNOWN";
        boolean positive = contains(value, "upgrade", "increased", "growth", "grew", "beat", "order win",
                "wins order", "wins major order", "won an order", "approved", "record profit");
        boolean negative = contains(value, "downgrade", "decreased", "decline", "fell", "missed", "fraud", "penalty", "resignation", "cancelled", "loss");
        if (positive && negative) return "MIXED";
        if (negative) return "NEGATIVE";
        if (positive) return "POSITIVE";
        return "UNKNOWN";
    }

    private static List<String> facts(String description, int completeness) {
        if (description.isBlank()) return List.of("Material facts were not supplied by the provider");
        String[] sentences = description.split("(?<=[.!?])\\s+");
        var facts = new ArrayList<String>();
        for (String sentence : sentences) {
            String fact = clean(sentence, 220);
            if (!fact.isBlank()) facts.add(fact);
            if (facts.size() == 2) break;
        }
        if (completeness < 50) facts.add("Critical event details require source verification");
        return List.copyOf(facts);
    }

    private static String verification(String source, int completeness) {
        if (completeness < 50) return "INCOMPLETE";
        return reliability(source, "") == 100 ? "PRIMARY_SOURCE" : "SOURCE_REPORTED";
    }

    private static String impact(int materiality) {
        return materiality >= 85 ? "HIGH" : materiality >= 60 ? "MEDIUM" : materiality >= 30 ? "LOW" : "VERY_LOW";
    }

    private static String horizon(long ageHours) {
        return ageHours <= 72 ? "INTRADAY" : ageHours <= 24 * 30 ? "SHORT_TERM" : "LONG_TERM";
    }

    private static String confidence(String verification) {
        return switch (verification) {
            case "PRIMARY_SOURCE" -> "HIGH";
            case "SOURCE_REPORTED" -> "MEDIUM";
            default -> "LOW";
        };
    }

    private static String aggregateSentiment(ArrayNode events) {
        if (events.isEmpty()) return "UNKNOWN";
        Set<String> sentiments = new HashSet<>();
        events.forEach(event -> sentiments.add(event.path("sentiment").asText("UNKNOWN")));
        sentiments.remove("UNKNOWN");
        if (sentiments.isEmpty()) return "UNKNOWN";
        return sentiments.size() == 1 ? sentiments.iterator().next() : "MIXED";
    }

    private static boolean hasFreshMaterialCatalyst(ArrayNode events, Instant cutoff) {
        for (JsonNode event : events) {
            Instant published = Instant.parse(event.path("publishedAt").asText());
            if (Duration.between(published, cutoff).toHours() <= 72
                    && Set.of("HIGH", "MEDIUM").contains(event.path("impact").asText())) return true;
        }
        return false;
    }

    private static String normalizeTitle(String title) {
        return title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", " ")
                .replaceAll("\\b(press release|investor presentation|board meeting outcome|announcement)\\b", " ")
                .replaceAll("\\s+", " ").trim();
    }

    private static boolean sameSymbol(String actual, String expected) {
        String normalized = actual.toUpperCase(Locale.ROOT).replace("NSE:", "").replace("-EQ", "").trim();
        return normalized.equals(expected.toUpperCase(Locale.ROOT));
    }

    private static String text(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode value = node.path(name);
            if (value.isValueNode() && !value.isNull()) return value.asText("").trim();
        }
        return "";
    }

    private static String clean(String value, int maximumLength) {
        if (value == null) return "";
        String clean = COMMENTS.matcher(value).replaceAll(" ");
        clean = TAGS.matcher(clean).replaceAll(" ")
                .replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">");
        clean = SPACE.matcher(clean).replaceAll(" ").trim();
        return clean.length() <= maximumLength ? clean : clean.substring(0, maximumLength - 1).stripTrailing() + "…";
    }

    private static boolean contains(String value, String... needles) {
        for (String needle : needles) if (value.contains(needle)) return true;
        return false;
    }

    private static int rounded(double value) {
        return (int) Math.round(value);
    }

    private static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private record SourceReference(String postId, String source, Instant publishedAt) { }

    private record Event(String eventId, String deduplicationKey, Instant publishedAt, String source,
            String eventType, String summary, List<String> materialFacts, String sentiment, String impact,
            String impactHorizon, String verificationStatus, int score, boolean scoringEligible,
            boolean unresolvedMaterialRisk, List<SourceReference> references) {
        private Event merge(Event other) {
            var mergedReferences = new ArrayList<>(references);
            mergedReferences.addAll(other.references);
            Event newest = publishedAt.isAfter(other.publishedAt) ? this : other;
            return new Event(newest.eventId, deduplicationKey, newest.publishedAt, newest.source,
                    newest.eventType, newest.summary, newest.materialFacts, newest.sentiment, newest.impact,
                    newest.impactHorizon, newest.verificationStatus, Math.max(score, other.score),
                    scoringEligible || other.scoringEligible, unresolvedMaterialRisk || other.unresolvedMaterialRisk,
                    List.copyOf(mergedReferences));
        }
    }
}
