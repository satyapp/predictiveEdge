package org.predictiveedge.nse.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class NiftyIndicesNifty500UniverseTest {
    @Test
    void keepsOnlyTheEqSeries() {
        assertThat(NiftyIndicesNifty500Universe.parse("""
                Company Name,Industry,Symbol,Series,ISIN Code
                "Mahindra & Mahindra Ltd.",Automobile,M&M,EQ,INE101A01026
                "Example, Inc.",Services,TRADE2TRADE,BE,INE000000001
                """)).containsExactly("M&M");
    }
}
