package com.trading.marketdata.feed.eodhd;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EodhdClientTest {

    final List<URI> requested = new ArrayList<>();

    EodhdClient client(String body) {
        return new EodhdClient("https://example.test/api/", "SECRET-TOKEN", uri -> {
            requested.add(uri);
            return body.getBytes(StandardCharsets.UTF_8);
        }, new ObjectMapper());
    }

    @Test
    void bulkEodParsesRowsAndMapsSymbols() {
        EodhdClient c = client("""
                [{"code":"BRK-B","exchange_short_name":"US","date":"2024-06-10","open":410.5,"high":412,"low":409.1,
                  "close":411.2,"adjusted_close":411.2,"volume":3000000},
                 {"code":"SPY","exchange_short_name":"US","date":"2024-06-10","open":"533.18","high":"535.99",
                  "low":"532.57","close":"535.66","adjusted_close":"530.1","volume":"35686100"}]""");
        EodhdClient.Fetched<EodhdClient.EodRow> f = c.bulkEod(LocalDate.of(2024, 6, 10), Set.of("SPY", "BRK.B"));
        assertThat(f.records()).extracting(EodhdClient.EodRow::symbol).containsExactly("BRK.B", "SPY");
        assertThat(f.records().get(1).close()).isEqualByComparingTo("535.66");
        assertThat(f.records().get(1).volume()).isEqualTo(35_686_100L);
        URI uri = requested.get(0);
        assertThat(uri.getPath()).isEqualTo("/api/eod-bulk-last-day/US");
        assertThat(uri.getQuery()).contains("date=2024-06-10", "symbols=BRK-B.US,SPY.US", "fmt=json");
        // 토큰은 요청 기록에 남지 않는다
        assertThat(f.requestRef()).doesNotContain("SECRET").contains("date=2024-06-10");
    }

    @Test
    void splitRatioIsNewOverOld() {
        assertThat(EodhdClient.parseSplit("10.000000/1.000000")).isEqualByComparingTo("10");
        assertThat(EodhdClient.parseSplit("1.000000/8.000000")).isEqualByComparingTo("0.125");
        assertThatThrownBy(() -> EodhdClient.parseSplit("abc")).isInstanceOf(IllegalArgumentException.class);
        EodhdClient c = client("[{\"date\":\"2024-06-10\",\"split\":\"10.000000/1.000000\"}]");
        assertThat(c.splits("NVDA").records()).singleElement()
                .satisfies(s -> {
                    assertThat(s.symbol()).isEqualTo("NVDA");
                    assertThat(s.ratio()).isEqualByComparingTo("10");
                });
    }

    @Test
    void dividendPrefersUnadjustedAmount() {
        EodhdClient c = client("""
                [{"date":"2024-06-11","value":0.01,"unadjustedValue":0.1,"currency":"USD"},
                 {"date":"2024-03-05","value":0.004,"currency":"USD"}]""");
        List<EodhdClient.DividendRow> rows = c.dividends("NVDA", LocalDate.of(2024, 1, 1)).records();
        assertThat(rows.get(0).amount()).isEqualByComparingTo(new BigDecimal("0.1"));
        assertThat(rows.get(1).amount()).isEqualByComparingTo(new BigDecimal("0.004"));
    }

    @Test
    void nonArrayResponseIsAnError() {
        EodhdClient c = client("{\"error\":\"bad\"}");
        assertThatThrownBy(() -> c.eod("AAPL", LocalDate.of(2024, 1, 1), LocalDate.of(2024, 2, 1)))
                .isInstanceOf(EodhdClient.EodhdException.class);
    }

    @Test
    void redactsToken() {
        assertThat(EodhdClient.redact(URI.create("https://x/api/eod/A.US?fmt=json&api_token=abc&x=1")))
                .isEqualTo("https://x/api/eod/A.US?fmt=json&api_token=***&x=1");
    }

    @Test
    void symbolMapping() {
        assertThat(EodhdSymbols.toEodhd("brk.b")).isEqualTo("BRK-B.US");
        assertThat(EodhdSymbols.fromEodhdCode("BF-B")).isEqualTo("BF.B");
        assertThat(EodhdSymbols.fromEodhdCode("AAPL.US")).isEqualTo("AAPL");
    }
}
