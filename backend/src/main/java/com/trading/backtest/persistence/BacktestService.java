package com.trading.backtest.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.backtest.BacktestConfig;
import com.trading.backtest.BacktestEngine;
import com.trading.backtest.BacktestResult;
import com.trading.marketdata.FxRates;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.persistence.ManifestService;
import com.trading.risk.CostModel;
import com.trading.strategy.EntryFilter;
import com.trading.strategy.str001.Str001Parameters;
import com.trading.strategy.str001.Str001TrendPullback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * manifest를 재현해 STR001 백테스트를 실행하고 결과를 저장한다.
 * 결과 저장은 run 단위 트랜잭션이며, 실패하면 run을 FAILED로 남긴다.
 */
@Service
public class BacktestService {

    public record RunRequest(UUID manifestId, LocalDate start, LocalDate end, BacktestConfig.ExitTier exitTier,
                             BacktestConfig.FillModel fillModel, BigDecimal costMultiplier, String label) {}

    public record RunSummary(UUID runId, String status, String eventHash, Map<String, BigDecimal> metrics) {}

    private final ManifestService manifests;
    private final BacktestMapper mapper;
    private final TradingCalendar calendar;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final BigDecimal fxUsdKrw;
    private final String codeCommit;

    public BacktestService(ManifestService manifests, BacktestMapper mapper, TradingCalendar calendar, ObjectMapper json,
                           TransactionTemplate tx,
                           @Value("${trading.fx.usd-krw-constant:1400}") BigDecimal fxUsdKrw,
                           @Value("${trading.code-commit:dev}") String codeCommit) {
        this.manifests = manifests;
        this.mapper = mapper;
        this.calendar = calendar;
        this.json = json;
        this.tx = tx;
        this.fxUsdKrw = fxUsdKrw;
        this.codeCommit = codeCommit;
    }

    public String fxSource() {
        return "CONSTANT:" + fxUsdKrw.toPlainString();
    }

    public RunSummary run(RunRequest req) {
        ManifestService.LoadedManifest m = manifests.load(req.manifestId());
        BacktestConfig cfg = BacktestConfig.defaults(req.start(), req.end());
        if (req.exitTier() != null) cfg = cfg.withExitTier(req.exitTier());
        if (req.fillModel() != null) cfg = cfg.withFillModel(req.fillModel());
        if (req.costMultiplier() != null) cfg = cfg.withCosts(CostModel.defaults().stressed(req.costMultiplier()));
        Str001Parameters params = Str001Parameters.defaults();
        Str001TrendPullback strategy = new Str001TrendPullback(params);
        UUID runId = UUID.randomUUID();
        BacktestConfig finalCfg = cfg;
        tx.executeWithoutResult(s -> {
            mapper.upsertStrategyVersion(strategy.version(), strategy.id(), write(params), codeCommit);
            mapper.upsertRiskPolicy(finalCfg.riskPolicy().version(), write(finalCfg.riskPolicy()));
            mapper.insertRun(runId, req.manifestId(), strategy.version(), finalCfg.riskPolicy().version(),
                    calendar.version(), write(finalCfg), req.label());
        });
        try {
            BacktestResult r = new BacktestEngine(m.dataset(), calendar, FxRates.constant(fxUsdKrw))
                    .run(strategy, List.<EntryFilter>of(), cfg);
            tx.executeWithoutResult(s -> {
                r.metrics().forEach((k, v) -> mapper.insertMetric(runId, k, v));
                for (int i = 0; i < r.trades().size(); i++) mapper.insertTrade(runId, i + 1, r.trades().get(i));
                r.nav().forEach(n -> mapper.insertNav(runId, n));
                mapper.finishRun(runId, "SUCCEEDED", r.eventHash(), null);
            });
            return new RunSummary(runId, "SUCCEEDED", r.eventHash(), r.metrics());
        } catch (RuntimeException e) {
            tx.executeWithoutResult(s -> mapper.finishRun(runId, "FAILED", null, e.toString()));
            throw e;
        }
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
