package org.predictiveedge.chart.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import org.predictiveedge.chart.application.FiaReviewEvidence;
import org.predictiveedge.identity.application.IdentityService.AuthenticatedIdentity;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/chart-intelligence/v1/level-one-fia-reviews")
public class LevelOneFiaReviewController {
    private static final List<String> SECTIONS = List.of("Scorecard", "Snapshot", "Technicals", "Financials",
            "Valuation", "Strengths & Weaknesses", "News & Catalysts", "Key Divergence", "Bottom Line");
    private final AnalysisRunRecorder history;
    private final ObjectMapper json;

    public LevelOneFiaReviewController(AnalysisRunRecorder history, ObjectMapper json) {
        this.history = history;
        this.json = json;
    }

    @GetMapping
    public ResponseEntity<FiaReviewEvidence.Review> latest(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam @NotBlank @Size(max = 64) String category,
            @RequestParam @NotBlank @Size(max = 48) String symbol) {
        return history.latestLevelOneFia(identity.user().id(), date, category.strip(), normalizedSymbol(symbol))
                .map(evidence -> ResponseEntity.ok(evidence.review())).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping
    public FiaReviewEvidence.Review save(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @Valid @RequestBody Request request) {
        var review = normalize(request);
        history.record(identity.user().id(), request.category().strip(), "LEVEL_ONE_FIA", "FYERS FIA",
                request.response(), request.date(), 1, "USER_PASTED_FIA", review);
        return review;
    }

    FiaReviewEvidence.Review normalize(Request request) {
        String response = request.response().strip();
        if (response.startsWith("```") && response.endsWith("```") && response.indexOf('\n') >= 0) {
            response = response.substring(response.indexOf('\n') + 1, response.length() - 3).strip();
        }
        JsonNode input;
        try {
            input = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(response);
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("Paste the JSON object from FYERS FIA. Ask FIA to format the response as JSON if needed.");
        }
        if (!"STOCK_RESEARCH".equals(input.path("reviewType").asText())) {
            throw new IllegalArgumentException("The FIA response must have reviewType STOCK_RESEARCH.");
        }
        String symbol = normalizedSymbol(request.symbol());
        if (symbol.isEmpty() || !symbol.equals(normalizedSymbol(input.path("symbol").asText()))
                || !request.date().toString().equals(input.path("analysisDate").asText())) {
            throw new IllegalArgumentException("The FIA response symbol and analysis date must match the selected stock.");
        }
        var sections = new LinkedHashMap<String, FiaReviewEvidence.Section>();
        for (String name : SECTIONS) {
            JsonNode value = input.path("sections").path(name);
            if (value.isMissingNode() || value.isNull()) {
                sections.put(name, new FiaReviewEvidence.Section("", List.of(), List.of("Section not supplied by FIA.")));
                continue;
            }
            if (!value.path("text").isTextual()) throw new IllegalArgumentException(name + " must contain a text field.");
            sections.put(name, new FiaReviewEvidence.Section(value.path("text").asText().strip(),
                    strings(value.path("sourceSections"), name), strings(value.path("limitations"), name)));
        }
        if (sections.values().stream().allMatch(section -> section.text().isBlank())) {
            throw new IllegalArgumentException("The FIA response must include text in at least one of the nine supported sections.");
        }
        var review = new FiaReviewEvidence.Review("STOCK_RESEARCH", symbol, request.date().toString(), sections);
        try {
            if (json.writeValueAsBytes(review).length > 6000)
                throw new IllegalArgumentException("The FIA review is too long. Ask FIA for more concise sections and paste again.");
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("The FIA review could not be prepared.", failure);
        }
        return review;
    }

    static String normalizedSymbol(String value) {
        String symbol = value.strip().toUpperCase(Locale.ROOT);
        if (symbol.startsWith("NSE:") && symbol.endsWith("-EQ")) symbol = symbol.substring(4, symbol.length() - 3);
        return symbol.matches("[A-Z0-9][A-Z0-9&._-]{0,39}") ? symbol : "";
    }

    private static List<String> strings(JsonNode value, String section) {
        if (value.isMissingNode()) return List.of();
        if (!value.isArray()) throw new IllegalArgumentException(section + " sourceSections and limitations must be arrays of strings.");
        var entries = new ArrayList<String>();
        for (JsonNode entry : value) {
            if (!entry.isTextual()) throw new IllegalArgumentException(section + " sourceSections and limitations must be arrays of strings.");
            if (!entry.asText().isBlank()) entries.add(entry.asText().strip());
        }
        return List.copyOf(entries);
    }

    public record Request(@NotNull LocalDate date, @NotBlank @Size(max = 64) String category,
            @NotBlank @Size(max = 48) String symbol, @NotBlank @Size(max = 24000) String response) { }
}
