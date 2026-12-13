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
import org.predictiveedge.chart.application.NsePriceBandList.DailyList;

class NsePriceBandListTest {
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 14);
    /** The header and rows as NSE publishes sec_list.csv, with a stock that has no fixed band. */
    private static final String LIST = """
            Symbol,Series,Security Name,Band,Remarks
            AGASTYAEN,BE,AGASTYA ENERGY AND INFRASTRUCTURE LIMITED,2,"-"
            BLUECHIP,EQ,BLUE CHIP INDIA LIMITED,2,"GSM STAGE - I"
            ACSTECH,EQ,A C S TECHNOLOGIES LIMITED,10,"-"
            ARIES,EQ,ARIES AGRO LIMITED,20,"-"
            RELIANCE,EQ,RELIANCE INDUSTRIES LIMITED,No Band,"-"

            """;

    private DailyList saved;
    private final NsePriceBandList lists = new NsePriceBandList(new NsePriceBandList.Store() {
        @Override public void save(UUID user, DailyList list) { saved = list; }
        @Override public Optional<DailyList> find(UUID user, LocalDate date) { return Optional.ofNullable(saved); }
    }, Clock.fixed(Instant.parse("2026-12-13T10:00:00Z"), ZoneOffset.UTC));

    @Test
    void keepsEachEquityStocksBand() {
        DailyList list = lists.upload(UUID.randomUUID(), MONDAY, LIST);

        assertThat(list.bands()).containsOnlyKeys("BLUECHIP", "ACSTECH", "ARIES");
        assertThat(list.band("ARIES")).hasValueSatisfying(band -> assertThat(band).isEqualByComparingTo("20"));
        assertThat(list.band("AGASTYAEN")).isEmpty();
        assertThat(list.noBand()).containsExactly("RELIANCE");
        assertThat(list.summary().bandedStocks()).isEqualTo(3);
        assertThat(saved).isSameAs(list);
    }

    @Test
    void rejectsTheChangeReportAndUnreadableBands() {
        assertThatThrownBy(() -> lists.upload(UUID.randomUUID(), MONDAY,
                "Sr. No,Symbol,Series,Security Name,From,To\n1,ARIES,EQ,ARIES AGRO LIMITED,5,20\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sec_list");
        assertThatThrownBy(() -> lists.upload(UUID.randomUUID(), MONDAY,
                "Symbol,Series,Security Name,Band,Remarks\nABC,EQ,ABC LTD,wide,-\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("row 2");
        assertThat(saved).isNull();
    }
}
