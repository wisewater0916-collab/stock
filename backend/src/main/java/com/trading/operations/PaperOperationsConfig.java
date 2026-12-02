package com.trading.operations;

import com.trading.common.TradingClock;
import com.trading.execution.AccountService;
import com.trading.execution.NavService;
import com.trading.execution.PlanService;
import com.trading.execution.PortfolioQuery;
import com.trading.execution.ProtectionService;
import com.trading.execution.ReconciliationService;
import com.trading.executiongateway.ExecutionGateway;
import com.trading.executiongateway.PaperSessionRunner;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.feed.SessionDataFeed;
import com.trading.marketdata.persistence.ManifestService;
import com.trading.strategy.str001.Str001Parameters;
import com.trading.strategy.str001.Str001TrendPullback;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.SimpleScheduleBuilder;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.quartz.QuartzJobBean;

import java.math.BigDecimal;
import java.time.Duration;

/**
 * PAPER 일일 운영 배선. 스케줄러는 Quartz JDBC JobStore (설계서 4장: 재시작 후 누락 확인·중복 실행 방지).
 * driver는 5분마다 깨어나 캘린더를 보고 할 일을 정한다. 놓친 실행은 몰아서 하지 않는다 (misfire: 다음 주기).
 */
@Configuration
@ConditionalOnProperty(name = "trading.mode", havingValue = "PAPER")
@EnableConfigurationProperties(OpsProperties.class)
public class PaperOperationsConfig {

    private static final Logger log = LoggerFactory.getLogger(PaperOperationsConfig.class);

    @Bean
    public DailyOperationsService dailyOperationsService(OpsProperties props, TradingClock clock, TradingCalendar calendar,
                                                         JobRunService jobs, AccountService accounts,
                                                         PortfolioQuery portfolio, PlanService plans,
                                                         ProtectionService protection, NavService nav,
                                                         ReconciliationService recon, ManifestService manifests,
                                                         ExecutionGateway gateway,
                                                         ObjectProvider<PaperSessionRunner> paperSession,
                                                         ObjectProvider<SessionDataFeed> dataFeed,
                                                         @Value("${trading.data.assumed-availability-lag:PT2H}") Duration lag,
                                                         @Value("${trading.fx.usd-krw-constant:1400}") BigDecimal fx) {
        return new DailyOperationsService(props, clock, calendar, jobs, accounts, portfolio, plans, protection, nav, recon,
                manifests, gateway, paperSession.getIfAvailable(), lag, "CONSTANT:" + fx.toPlainString(),
                new Str001TrendPullback(Str001Parameters.defaults()), feedFor(props, dataFeed.getIfAvailable()));
    }

    /** 수집기가 있어도 운영 제공처(DATA_PROVIDER)와 이름이 다르면 쓰지 않는다 (다른 제공처 데이터를 섞지 않는다). */
    private static SessionDataFeed feedFor(OpsProperties props, SessionDataFeed feed) {
        if (feed == null) return null;
        if (!feed.provider().equals(props.provider())) {
            log.warn("data feed '{}' is configured but DATA_PROVIDER is '{}': automatic ingestion is OFF", feed.provider(),
                    props.provider());
            return null;
        }
        if (!feed.autoSyncEnabled()) {
            log.warn("data feed '{}' is configured but automatic ingestion is OFF (EODHD_AUTO_SYNC=false); "
                    + "manual sync/backfill APIs still work", feed.provider());
            return null;
        }
        log.info("automatic daily bar ingestion ON (provider {})", feed.provider());
        return feed;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void bootstrap(ApplicationReadyEvent e) {
        e.getApplicationContext().getBean(DailyOperationsService.class).ensureAccount();
    }

    @Bean
    @ConditionalOnProperty(name = "trading.ops.scheduler-enabled", havingValue = "true")
    public JobDetail dailyDriverJob() {
        return JobBuilder.newJob(DailyDriverJob.class).withIdentity("daily-driver").storeDurably().build();
    }

    @Bean
    @ConditionalOnProperty(name = "trading.ops.scheduler-enabled", havingValue = "true")
    public Trigger dailyDriverTrigger(JobDetail dailyDriverJob) {
        return TriggerBuilder.newTrigger().forJob(dailyDriverJob).withIdentity("daily-driver-trigger")
                .withSchedule(SimpleScheduleBuilder.repeatMinutelyForever(5)
                        .withMisfireHandlingInstructionNextWithRemainingCount())
                .build();
    }

    /** 한 번에 하나만 돈다 (Quartz가 DB 잠금으로 보장). */
    @DisallowConcurrentExecution
    public static class DailyDriverJob extends QuartzJobBean {
        private DailyOperationsService ops;

        @Autowired
        public void setOps(DailyOperationsService ops) {
            this.ops = ops;
        }

        @Override
        protected void executeInternal(JobExecutionContext context) {
            try {
                ops.tick();
            } catch (RuntimeException e) {
                log.error("SEV-2 daily driver tick failed", e);
            }
        }
    }
}
