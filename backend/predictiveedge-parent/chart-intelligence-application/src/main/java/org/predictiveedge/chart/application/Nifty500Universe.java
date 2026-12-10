package org.predictiveedge.chart.application;

import java.util.Set;

/** The NSE EQ-series constituents of the Nifty 500 index. */
@FunctionalInterface
public interface Nifty500Universe {
    Set<String> equitySymbols();
}
