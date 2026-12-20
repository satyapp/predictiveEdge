package org.predictiveedge.chart.infrastructure.persistence;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

interface SearchResultPreOpenRepository extends JpaRepository<SearchResultPreOpen, SearchStockKey> {
    List<SearchResultPreOpen> findByKeySearchId(UUID searchId);
}
