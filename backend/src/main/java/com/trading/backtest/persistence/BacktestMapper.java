package com.trading.backtest.persistence;

import com.trading.backtest.BacktestTrade;
import com.trading.backtest.NavPoint;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Mapper
public interface BacktestMapper {

    void upsertStrategyVersion(@Param("version") String version, @Param("strategyId") String strategyId,
                               @Param("parameters") String parametersJson, @Param("commit") String commit);

    void upsertRiskPolicy(@Param("version") String version, @Param("policy") String policyJson);

    void insertRun(@Param("runId") UUID runId, @Param("manifestId") UUID manifestId,
                   @Param("strategyVersion") String strategyVersion, @Param("policyVersion") String policyVersion,
                   @Param("calendarVersion") String calendarVersion, @Param("config") String configJson,
                   @Param("label") String label);

    int finishRun(@Param("runId") UUID runId, @Param("status") String status, @Param("eventHash") String eventHash,
                  @Param("error") String error);

    void insertMetric(@Param("runId") UUID runId, @Param("name") String name, @Param("value") BigDecimal value);

    void insertTrade(@Param("runId") UUID runId, @Param("seq") int seq, @Param("t") BacktestTrade trade);

    void insertNav(@Param("runId") UUID runId, @Param("n") NavPoint nav);

    List<Map<String, Object>> listRuns(int limit);

    Map<String, Object> findRun(UUID runId);

    List<Map<String, Object>> metrics(UUID runId);

    List<Map<String, Object>> trades(UUID runId);

    List<Map<String, Object>> nav(UUID runId);
}
