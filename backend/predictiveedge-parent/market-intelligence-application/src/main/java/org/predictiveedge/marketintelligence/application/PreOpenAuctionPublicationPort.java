package org.predictiveedge.marketintelligence.application;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@FunctionalInterface
public interface PreOpenAuctionPublicationPort {
    PreOpenAuctionSnapshot publish(
            UUID userId, String brokerAccountId, PreOpenAuctionObservation observation, Instant receivedAt);

    /**
     * Publishes many observations received together, in the given order. Adapters that can write in bulk override
     * this so a whole pre-open file is stored in one transaction instead of one per row.
     */
    default List<PreOpenAuctionSnapshot> publishAll(
            UUID userId, String brokerAccountId, List<PreOpenAuctionObservation> observations, Instant receivedAt) {
        Objects.requireNonNull(observations, "Observations are required");
        return observations.stream().map(value -> publish(userId, brokerAccountId, value, receivedAt)).toList();
    }
}
