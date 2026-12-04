package org.predictiveedge.decision.infrastructure;

import java.time.Clock;
import java.util.Objects;
import org.predictiveedge.decision.application.ShadowEvidenceBatchService;
import org.predictiveedge.decision.domain.ShadowEvidenceBatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Captures one causal shadow evidence batch per interval. It never calls an AI provider. */
public final class ShadowEvidenceBatchScheduler {
    private static final Logger log = LoggerFactory.getLogger(ShadowEvidenceBatchScheduler.class);

    private final ShadowEvidenceBatchService captures;
    private final Clock clock;

    public ShadowEvidenceBatchScheduler(ShadowEvidenceBatchService captures, Clock clock) {
        this.captures = Objects.requireNonNull(captures, "Shadow evidence batch service is required");
        this.clock = Objects.requireNonNull(clock, "Clock is required");
    }

    @Scheduled(
            initialDelayString = "${predictiveedge.shadow-decision.evidence-capture.initial-delay:PT30S}",
            fixedDelayString = "${predictiveedge.shadow-decision.evidence-capture.interval:PT5M}")
    public void captureBatch() {
        try {
            ShadowEvidenceBatch batch = captures.capture(clock.instant());
            log.info("Captured shadow evidence batch {}", batch.batchId());
        } catch (RuntimeException exception) {
            log.warn("Shadow evidence batch capture failed: {}", exception.getMessage());
        }
    }
}
