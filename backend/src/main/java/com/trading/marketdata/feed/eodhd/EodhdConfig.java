package com.trading.marketdata.feed.eodhd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.common.TradingClock;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.persistence.MarketDataImportService;
import com.trading.marketdata.persistence.MarketDataMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** EODHD 수집기 배선. EODHD_API_KEY가 있을 때만 켠다 (없으면 CSV 수동 적재만 가능). */
@Configuration
@EnableConfigurationProperties(EodhdProperties.class)
@ConditionalOnExpression("'${trading.data.eodhd.api-key:}' != ''")
public class EodhdConfig {

    @Bean
    public EodhdClient eodhdClient(EodhdProperties props, ObjectMapper json) {
        return new EodhdClient(props.baseUrl(), props.apiKey(), EodhdClient.httpTransport(props.requestTimeout()), json);
    }

    @Bean
    public EodhdFeedService eodhdFeedService(EodhdClient client, MarketDataImportService importer,
                                             MarketDataMapper mapper, TradingCalendar calendar, TradingClock clock,
                                             EodhdProperties props) {
        return new EodhdFeedService(client, importer, mapper, calendar, clock, props);
    }

    @Bean(destroyMethod = "close")
    public EodhdBackfillRunner eodhdBackfillRunner(EodhdFeedService feed, MarketDataMapper mapper,
                                                   TradingCalendar calendar, TradingClock clock, EodhdProperties props) {
        return new EodhdBackfillRunner(feed, mapper, calendar, clock, props);
    }
}
