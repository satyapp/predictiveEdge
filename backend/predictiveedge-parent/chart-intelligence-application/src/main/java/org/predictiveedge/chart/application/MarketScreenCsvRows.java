package org.predictiveedge.chart.application;

import java.util.ArrayList;
import java.util.List;

final class MarketScreenCsvRows {
    private MarketScreenCsvRows() { }

    static List<List<String>> parse(String csv, String label) {
        var result = new ArrayList<List<String>>();
        var row = new ArrayList<String>();
        var field = new StringBuilder();
        boolean quoted = false;
        int beginning = csv.startsWith("\uFEFF") ? 1 : 0;
        for (int index = beginning; index < csv.length(); index++) {
            char value = csv.charAt(index);
            if (quoted) {
                if (value == '"') {
                    if (index + 1 < csv.length() && csv.charAt(index + 1) == '"') {
                        field.append('"');
                        index++;
                    } else quoted = false;
                } else field.append(value);
            } else if (value == '"') {
                if (!field.isEmpty()) throw new IllegalArgumentException(label + " contains a misplaced quote");
                quoted = true;
            } else if (value == ',') {
                row.add(field.toString());
                field.setLength(0);
            } else if (value == '\r' || value == '\n') {
                if (value == '\r' && index + 1 < csv.length() && csv.charAt(index + 1) == '\n') index++;
                row.add(field.toString());
                field.setLength(0);
                if (row.stream().anyMatch(cell -> !cell.isBlank())) result.add(List.copyOf(row));
                row.clear();
            } else field.append(value);
        }
        if (quoted) throw new IllegalArgumentException(label + " contains an unterminated quote");
        if (!field.isEmpty() || !row.isEmpty()) {
            row.add(field.toString());
            if (row.stream().anyMatch(cell -> !cell.isBlank())) result.add(List.copyOf(row));
        }
        return List.copyOf(result);
    }
}
