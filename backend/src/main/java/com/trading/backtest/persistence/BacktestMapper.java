package com.trading.backtest.persistence;

import com.trading.backtest.BacktestTrade;
import com.trading.backtest.NavPoint;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Mapper
public interface BacktestMapper {

    @Insert("""
            INSERT INTO tb_strategy_version (strategy_version, strategy_id, parameters, code_commit)
            VALUES (#{version}, #{strategyId}, #{parameters}::jsonb, #{commit}) ON CONFLICT DO NOTHING""")
    void upsertStrategyVersion(@Param("version") String version, @Param("strategyId") String strategyId,
                               @Param("parameters") String parametersJson, @Param("commit") String commit);

    @Insert("""
            INSERT INTO tb_risk_policy_version (policy_version, policy) VALUES (#{version}, #{policy}::jsonb)
            ON CONFLICT DO NOTHING""")
    void upsertRiskPolicy(@Param("version") String version, @Param("policy") String policyJson);

    @Insert("""
            INSERT INTO tb_backtest_run (run_id, manifest_id, strategy_version, risk_policy_version, calendar_version,
                   config, label, status)
            VALUES (#{runId}, #{manifestId}, #{strategyVersion}, #{policyVersion}, #{calendarVersion}, #{config}::jsonb,
                   #{label}, 'RUNNING')""")
    void insertRun(@Param("runId") UUID runId, @Param("manifestId") UUID manifestId,
                   @Param("strategyVersion") String strategyVersion, @Param("policyVersion") String policyVersion,
                   @Param("calendarVersion") String calendarVersion, @Param("config") String configJson,
                   @Param("label") String label);

    @Update("""
            UPDATE tb_backtest_run SET status = #{status}, event_hash = #{eventHash}, error = #{error}, finished_at = now()
             WHERE run_id = #{runId} AND status = 'RUNNING'""")
    int finishRun(@Param("runId") UUID runId, @Param("status") String status, @Param("eventHash") String eventHash,
                  @Param("error") String error);

    @Insert("INSERT INTO tb_backtest_metric (run_id, name, value) VALUES (#{runId}, #{name}, #{value})")
    void insertMetric(@Param("runId") UUID runId, @Param("name") String name, @Param("value") BigDecimal value);

    @Insert("""
            INSERT INTO tb_backtest_trade (run_id, seq, symbol, entry_date, entry_price, quantity, exit_date, exit_price,
                   exit_reason, holding_sessions, net_pnl, costs, signal_to_exit_sessions, ambiguous_sequence)
            VALUES (#{runId}, #{seq}, #{t.symbol}, #{t.entryDate}, #{t.entryPrice}, #{t.quantity}, #{t.exitDate},
                   #{t.exitPrice}, #{t.exitReason}, #{t.holdingSessions}, #{t.netPnl}, #{t.costs},
                   #{t.signalToExitSessions}, #{t.ambiguousSequence})""")
    void insertTrade(@Param("runId") UUID runId, @Param("seq") int seq, @Param("t") BacktestTrade trade);

    @Insert("""
            INSERT INTO tb_backtest_nav (run_id, trade_date, nav_usd, nav_krw, exposure, benchmark_usd)
            VALUES (#{runId}, #{n.date}, #{n.navUsd}, #{n.navKrw}, #{n.exposure}, #{n.benchmarkUsd})""")
    void insertNav(@Param("runId") UUID runId, @Param("n") NavPoint nav);

    @Select("""
            SELECT run_id, manifest_id, strategy_version, risk_policy_version, label, status, event_hash,
                   started_at, finished_at, error
              FROM tb_backtest_run ORDER BY started_at DESC LIMIT #{limit}""")
    List<Map<String, Object>> listRuns(int limit);

    @Select("""
            SELECT run_id, manifest_id, strategy_version, risk_policy_version, calendar_version, config::text AS config,
                   label, status, event_hash, started_at, finished_at, error
              FROM tb_backtest_run WHERE run_id = #{runId}""")
    Map<String, Object> findRun(UUID runId);

    @Select("SELECT name, value FROM tb_backtest_metric WHERE run_id = #{runId} ORDER BY name")
    List<Map<String, Object>> metrics(UUID runId);

    @Select("SELECT * FROM tb_backtest_trade WHERE run_id = #{runId} ORDER BY seq")
    List<Map<String, Object>> trades(UUID runId);

    @Select("SELECT trade_date, nav_usd, nav_krw, exposure, benchmark_usd FROM tb_backtest_nav WHERE run_id = #{runId} ORDER BY trade_date")
    List<Map<String, Object>> nav(UUID runId);
}
