package org.predictiveedge.chart.application;

import java.time.LocalDate;

/** Level 2 agent: plans a 9:15 to 10:00 AM scalp for one stock per request. */
public interface PreOpenLevelTwoPort {
    String model();

    /** The caller validates the returned prices. */
    PreOpenScalp.PlanDraft plan(LocalDate tradingDate, PreOpenScalp.StockContext stock);
}
