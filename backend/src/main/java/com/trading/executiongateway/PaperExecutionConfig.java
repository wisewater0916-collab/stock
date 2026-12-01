package com.trading.executiongateway;

import com.trading.common.TradingClock;
import com.trading.execution.AccountService;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.persistence.MarketDataMapper;
import com.trading.execution.persistence.ExecutionMapper;
import com.trading.risk.CostModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

/**
 * PAPER 프로필 배선. PAPER 프로세스에는 실전 endpoint·키가 존재하지 않는다 (설계서 3.1).
 * LIVE 어댑터는 이 저장소의 별도 배포 절차(20장)를 거쳐서만 추가한다.
 */
@Configuration
@ConditionalOnProperty(name = "trading.mode", havingValue = "PAPER")
public class PaperExecutionConfig {

    @Bean
    public PaperBroker paperBroker(@Value("${trading.ops.initial-cash-usd:7142.857143}") BigDecimal initialCash) {
        return new PaperBroker(initialCash, CostModel.defaults());
    }

    @Bean
    public ExecutionGateway executionGateway(ExecutionMapper db, TransactionTemplate tx, AccountService accounts, PaperBroker broker) {
        return new ExecutionGateway(db, tx, accounts, broker, "paper-gw-" + UUID.randomUUID().toString().substring(0, 8),
                Duration.ofMinutes(5));
    }

    @Bean
    public PaperSessionRunner paperSessionRunner(PaperBroker broker, MarketDataMapper marketData, TradingCalendar calendar,
                                                 TradingClock clock, @Value("${trading.ops.provider:csv}") String provider) {
        return new PaperSessionRunner(broker, marketData, calendar, clock, provider);
    }
}
