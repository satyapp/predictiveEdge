package org.predictiveedge.chart.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Transient;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

/**
 * Shared columns of the nineteen per-category screener tables. Each category maps its own table. Rows are insert-only
 * and their key is assigned, so a row built in code reports itself as new: {@code saveAll} then persists it directly
 * (and Hibernate can batch the inserts) instead of merging, which costs one SELECT per row.
 */
@MappedSuperclass
public abstract class SearchResultStockRow implements Persistable<SearchStockKey> {
    @EmbeddedId
    private SearchStockKey key;

    @Column(name = "screen_rank", nullable = false)
    private int screenRank;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "broker_row", nullable = false)
    private String brokerRow;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Transient
    private boolean isNew = true;

    protected SearchResultStockRow() { }

    @Override
    public SearchStockKey getId() { return key; }

    @Override
    public boolean isNew() { return isNew; }

    @PostLoad
    @PostPersist
    void markStored() { isNew = false; }

    public SearchStockKey key() { return key; }
    public int screenRank() { return screenRank; }
    public String brokerRow() { return brokerRow; }
    public Instant createdAt() { return createdAt; }

    protected SearchResultStockRow(SearchStockKey key, int screenRank, String brokerRow, Instant createdAt) {
        this.key = key;
        this.screenRank = screenRank;
        this.brokerRow = brokerRow;
        this.createdAt = createdAt;
    }
}
