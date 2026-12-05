package org.predictiveedge.decision.domain;

import java.math.BigDecimal;
import java.util.Objects;

/** Trader-supplied trade shape to be assessed against safety facts. It is not an order request. */
public record ShadowTradeProposal(RecommendationAction direction, int quantity, BigDecimal stopLossPrice) {
    public ShadowTradeProposal {
        Objects.requireNonNull(direction, "Proposal direction is required");
        if (!direction.isDirectional()) throw new IllegalArgumentException("Proposal direction must be BUY or SELL");
        if (quantity <= 0) throw new IllegalArgumentException("Proposal quantity must be positive");
        Objects.requireNonNull(stopLossPrice, "Proposal stop-loss price is required");
        if (stopLossPrice.signum() <= 0) throw new IllegalArgumentException("Proposal stop-loss price must be positive");
    }
}
