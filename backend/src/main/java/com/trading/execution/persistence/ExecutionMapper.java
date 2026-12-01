package com.trading.execution.persistence;

import com.trading.execution.AccountService;
import com.trading.execution.PortfolioQuery;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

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

    void insertPaperAccount(@Param("accountId") String accountId, @Param("cash") BigDecimal cash);

    AccountService.Account lockAccount(String id);

    AccountService.Account findAccount(String id);

    void setControlState(@Param("id") String accountId, @Param("state") String state);

    int insertHalt(@Param("id") String accountId, @Param("reason") String reason, @Param("actor") String actor);

    int deleteHalt(@Param("id") String accountId, @Param("reason") String reason);

    void refreshHaltSummary(String accountId);

    void setExitTier(@Param("id") String accountId, @Param("tier") String tier);

    List<String> accountIds();

    void insertAccountStateEvent(@Param("id") String accountId, @Param("from") String from, @Param("to") String to,
                                 @Param("halted") boolean halted, @Param("reason") String reason, @Param("actor") String actor);

    /** 10B.3: 미전송 명령 VOID_UNSENT. 주문 → 예약 → outbox 순서로 갱신한다 (outbox 상태가 앞의 조건이므로). */
    void voidPendingOrders(String id);

    void releasePendingReservations(String id);

    void voidPendingOutbox(String id);

    // ---------------------------------------------------------------- 원장·포지션 조회

    BigDecimal cash(String id);

    List<PortfolioQuery.Position> openPositions(String id);

    List<ReservationRow> activeReservations(String id);

    int intentCount(@Param("id") String accountId, @Param("session") LocalDate session);

    // ---------------------------------------------------------------- 계획·승인 (10.2)

    int nextPlanRevision(@Param("id") String accountId, @Param("session") LocalDate session);

    void invalidateOpenPlans(@Param("id") String accountId, @Param("session") LocalDate session);

    void insertPlan(@Param("planId") UUID planId, @Param("accountId") String accountId, @Param("session") LocalDate session,
                    @Param("revision") int revision, @Param("strategyVersion") String strategyVersion,
                    @Param("policyVersion") String policyVersion, @Param("asOf") Timestamp asOf, @Param("hash") String hash,
                    @Param("content") String content, @Param("expires") Timestamp expires);

    void insertPlanItem(@Param("planId") UUID planId, @Param("itemNo") int itemNo, @Param("symbol") String symbol,
                        @Param("side") String side, @Param("role") String role, @Param("qty") long qty,
                        @Param("limit") BigDecimal limit, @Param("stop") BigDecimal stop,
                        @Param("resCash") BigDecimal resCash, @Param("resRisk") BigDecimal resRisk,
                        @Param("evidence") String evidenceJson);

    Map<String, Object> lockPlan(UUID id);

    Map<String, Object> lockApprovedPlan(UUID id);

    void setPlanStatus(@Param("id") UUID planId, @Param("status") String status);

    int rejectReadyPlan(UUID id);

    void insertApproval(@Param("approvalId") UUID approvalId, @Param("planId") UUID planId, @Param("hash") String hash,
                        @Param("approver") String approver);

    /** 승인 nonce 발급 (원문이 아니라 SHA-256만 저장). */
    void insertApprovalNonce(@Param("nonceHash") String nonceHash, @Param("username") String username,
                             @Param("planId") UUID planId, @Param("contentHash") String contentHash,
                             @Param("issuedAt") java.sql.Timestamp issuedAt, @Param("expiresAt") java.sql.Timestamp expiresAt);

    /** nonce 소비: 사용자·계획·해시가 모두 맞고 미만료·미사용일 때만 1을 돌려준다. */
    int consumeApprovalNonce(@Param("nonceHash") String nonceHash, @Param("username") String username,
                             @Param("planId") UUID planId, @Param("contentHash") String contentHash,
                             @Param("now") java.sql.Timestamp now);

    List<PlanItemRow> planItems(UUID id);

    void insertRiskCheck(@Param("planId") UUID planId, @Param("itemNo") int itemNo, @Param("passed") boolean passed,
                         @Param("reasons") String reasonsJson, @Param("inputs") String inputsJson, @Param("policy") String policy);

    // ---------------------------------------------------------------- Intent·예약·Outbox (10.4)

    int insertIntent(@Param("intentId") UUID intentId, @Param("accountId") String accountId,
                     @Param("sourceType") String sourceType, @Param("sourceId") String sourceId, @Param("role") String role,
                     @Param("symbol") String symbol, @Param("side") String side, @Param("orderType") String orderType,
                     @Param("qty") long qty, @Param("limit") BigDecimal limit, @Param("stop") BigDecimal stop,
                     @Param("protectiveStop") BigDecimal protectiveStop, @Param("session") LocalDate session,
                     @Param("clientOrderId") String clientOrderId);

    void insertReservation(@Param("intentId") UUID intentId, @Param("accountId") String accountId,
                           @Param("cash") BigDecimal cash, @Param("risk") BigDecimal risk, @Param("qty") long qty,
                           @Param("symbol") String symbol, @Param("session") LocalDate session);

    void insertOrder(@Param("intentId") UUID intentId, @Param("accountId") String accountId, @Param("state") String state,
                     @Param("qty") long qty);

    void insertOutbox(UUID intentId);

    long openSellQuantity(@Param("id") String accountId, @Param("symbol") String symbol);

    void releaseReservation(UUID intentId);

    /** 부분체결 후 남은 수량 비율만 예약을 유지한다. */
    void scaleReservation(@Param("id") UUID intentId, @Param("remaining") long remaining, @Param("requested") long requested);

    // ---------------------------------------------------------------- 주문 상태·Gateway (10.3, 10.4)

    String lockOrderState(UUID intentId);

    void setBrokerOrderIdIfMissing(@Param("id") UUID intentId, @Param("brokerOrderId") String brokerOrderId);

    void setOrderState(@Param("id") UUID intentId, @Param("state") String state, @Param("brokerOrderId") String brokerOrderId);

    void applyFill(@Param("id") UUID intentId, @Param("state") String state, @Param("filled") long filled,
                   @Param("avg") BigDecimal avg, @Param("brokerOrderId") String brokerOrderId);

    Map<String, Object> claimablePending(String accountId);

    void setOutboxStatus(@Param("id") long outboxId, @Param("status") String status);

    void completeOutbox(UUID intentId);

    void insertAttempt(@Param("attemptId") UUID attemptId, @Param("intentId") UUID intentId,
                       @Param("instance") String instance, @Param("hash") String requestHash);

    void finishAttempt(@Param("id") UUID attemptId, @Param("status") String status, @Param("response") String response);

    /** 계좌별 Gateway lease. 같은 holder의 갱신이나 만료된 lease 인수만 성공한다 (자동 failover 없음). */
    int acquireLease(@Param("id") String accountId, @Param("holder") String holder, @Param("ttlSeconds") long ttlSeconds);

    List<Map<String, Object>> unresolvedOrders(String accountId);

    // ---------------------------------------------------------------- Inbox·체결·원장 (10.5)

    long lastBrokerSequence(String accountId);

    int insertBrokerEvent(@Param("id") String accountId, @Param("eventId") String eventId, @Param("type") String type,
                          @Param("clientOrderId") String clientOrderId, @Param("brokerOrderId") String brokerOrderId,
                          @Param("payload") String payloadJson);

    List<Map<String, Object>> unprocessedEvents(String accountId);

    void markEventProcessed(long seq);

    Map<String, Object> lockOrderByClientId(@Param("id") String accountId, @Param("clientOrderId") String clientOrderId);

    int insertExecution(@Param("id") String accountId, @Param("executionId") String executionId,
                        @Param("intentId") UUID intentId, @Param("symbol") String symbol, @Param("side") String side,
                        @Param("qty") long qty, @Param("price") BigDecimal price, @Param("commission") BigDecimal commission,
                        @Param("at") Timestamp at, @Param("source") String source);

    void insertLedger(@Param("id") String accountId, @Param("type") String type, @Param("amount") BigDecimal amount,
                      @Param("reference") String reference, @Param("settle") LocalDate settleDate);

    void insertDeposit(@Param("id") String accountId, @Param("amount") BigDecimal amount);

    Map<String, Object> lockPosition(@Param("id") String accountId, @Param("symbol") String symbol);

    void insertPosition(@Param("id") String accountId, @Param("symbol") String symbol, @Param("qty") long qty,
                        @Param("avg") BigDecimal avgCost, @Param("stop") BigDecimal stop, @Param("session") LocalDate session);

    void increasePosition(@Param("id") String accountId, @Param("symbol") String symbol, @Param("qty") long newQty,
                          @Param("avg") BigDecimal avgCost, @Param("stop") BigDecimal stop, @Param("session") LocalDate session);

    void decreasePosition(@Param("id") String accountId, @Param("symbol") String symbol, @Param("qty") long qty);

    // ---------------------------------------------------------------- 대사 (10.6)

    void insertReconciliationRun(@Param("runId") UUID runId, @Param("id") String accountId, @Param("matched") boolean matched,
                                 @Param("differences") String differencesJson, @Param("resolved") int resolved,
                                 @Param("left") int unresolvedLeft);

    // ---------------------------------------------------------------- 보호 주문 (9.7, 9.8)

    boolean intentExists(@Param("id") String accountId, @Param("sourceType") String sourceType,
                         @Param("sourceId") String sourceId);

    long priorSessionOpenSells(@Param("id") String accountId, @Param("symbol") String symbol,
                               @Param("session") LocalDate session);

    long sessionSellCoverage(@Param("id") String accountId, @Param("symbol") String symbol,
                             @Param("session") LocalDate session);

    void raisePositionStop(@Param("id") String accountId, @Param("symbol") String symbol, @Param("stop") BigDecimal stop);

    void markExitRequested(@Param("id") String accountId, @Param("symbol") String symbol,
                           @Param("session") LocalDate session, @Param("stop") BigDecimal stop);

    // ---------------------------------------------------------------- NAV (9.2)

    int insertNav(@Param("id") String accountId, @Param("session") LocalDate session, @Param("cash") BigDecimal cash,
                  @Param("holdings") BigDecimal holdings, @Param("nav") BigDecimal nav, @Param("unpriced") String unpriced);

    List<NavRow> navHistory(@Param("id") String accountId, @Param("through") LocalDate through);

    record NavRow(LocalDate sessionDate, BigDecimal nav) {}

    // ---------------------------------------------------------------- 계획 조회

    UUID approvedPlanFor(@Param("id") String accountId, @Param("session") LocalDate session);

    // ---------------------------------------------------------------- 화면·API 조회

    List<Map<String, Object>> recentPlans(@Param("id") String accountId, @Param("limit") int limit);

    List<Map<String, Object>> planItemRows(UUID planId);

    List<Map<String, Object>> haltRows(String accountId);

    List<Map<String, Object>> recentNav(@Param("id") String accountId, @Param("limit") int limit);

    List<Map<String, Object>> recentOrders(@Param("id") String accountId, @Param("limit") int limit);
}
