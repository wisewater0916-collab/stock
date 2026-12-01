package com.trading.execution.persistence;

import com.trading.execution.AccountService;
import com.trading.execution.PortfolioQuery;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PAPER 집행 저장소 (설계서 10장, 13장). 계좌·주문 행 잠금(FOR UPDATE)은 호출자의 트랜잭션 안에서만 의미가 있다.
 * Map 결과의 키는 PostgreSQL 컬럼명(소문자 snake_case)이고, NULL 컬럼은 키가 없다(get은 null).
 */
@Mapper
public interface ExecutionMapper {

    /** 결과 행 record는 컬럼 순서대로 생성자에 매핑된다 (MyBatis constructor auto-mapping). */
    record ReservationRow(String symbol, BigDecimal reservedCash, BigDecimal reservedRisk, LocalDate targetSession) {}

    record PlanItemRow(int itemNo, String symbol, String side, String intentRole, long quantity, BigDecimal limitPrice,
                       BigDecimal stopPrice, BigDecimal reservedCash, BigDecimal reservedRisk) {}

    // ---------------------------------------------------------------- 계좌 (10B)

    @Insert("INSERT INTO tb_account (account_id, environment, initial_cash) VALUES (#{accountId}, 'PAPER', #{cash})")
    void insertPaperAccount(@Param("accountId") String accountId, @Param("cash") BigDecimal cash);

    @Select("SELECT account_id, control_state, entry_halted, halt_reason, version FROM tb_account WHERE account_id = #{id} FOR UPDATE")
    AccountService.Account lockAccount(String id);

    @Select("SELECT account_id, control_state, entry_halted, halt_reason, version FROM tb_account WHERE account_id = #{id}")
    AccountService.Account findAccount(String id);

    @Update("UPDATE tb_account SET control_state = #{state}, version = version + 1 WHERE account_id = #{id}")
    void setControlState(@Param("id") String accountId, @Param("state") String state);

    @Update("UPDATE tb_account SET entry_halted = #{halted}, halt_reason = #{reason}, version = version + 1 WHERE account_id = #{id}")
    void setEntryHalt(@Param("id") String accountId, @Param("halted") boolean halted, @Param("reason") String reason);

    @Insert("""
            INSERT INTO tb_account_state_event (account_id, from_state, to_state, entry_halted, reason, actor)
            VALUES (#{id}, #{from}, #{to}, #{halted}, #{reason}, #{actor})""")
    void insertAccountStateEvent(@Param("id") String accountId, @Param("from") String from, @Param("to") String to,
                                 @Param("halted") boolean halted, @Param("reason") String reason, @Param("actor") String actor);

    /** 10B.3: 미전송 명령 VOID_UNSENT. 주문 → 예약 → outbox 순서로 갱신한다 (outbox 상태가 앞의 조건이므로). */
    @Update("""
            UPDATE tb_order o SET state = 'VOID_UNSENT', version = version + 1, updated_at = now()
              FROM tb_outbox x WHERE x.intent_id = o.intent_id AND o.account_id = #{id}
               AND x.status = 'PENDING' AND o.state = 'DISPATCH_READY'""")
    void voidPendingOrders(String id);

    @Update("""
            UPDATE tb_risk_reservation r SET released = TRUE, reserved_cash = 0, reserved_risk = 0, reserved_qty = 0, updated_at = now()
              FROM tb_outbox x WHERE x.intent_id = r.intent_id AND r.account_id = #{id} AND x.status = 'PENDING'""")
    void releasePendingReservations(String id);

    @Update("""
            UPDATE tb_outbox x SET status = 'VOID_UNSENT', updated_at = now()
              FROM tb_order_intent i WHERE i.intent_id = x.intent_id AND i.account_id = #{id} AND x.status = 'PENDING'""")
    void voidPendingOutbox(String id);

    // ---------------------------------------------------------------- 원장·포지션 조회

    @Select("SELECT COALESCE(SUM(amount), 0) FROM tb_cash_ledger WHERE account_id = #{id}")
    BigDecimal cash(String id);

    @Select("SELECT symbol, quantity, avg_cost, stop_price, opened_session FROM tb_position WHERE account_id = #{id} AND quantity > 0 ORDER BY symbol")
    List<PortfolioQuery.Position> openPositions(String id);

    @Select("SELECT symbol, reserved_cash, reserved_risk, target_session FROM tb_risk_reservation WHERE account_id = #{id} AND NOT released")
    List<ReservationRow> activeReservations(String id);

    @Select("SELECT COUNT(*) FROM tb_order_intent WHERE account_id = #{id} AND target_session = #{session}")
    int intentCount(@Param("id") String accountId, @Param("session") LocalDate session);

    // ---------------------------------------------------------------- 계획·승인 (10.2)

    @Select("SELECT COALESCE(MAX(revision), 0) + 1 FROM tb_order_plan_revision WHERE account_id = #{id} AND target_session = #{session}")
    int nextPlanRevision(@Param("id") String accountId, @Param("session") LocalDate session);

    @Update("""
            UPDATE tb_order_plan_revision SET status = 'INVALIDATED'
             WHERE account_id = #{id} AND target_session = #{session} AND status IN ('READY', 'APPROVED')""")
    void invalidateOpenPlans(@Param("id") String accountId, @Param("session") LocalDate session);

    @Insert("""
            INSERT INTO tb_order_plan_revision (plan_id, account_id, target_session, revision, strategy_version,
                   policy_version, decision_as_of, content_hash, content, status, expires_at)
            VALUES (#{planId}, #{accountId}, #{session}, #{revision}, #{strategyVersion}, #{policyVersion}, #{asOf},
                   #{hash}, #{content}, 'READY', #{expires})""")
    void insertPlan(@Param("planId") UUID planId, @Param("accountId") String accountId, @Param("session") LocalDate session,
                    @Param("revision") int revision, @Param("strategyVersion") String strategyVersion,
                    @Param("policyVersion") String policyVersion, @Param("asOf") Timestamp asOf, @Param("hash") String hash,
                    @Param("content") String content, @Param("expires") Timestamp expires);

    @Insert("""
            INSERT INTO tb_order_plan_item (plan_id, item_no, symbol, side, intent_role, quantity, limit_price,
                   stop_price, reserved_cash, reserved_risk, evidence)
            VALUES (#{planId}, #{itemNo}, #{symbol}, #{side}, #{role}, #{qty}, #{limit}, #{stop}, #{resCash}, #{resRisk},
                   #{evidence}::jsonb)""")
    void insertPlanItem(@Param("planId") UUID planId, @Param("itemNo") int itemNo, @Param("symbol") String symbol,
                        @Param("side") String side, @Param("role") String role, @Param("qty") long qty,
                        @Param("limit") BigDecimal limit, @Param("stop") BigDecimal stop,
                        @Param("resCash") BigDecimal resCash, @Param("resRisk") BigDecimal resRisk,
                        @Param("evidence") String evidenceJson);

    @Select("SELECT status, content_hash, expires_at FROM tb_order_plan_revision WHERE plan_id = #{id} FOR UPDATE")
    Map<String, Object> lockPlan(UUID id);

    @Select("""
            SELECT p.account_id, p.target_session, p.status, p.content_hash, p.content, p.expires_at, a.approved_hash
              FROM tb_order_plan_revision p JOIN tb_approval a ON a.plan_id = p.plan_id
             WHERE p.plan_id = #{id} FOR UPDATE OF p""")
    Map<String, Object> lockApprovedPlan(UUID id);

    @Update("UPDATE tb_order_plan_revision SET status = #{status} WHERE plan_id = #{id}")
    void setPlanStatus(@Param("id") UUID planId, @Param("status") String status);

    @Update("UPDATE tb_order_plan_revision SET status = 'REJECTED' WHERE plan_id = #{id} AND status = 'READY'")
    int rejectReadyPlan(UUID id);

    @Insert("INSERT INTO tb_approval (approval_id, plan_id, approved_hash, approver) VALUES (#{approvalId}, #{planId}, #{hash}, #{approver})")
    void insertApproval(@Param("approvalId") UUID approvalId, @Param("planId") UUID planId, @Param("hash") String hash,
                        @Param("approver") String approver);

    @Select("""
            SELECT item_no, symbol, side, intent_role, quantity, limit_price, stop_price, reserved_cash, reserved_risk
              FROM tb_order_plan_item WHERE plan_id = #{id} ORDER BY item_no""")
    List<PlanItemRow> planItems(UUID id);

    @Insert("""
            INSERT INTO tb_risk_check (plan_id, item_no, passed, reasons, inputs, policy_version)
            VALUES (#{planId}, #{itemNo}, #{passed}, #{reasons}::jsonb, #{inputs}::jsonb, #{policy})""")
    void insertRiskCheck(@Param("planId") UUID planId, @Param("itemNo") int itemNo, @Param("passed") boolean passed,
                         @Param("reasons") String reasonsJson, @Param("inputs") String inputsJson, @Param("policy") String policy);

    // ---------------------------------------------------------------- Intent·예약·Outbox (10.4)

    @Insert("""
            INSERT INTO tb_order_intent (intent_id, account_id, source_type, source_id, intent_role, generation, symbol,
                   side, order_type, quantity, limit_price, stop_price, protective_stop, target_session, client_order_id)
            VALUES (#{intentId}, #{accountId}, #{sourceType}, #{sourceId}, #{role}, 1, #{symbol}, #{side}, #{orderType},
                   #{qty}, #{limit}, #{stop}, #{protectiveStop}, #{session}, #{clientOrderId})
            ON CONFLICT DO NOTHING""")
    int insertIntent(@Param("intentId") UUID intentId, @Param("accountId") String accountId,
                     @Param("sourceType") String sourceType, @Param("sourceId") String sourceId, @Param("role") String role,
                     @Param("symbol") String symbol, @Param("side") String side, @Param("orderType") String orderType,
                     @Param("qty") long qty, @Param("limit") BigDecimal limit, @Param("stop") BigDecimal stop,
                     @Param("protectiveStop") BigDecimal protectiveStop, @Param("session") LocalDate session,
                     @Param("clientOrderId") String clientOrderId);

    @Insert("""
            INSERT INTO tb_risk_reservation (intent_id, account_id, reserved_cash, reserved_risk, reserved_qty,
                   initial_cash, initial_risk, symbol, target_session)
            VALUES (#{intentId}, #{accountId}, #{cash}, #{risk}, #{qty}, #{cash}, #{risk}, #{symbol}, #{session})""")
    void insertReservation(@Param("intentId") UUID intentId, @Param("accountId") String accountId,
                           @Param("cash") BigDecimal cash, @Param("risk") BigDecimal risk, @Param("qty") long qty,
                           @Param("symbol") String symbol, @Param("session") LocalDate session);

    @Insert("INSERT INTO tb_order (intent_id, account_id, state, requested_qty) VALUES (#{intentId}, #{accountId}, #{state}, #{qty})")
    void insertOrder(@Param("intentId") UUID intentId, @Param("accountId") String accountId, @Param("state") String state,
                     @Param("qty") long qty);

    @Insert("INSERT INTO tb_outbox (intent_id, command, status) VALUES (#{intentId}, 'SUBMIT', 'PENDING')")
    void insertOutbox(UUID intentId);

    @Select("""
            SELECT COALESCE(SUM(o.requested_qty - o.cumulative_filled), 0) FROM tb_order o
              JOIN tb_order_intent i ON i.intent_id = o.intent_id
             WHERE i.account_id = #{id} AND i.symbol = #{symbol} AND i.side = 'SELL'
               AND o.state IN ('DISPATCH_READY', 'DISPATCHING', 'UNRESOLVED', 'MANUAL_REVIEW', 'ACKNOWLEDGED',
                               'PARTIALLY_FILLED', 'CANCEL_PENDING')""")
    long openSellQuantity(@Param("id") String accountId, @Param("symbol") String symbol);

    @Update("""
            UPDATE tb_risk_reservation SET released = TRUE, reserved_cash = 0, reserved_risk = 0, reserved_qty = 0,
                   updated_at = now() WHERE intent_id = #{id}""")
    void releaseReservation(UUID intentId);

    /** 부분체결 후 남은 수량 비율만 예약을 유지한다. */
    @Update("""
            UPDATE tb_risk_reservation SET reserved_qty = #{remaining},
                   reserved_cash = initial_cash * #{remaining} / #{requested},
                   reserved_risk = initial_risk * #{remaining} / #{requested},
                   released = (#{remaining} = 0), updated_at = now()
             WHERE intent_id = #{id}""")
    void scaleReservation(@Param("id") UUID intentId, @Param("remaining") long remaining, @Param("requested") long requested);

    // ---------------------------------------------------------------- 주문 상태·Gateway (10.3, 10.4)

    @Select("SELECT state FROM tb_order WHERE intent_id = #{id} FOR UPDATE")
    String lockOrderState(UUID intentId);

    @Update("UPDATE tb_order SET broker_order_id = COALESCE(broker_order_id, #{brokerOrderId}) WHERE intent_id = #{id}")
    void setBrokerOrderIdIfMissing(@Param("id") UUID intentId, @Param("brokerOrderId") String brokerOrderId);

    @Update("""
            UPDATE tb_order SET state = #{state}, broker_order_id = COALESCE(broker_order_id, #{brokerOrderId}),
                   version = version + 1, updated_at = now() WHERE intent_id = #{id}""")
    void setOrderState(@Param("id") UUID intentId, @Param("state") String state, @Param("brokerOrderId") String brokerOrderId);

    @Update("""
            UPDATE tb_order SET state = #{state}, cumulative_filled = #{filled}, avg_fill_price = #{avg},
                   broker_order_id = COALESCE(broker_order_id, #{brokerOrderId}), version = version + 1, updated_at = now()
             WHERE intent_id = #{id}""")
    void applyFill(@Param("id") UUID intentId, @Param("state") String state, @Param("filled") long filled,
                   @Param("avg") BigDecimal avg, @Param("brokerOrderId") String brokerOrderId);

    @Select("""
            SELECT x.outbox_id, i.intent_id, i.client_order_id, i.symbol, i.side, i.order_type, i.quantity,
                   i.limit_price, i.stop_price, i.time_in_force, i.target_session, o.state
              FROM tb_outbox x JOIN tb_order_intent i ON i.intent_id = x.intent_id
              JOIN tb_order o ON o.intent_id = x.intent_id
             WHERE i.account_id = #{id} AND x.status = 'PENDING'
             ORDER BY x.outbox_id LIMIT 1 FOR UPDATE OF x SKIP LOCKED""")
    Map<String, Object> claimablePending(String accountId);

    @Update("UPDATE tb_outbox SET status = #{status}, updated_at = now() WHERE outbox_id = #{id}")
    void setOutboxStatus(@Param("id") long outboxId, @Param("status") String status);

    @Update("UPDATE tb_outbox SET status = 'DONE', updated_at = now() WHERE intent_id = #{id}")
    void completeOutbox(UUID intentId);

    @Insert("""
            INSERT INTO tb_order_attempt (attempt_id, intent_id, gateway_instance, request_hash, status)
            VALUES (#{attemptId}, #{intentId}, #{instance}, #{hash}, 'DISPATCHING')""")
    void insertAttempt(@Param("attemptId") UUID attemptId, @Param("intentId") UUID intentId,
                       @Param("instance") String instance, @Param("hash") String requestHash);

    @Update("UPDATE tb_order_attempt SET status = #{status}, response = #{response}, finished_at = now() WHERE attempt_id = #{id}")
    void finishAttempt(@Param("id") UUID attemptId, @Param("status") String status, @Param("response") String response);

    /** 계좌별 Gateway lease. 같은 holder의 갱신이나 만료된 lease 인수만 성공한다 (자동 failover 없음). */
    @Insert("""
            INSERT INTO tb_execution_lease (account_id, holder, expires_at)
            VALUES (#{id}, #{holder}, now() + make_interval(secs => #{ttlSeconds}))
            ON CONFLICT (account_id) DO UPDATE SET holder = EXCLUDED.holder, expires_at = EXCLUDED.expires_at
             WHERE tb_execution_lease.holder = EXCLUDED.holder OR tb_execution_lease.expires_at < now()""")
    int acquireLease(@Param("id") String accountId, @Param("holder") String holder, @Param("ttlSeconds") long ttlSeconds);

    @Select("""
            SELECT o.intent_id, i.client_order_id FROM tb_order o JOIN tb_order_intent i ON i.intent_id = o.intent_id
             WHERE o.account_id = #{id} AND o.state IN ('UNRESOLVED', 'DISPATCHING')""")
    List<Map<String, Object>> unresolvedOrders(String accountId);

    // ---------------------------------------------------------------- Inbox·체결·원장 (10.5)

    @Select("SELECT COALESCE(MAX((payload->>'sequence')::bigint), 0) FROM tb_broker_event WHERE account_id = #{id}")
    long lastBrokerSequence(String accountId);

    @Insert("""
            INSERT INTO tb_broker_event (account_id, broker_event_id, event_type, client_order_id, broker_order_id, payload)
            VALUES (#{id}, #{eventId}, #{type}, #{clientOrderId}, #{brokerOrderId}, #{payload}::jsonb)
            ON CONFLICT (account_id, broker_event_id) DO NOTHING""")
    int insertBrokerEvent(@Param("id") String accountId, @Param("eventId") String eventId, @Param("type") String type,
                          @Param("clientOrderId") String clientOrderId, @Param("brokerOrderId") String brokerOrderId,
                          @Param("payload") String payloadJson);

    @Select("""
            SELECT event_seq, payload::text AS payload FROM tb_broker_event
             WHERE account_id = #{id} AND NOT processed ORDER BY (payload->>'sequence')::bigint, event_seq""")
    List<Map<String, Object>> unprocessedEvents(String accountId);

    @Update("UPDATE tb_broker_event SET processed = TRUE WHERE event_seq = #{seq}")
    void markEventProcessed(long seq);

    @Select("""
            SELECT o.intent_id, o.state, o.requested_qty, o.cumulative_filled, o.avg_fill_price, i.intent_role,
                   i.protective_stop, i.target_session
              FROM tb_order o JOIN tb_order_intent i ON i.intent_id = o.intent_id
             WHERE i.account_id = #{id} AND i.client_order_id = #{clientOrderId} FOR UPDATE OF o""")
    Map<String, Object> lockOrderByClientId(@Param("id") String accountId, @Param("clientOrderId") String clientOrderId);

    @Insert("""
            INSERT INTO tb_execution (account_id, execution_id, intent_id, symbol, side, quantity, price, commission,
                   executed_at, source)
            VALUES (#{id}, #{executionId}, #{intentId}, #{symbol}, #{side}, #{qty}, #{price}, #{commission}, #{at}, #{source})
            ON CONFLICT (account_id, execution_id) DO NOTHING""")
    int insertExecution(@Param("id") String accountId, @Param("executionId") String executionId,
                        @Param("intentId") UUID intentId, @Param("symbol") String symbol, @Param("side") String side,
                        @Param("qty") long qty, @Param("price") BigDecimal price, @Param("commission") BigDecimal commission,
                        @Param("at") Timestamp at, @Param("source") String source);

    @Insert("""
            INSERT INTO tb_cash_ledger (account_id, entry_type, amount, reference, settle_date)
            VALUES (#{id}, #{type}, #{amount}, #{reference}, #{settle})""")
    void insertLedger(@Param("id") String accountId, @Param("type") String type, @Param("amount") BigDecimal amount,
                      @Param("reference") String reference, @Param("settle") LocalDate settleDate);

    @Insert("INSERT INTO tb_cash_ledger (account_id, entry_type, amount, reference) VALUES (#{id}, 'DEPOSIT', #{amount}, 'initial')")
    void insertDeposit(@Param("id") String accountId, @Param("amount") BigDecimal amount);

    @Select("SELECT quantity, avg_cost FROM tb_position WHERE account_id = #{id} AND symbol = #{symbol} FOR UPDATE")
    Map<String, Object> lockPosition(@Param("id") String accountId, @Param("symbol") String symbol);

    @Insert("""
            INSERT INTO tb_position (account_id, symbol, quantity, avg_cost, stop_price, opened_session)
            VALUES (#{id}, #{symbol}, #{qty}, #{avg}, #{stop}, #{session})""")
    void insertPosition(@Param("id") String accountId, @Param("symbol") String symbol, @Param("qty") long qty,
                        @Param("avg") BigDecimal avgCost, @Param("stop") BigDecimal stop, @Param("session") LocalDate session);

    @Update("""
            UPDATE tb_position SET quantity = #{qty}, avg_cost = #{avg}, stop_price = COALESCE(#{stop}, stop_price),
                   opened_session = CASE WHEN quantity = 0 THEN #{session} ELSE opened_session END, version = version + 1
             WHERE account_id = #{id} AND symbol = #{symbol}""")
    void increasePosition(@Param("id") String accountId, @Param("symbol") String symbol, @Param("qty") long newQty,
                          @Param("avg") BigDecimal avgCost, @Param("stop") BigDecimal stop, @Param("session") LocalDate session);

    @Update("UPDATE tb_position SET quantity = quantity - #{qty}, version = version + 1 WHERE account_id = #{id} AND symbol = #{symbol}")
    void decreasePosition(@Param("id") String accountId, @Param("symbol") String symbol, @Param("qty") long qty);

    // ---------------------------------------------------------------- 대사 (10.6)

    @Insert("""
            INSERT INTO tb_reconciliation_run (run_id, account_id, matched, differences, resolved_orders, unresolved_left)
            VALUES (#{runId}, #{id}, #{matched}, #{differences}::jsonb, #{resolved}, #{left})""")
    void insertReconciliationRun(@Param("runId") UUID runId, @Param("id") String accountId, @Param("matched") boolean matched,
                                 @Param("differences") String differencesJson, @Param("resolved") int resolved,
                                 @Param("left") int unresolvedLeft);
}
