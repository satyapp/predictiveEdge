package org.predictiveedge.chart.application;

import java.time.LocalDate;
import java.util.List;

/** Level 2 agent: plans a 9:15 to 9:45 AM scalp for each supplied stock. */
public interface PreOpenLevelTwoPort {
    String model();

    /** The caller validates the returned symbols and prices. */
    List<PreOpenScalp.PlanDraft> plan(LocalDate tradingDate, List<PreOpenScalp.StockContext> stocks);
}
