package com.trading.execution;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.executiongateway.BrokerClient.BrokerEvent;
import com.trading.marketdata.TradingCalendar;
import com.trading.execution.persistence.ExecutionMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Broker Inbox (설계서 10.5). 모든 브로커 이벤트를 먼저 저장(고유 event id로 중복 제거)한 뒤 순서대로 반영한다.
 * 체결은 execution_id 단위로 한 번만 원장·포지션에 들어간다. 매칭되지 않는 체결은 EXTERNAL로 기록하고 신규 진입을 막는다.
 */
@Service
public class InboxService {

    public record ApplyResult(int stored, int duplicates, int fillsApplied, int external) {}

    private final ExecutionMapper db;
    private final AccountService accounts;
    private final TradingCalendar calendar;
    private final ObjectMapper json;

    public InboxService(ExecutionMapper db, AccountService accounts, TradingCalendar calendar, ObjectMapper json) {
        this.db = db;
        this.accounts = accounts;
        this.calendar = calendar;
        this.json = json;
    }

    public long lastSequence(String accountId) {
        return db.lastBrokerSequence(accountId);
    }

    @Transactional
    public ApplyResult ingest(String accountId, List<BrokerEvent> events) {
        accounts.lock(accountId);
        int stored = 0, dup = 0;
        for (BrokerEvent e : events) {
            int n = db.insertBrokerEvent(accountId, e.eventId(), e.type(), e.clientOrderId(), e.brokerOrderId(), write(e));
            if (n == 1) stored++; else dup++;
        }
        int fills = 0, external = 0;
        List<Map<String, Object>> pending = db.unprocessedEvents(accountId);
        for (Map<String, Object> row : pending) {
            BrokerEvent e = read((String) row.get("payload"));
            int[] r = apply(accountId, e);
            fills += r[0];
            external += r[1];
            db.markEventProcessed(((Number) row.get("event_seq")).longValue());
        }
        return new ApplyResult(stored, dup, fills, external);
    }

    /** @return {적용된 체결 수, EXTERNAL 체결 수} */
    private int[] apply(String accountId, BrokerEvent e) {
        Map<String, Object> order = e.clientOrderId() == null ? null : db.lockOrderByClientId(accountId, e.clientOrderId());

        if (order == null) {
            if (!"FILL".equals(e.type())) return new int[]{0, 0};
            boolean inserted = insertExecution(accountId, e, null, "EXTERNAL");
            if (inserted) {
                bookFill(accountId, e, null, null);
                accounts.haltEntries(accountId, "EXTERNAL_ORDER", "inbox");
            }
            return new int[]{inserted ? 1 : 0, inserted ? 1 : 0};
        }

        UUID intentId = (UUID) order.get("intent_id");
        OrderState state = OrderState.valueOf((String) order.get("state"));
        switch (e.type()) {
            case "ACK" -> {
                if (state == OrderState.DISPATCHING || state == OrderState.UNRESOLVED || state == OrderState.MANUAL_REVIEW) {
                    setState(intentId, state, OrderState.ACKNOWLEDGED, e.brokerOrderId());
                }
                return new int[]{0, 0};
            }
            case "FILL" -> {
                if (!insertExecution(accountId, e, intentId, "APP")) return new int[]{0, 0};
                long requested = ((Number) order.get("requested_qty")).longValue();
                long before = ((Number) order.get("cumulative_filled")).longValue();
                long after = before + e.quantity();
                BigDecimal prevAvg = order.get("avg_fill_price") == null ? BigDecimal.ZERO : (BigDecimal) order.get("avg_fill_price");
                BigDecimal avg = prevAvg.multiply(BigDecimal.valueOf(before)).add(e.price().multiply(BigDecimal.valueOf(e.quantity())))
                        .divide(BigDecimal.valueOf(after), 6, RoundingMode.HALF_UP);
                if (state == OrderState.DISPATCHING) state = setState(intentId, state, OrderState.ACKNOWLEDGED, e.brokerOrderId());
                OrderState next = after == requested ? OrderState.FILLED : OrderState.PARTIALLY_FILLED;
                if (state.isTerminal()) next = state; // 종료 후 늦게 확인된 고유 체결: 상태는 유지하고 수량만 반영
                else if (state != next || next == OrderState.PARTIALLY_FILLED) state.requireTransition(next);
                db.applyFill(intentId, next.name(), after, avg, e.brokerOrderId());
                bookFill(accountId, e, (BigDecimal) order.get("protective_stop"),
                        ((java.sql.Date) order.get("target_session")).toLocalDate());
                // 예약: 남은 수량 비율만 유지
                db.scaleReservation(intentId, requested - after, requested);
                return new int[]{1, 0};
            }
            case "EXPIRED", "CANCELED" -> {
                long filled = ((Number) order.get("cumulative_filled")).longValue();
                OrderState term = "EXPIRED".equals(e.type())
                        ? (filled > 0 ? OrderState.PARTIALLY_FILLED_EXPIRED : OrderState.EXPIRED)
                        : (filled > 0 ? OrderState.PARTIALLY_FILLED_CANCELED : OrderState.CANCELED);
                if (state == OrderState.DISPATCHING) state = setState(intentId, state, OrderState.ACKNOWLEDGED, e.brokerOrderId());
                if (!state.isTerminal()) setState(intentId, state, term, e.brokerOrderId());
                db.releaseReservation(intentId);
                return new int[]{0, 0};
            }
            default -> {
                return new int[]{0, 0};
            }
        }
    }

    private OrderState setState(UUID intentId, OrderState from, OrderState to, String brokerOrderId) {
        from.requireTransition(to);
        db.setOrderState(intentId, to.name(), brokerOrderId);
        return to;
    }

    private boolean insertExecution(String accountId, BrokerEvent e, UUID intentId, String source) {
        return db.insertExecution(accountId, e.executionId(), intentId, e.symbol(), e.side(), e.quantity(), e.price(),
                e.commission(), java.sql.Timestamp.from(e.at()), source) == 1;
    }

    /** 원장·포지션 반영 (execution 1건당 정확히 한 번 호출된다). */
    private void bookFill(String accountId, BrokerEvent e, BigDecimal protectiveStop, LocalDate session) {
        BigDecimal notional = e.price().multiply(BigDecimal.valueOf(e.quantity()));
        LocalDate tradeDate = e.at().atZone(TradingCalendar.NEW_YORK).toLocalDate();
        LocalDate settle = calendar.isTradingDay(tradeDate) ? calendar.nextTradingDay(tradeDate) : tradeDate;
        boolean buy = "BUY".equals(e.side());
        db.insertLedger(accountId, buy ? "BUY" : "SELL", buy ? notional.negate() : notional, e.executionId(), settle);
        db.insertLedger(accountId, buy ? "COMMISSION" : "FEE", e.commission().negate(), e.executionId(), settle);
        Map<String, Object> pos = db.lockPosition(accountId, e.symbol());
        long qty = pos == null ? 0 : ((Number) pos.get("quantity")).longValue();
        if (buy) {
            BigDecimal cost = pos == null ? BigDecimal.ZERO : (BigDecimal) pos.get("avg_cost");
            long newQty = qty + e.quantity();
            BigDecimal avg = cost.multiply(BigDecimal.valueOf(qty)).add(notional).divide(BigDecimal.valueOf(newQty), 6, RoundingMode.HALF_UP);
            if (pos == null) {
                db.insertPosition(accountId, e.symbol(), newQty, avg, protectiveStop, session != null ? session : tradeDate);
            } else {
                db.increasePosition(accountId, e.symbol(), newQty, avg, protectiveStop, session != null ? session : tradeDate);
            }
        } else {
            // 매도는 보유 이내여야 한다 (DB CHECK quantity >= 0). 위반이면 트랜잭션 실패 → 대사·수동 판정
            if (pos == null) throw new IllegalStateException("sell fill without position: " + e);
            db.decreasePosition(accountId, e.symbol(), e.quantity());
        }
    }

    private String write(BrokerEvent e) {
        try {
            return json.writeValueAsString(e);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private BrokerEvent read(String s) {
        try {
            return json.readValue(s, BrokerEvent.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
