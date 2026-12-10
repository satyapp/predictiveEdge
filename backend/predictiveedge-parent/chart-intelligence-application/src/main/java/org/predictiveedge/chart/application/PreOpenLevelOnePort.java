package org.predictiveedge.chart.application;

import java.util.List;

/** Level 1 agent: selects and ranks pre-open movers. */
public interface PreOpenLevelOnePort {
    String model();

    /** Asks for exactly {@code gainerCount} gainers and {@code loserCount} losers. The caller validates the answer. */
    List<PreOpenScalp.Selection> select(List<PreOpenScalp.Mover> gainers, int gainerCount,
            List<PreOpenScalp.Mover> losers, int loserCount);
}
