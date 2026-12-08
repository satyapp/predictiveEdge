package org.predictiveedge.chart.application;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** User-pasted FYERS research with only the supported sections retained. */
public record FiaReviewEvidence(Review review, Instant savedAt) {
    public record Review(String reviewType, String symbol, String analysisDate, Map<String, Section> sections) { }
    public record Section(String text, List<String> sourceSections, List<String> limitations) { }
}
