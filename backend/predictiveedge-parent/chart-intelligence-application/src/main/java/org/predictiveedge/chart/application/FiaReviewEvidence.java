package org.predictiveedge.chart.application;

import java.time.Instant;

/** User-pasted FYERS research and the selected stock metadata. */
public record FiaReviewEvidence(Review review, Instant savedAt) {
    public record Review(String reviewType, String symbol, String analysisDate, String fiaResponse) { }
}
