package com.trading.common;

import com.trading.marketdata.NyseCalendar;
import com.trading.marketdata.TradingCalendar;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class CoreConfig {

    @Bean
    public TradingClock tradingClock() {
        return TradingClock.system();
    }

    @Bean
    public TradingCalendar tradingCalendar() {
        return new NyseCalendar();
    }
}
