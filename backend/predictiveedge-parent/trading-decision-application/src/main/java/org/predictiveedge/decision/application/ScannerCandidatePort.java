package org.predictiveedge.decision.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Point-in-time read boundary for the screener memberships that made one equity a discovery candidate. */
public interface ScannerCandidatePort {
    Optional<CandidateEvidence> findLatest(UUID userId, String symbol, LocalDate tradingDate, Instant cutoff);

    /** Every screener membership recorded for the symbol on the trading date, all known at or before the cutoff. */
    record CandidateEvidence(String symbol, LocalDate tradingDate, List<Membership> memberships) {
        public CandidateEvidence {
            symbol = required(symbol, "Symbol");
            Objects.requireNonNull(tradingDate, "Trading date is required");
            memberships = List.copyOf(Objects.requireNonNull(memberships, "Memberships are required"));
            if (memberships.isEmpty()) throw new IllegalArgumentException("At least one membership is required");
        }

        private static String required(String value, String name) {
            if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
            return value.trim();
        }
    }

    /** One screener result row: the search, its category, the stock's rank within it and the search time. */
    record Membership(String searchId, String category, int screenRank, Instant searchedAt) {
        public Membership {
            if (searchId == null || searchId.isBlank()) throw new IllegalArgumentException("Search id is required");
            if (category == null || category.isBlank()) throw new IllegalArgumentException("Category is required");
            if (screenRank < 1) throw new IllegalArgumentException("Screen rank must be positive");
            Objects.requireNonNull(searchedAt, "Search time is required");
        }
    }
}
