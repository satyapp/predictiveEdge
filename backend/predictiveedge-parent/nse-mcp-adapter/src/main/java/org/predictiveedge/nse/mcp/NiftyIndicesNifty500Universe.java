package org.predictiveedge.nse.mcp;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.predictiveedge.chart.application.Nifty500Universe;

/** Downloads the official Nifty 500 constituent file and keeps it for 12 hours. */
final class NiftyIndicesNifty500Universe implements Nifty500Universe {
    private static final URI CONSTITUENTS = URI.create(
            "https://www.niftyindices.com/IndexConstituent/ind_nifty500list.csv");
    private static final Duration TIME_TO_LIVE = Duration.ofHours(12);
    private final HttpClient http;
    private final Clock clock;
    private Set<String> cached = Set.of();
    private Instant fetchedAt = Instant.EPOCH;

    NiftyIndicesNifty500Universe(HttpClient http, Clock clock) {
        this.http = Objects.requireNonNull(http);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public synchronized Set<String> equitySymbols() {
        Instant now = clock.instant();
        if (!cached.isEmpty() && fetchedAt.plus(TIME_TO_LIVE).isAfter(now)) return cached;
        try {
            HttpRequest request = HttpRequest.newBuilder(CONSTITUENTS)
                    .timeout(Duration.ofSeconds(30))
                    .header("Accept", "text/csv,*/*")
                    .header("User-Agent", "Mozilla/5.0 (compatible; PredictiveEdge/0.1; research-only)")
                    .header("Referer", "https://www.niftyindices.com/")
                    .GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2)
                throw new IllegalStateException("Official Nifty 500 constituent download returned HTTP "
                        + response.statusCode());
            Set<String> parsed = parse(response.body());
            if (parsed.size() < 450)
                throw new IllegalStateException("Official Nifty 500 constituent file is incomplete");
            cached = parsed;
            fetchedAt = now;
            return parsed;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Nifty 500 constituent download was interrupted", interrupted);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Nifty 500 constituent download failed", failure);
        }
    }

    static Set<String> parse(String csv) {
        String[] lines = csv.replace("\r", "").split("\n");
        List<String> header = fields(lines[0]).stream()
                .map(name -> name.replace("﻿", "").trim().toUpperCase(Locale.ROOT)).toList();
        int symbolColumn = header.indexOf("SYMBOL");
        int seriesColumn = header.indexOf("SERIES");
        if (symbolColumn < 0 || seriesColumn < 0)
            throw new IllegalStateException("Official constituent file has no Symbol or Series column");
        var symbols = new HashSet<String>();
        for (int line = 1; line < lines.length; line++) {
            List<String> row = fields(lines[line]);
            if (row.size() != header.size() || !"EQ".equalsIgnoreCase(row.get(seriesColumn).trim())) continue;
            String symbol = row.get(symbolColumn).trim().toUpperCase(Locale.ROOT);
            if (!symbol.isEmpty()) symbols.add(symbol);
        }
        return Set.copyOf(symbols);
    }

    private static List<String> fields(String line) {
        var result = new ArrayList<String>();
        var field = new StringBuilder();
        boolean quoted = false;
        for (int index = 0; index < line.length(); index++) {
            char value = line.charAt(index);
            if (value == '"') {
                if (quoted && index + 1 < line.length() && line.charAt(index + 1) == '"') {
                    field.append('"'); index++;
                } else quoted = !quoted;
            } else if (value == ',' && !quoted) {
                result.add(field.toString()); field.setLength(0);
            } else field.append(value);
        }
        result.add(field.toString());
        return result;
    }
}
