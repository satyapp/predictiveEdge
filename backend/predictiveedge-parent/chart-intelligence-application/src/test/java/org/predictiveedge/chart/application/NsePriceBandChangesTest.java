package org.predictiveedge.chart.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.predictiveedge.chart.application.NsePriceBandChanges.BandChange;
import org.predictiveedge.chart.application.NsePriceBandChanges.ChangeType;
import org.predictiveedge.chart.application.NsePriceBandChanges.DailyChanges;
import org.predictiveedge.chart.application.NsePriceBandChanges.Priority;

class NsePriceBandChangesTest {
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 14);
    /** Rows from NSE's eq_band_changes_14122026.csv, with a quoted name and the trailing blank line it ends with. */
    private static final String REPORT = """
            Sr. No,Symbol,Series,Security Name,From,To
            1,KAPSTON,BE,KAPSTON SERVICES LIMITED,10,5
            4,CKKRETAIL,ST,C K K RETAIL MART LIMITED,2,5
            9,ENNATURE,BE,ENNATURE BIO PHARMA LIMITED,20,5
            10,SECURKLOUD,EQ,SECUREKLOUD TECHNOLOGIES LIMITED,20,10
            11,ACSTECH,EQ,A C S TECHNOLOGIES LIMITED,5,10
            13,ARIES,EQ,ARIES AGRO LIMITED,5,20
            16,CYBERMEDIA,EQ,"CYBER MEDIA (INDIA) LIMITED",5,10
            19,KANORICHEM,EQ,"KANORIA CHEMICALS & INDUSTRIES LIMITED",5,20

            """;

    private DailyChanges saved;
    private final NsePriceBandChanges bands = new NsePriceBandChanges(new NsePriceBandChanges.Store() {
        @Override public void save(UUID user, DailyChanges changes) { saved = changes; }
        @Override public Optional<DailyChanges> find(UUID user, LocalDate date) { return Optional.ofNullable(saved); }
    }, Clock.fixed(Instant.parse("2026-12-13T10:00:00Z"), ZoneOffset.UTC));

    @Test
    void readsTheNseReportAndClassifiesEachChange() {
        DailyChanges report = bands.upload(UUID.randomUUID(), MONDAY, REPORT);

        assertThat(report.effectiveDate()).isEqualTo(MONDAY);
        assertThat(report.changes()).hasSize(8);
        assertThat(report.changes()).extracting(BandChange::symbol, BandChange::priority).containsExactly(
                org.assertj.core.groups.Tuple.tuple("KAPSTON", Priority.RISK_ALERT),
                org.assertj.core.groups.Tuple.tuple("CKKRETAIL", Priority.LOW),
                org.assertj.core.groups.Tuple.tuple("ENNATURE", Priority.HIGH_RISK_ALERT),
                org.assertj.core.groups.Tuple.tuple("SECURKLOUD", Priority.RISK_ALERT),
                org.assertj.core.groups.Tuple.tuple("ACSTECH", Priority.MEDIUM),
                org.assertj.core.groups.Tuple.tuple("ARIES", Priority.HIGH),
                org.assertj.core.groups.Tuple.tuple("CYBERMEDIA", Priority.MEDIUM),
                org.assertj.core.groups.Tuple.tuple("KANORICHEM", Priority.HIGH));
        BandChange aries = report.intraday("ARIES").orElseThrow();
        assertThat(aries.changeType()).isEqualTo(ChangeType.RELAXATION);
        assertThat(aries.changePercentagePoints()).isEqualByComparingTo("15");
        assertThat(report.intraday("KANORICHEM").orElseThrow().securityName())
                .isEqualTo("KANORIA CHEMICALS & INDUSTRIES LIMITED");
        // Trade-for-trade and SME series are not intraday stocks.
        assertThat(report.intraday("KAPSTON")).isEmpty();
        assertThat(report.intraday("CKKRETAIL")).isEmpty();
        assertThat(saved).isSameAs(report);
    }

    @Test
    void rejectsAnotherFileAndUnreadableBands() {
        assertThatThrownBy(() -> bands.upload(UUID.randomUUID(), MONDAY, "Symbol,Intraday Leverage\nINFY,5\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Price Band Changes CSV");
        assertThatThrownBy(() -> bands.upload(UUID.randomUUID(), MONDAY,
                "Sr. No,Symbol,Series,Security Name,From,To\n1,ABC,EQ,ABC LTD,No Band,5\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("row 2");
        assertThatThrownBy(() -> bands.upload(UUID.randomUUID(), MONDAY,
                "Sr. No,Symbol,Series,Security Name,From,To\n1,ABC,EQ,ABC LTD,5,5\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("same");
        assertThat(saved).isNull();
    }
}
