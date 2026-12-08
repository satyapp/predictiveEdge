package org.predictiveedge.chart.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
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
    private final AnalysisRunRecorder history;

    public LevelOneFiaReviewController(AnalysisRunRecorder history) {
        this.history = history;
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
        var review = new FiaReviewEvidence.Review("STOCK_RESEARCH", requiredSymbol(request.symbol()),
                request.date().toString(), request.response());
        history.record(identity.user().id(), request.category().strip(), "LEVEL_ONE_FIA", "FYERS FIA",
                request.response(), request.date(), 1, "USER_PASTED_FIA", review);
        return review;
    }

    private static String requiredSymbol(String value) {
        String symbol = normalizedSymbol(value);
        if (symbol.isEmpty()) throw new IllegalArgumentException("Select a valid stock symbol before saving the FIA review.");
        return symbol;
    }

    static String normalizedSymbol(String value) {
        String symbol = value.strip().toUpperCase(Locale.ROOT);
        if (symbol.startsWith("NSE:") && symbol.endsWith("-EQ")) symbol = symbol.substring(4, symbol.length() - 3);
        return symbol.matches("[A-Z0-9][A-Z0-9&._-]{0,39}") ? symbol : "";
    }

    public record Request(@NotNull LocalDate date, @NotBlank @Size(max = 64) String category,
            @NotBlank @Size(max = 48) String symbol, @NotBlank @Size(max = 24000) String response) { }
}
