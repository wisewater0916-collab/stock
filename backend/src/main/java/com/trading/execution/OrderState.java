package com.trading.execution;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 주문 aggregate 상태와 허용 전이 (설계서 10.3). 종료 상태에서 과거 상태로 회귀하지 않는다.
 * 종료 후 새로 확인된 고유 체결은 상태와 별개로 한 번 반영한다 (10.5).
 */
public enum OrderState {
    INTENT_COMMITTED, DISPATCH_READY, DISPATCHING, UNRESOLVED, MANUAL_REVIEW, ACKNOWLEDGED, PARTIALLY_FILLED,
    CANCEL_PENDING, FILLED, CANCELED, EXPIRED, REJECTED_BROKER, PARTIALLY_FILLED_CANCELED, PARTIALLY_FILLED_EXPIRED,
    NOT_FOUND_CONFIRMED, VOID_UNSENT;

    private static final Map<OrderState, Set<OrderState>> NEXT = Map.ofEntries(
            Map.entry(INTENT_COMMITTED, EnumSet.of(DISPATCH_READY)),
            Map.entry(DISPATCH_READY, EnumSet.of(DISPATCHING, VOID_UNSENT)),
            Map.entry(DISPATCHING, EnumSet.of(ACKNOWLEDGED, REJECTED_BROKER, UNRESOLVED)),
            Map.entry(UNRESOLVED, EnumSet.of(ACKNOWLEDGED, PARTIALLY_FILLED, FILLED, CANCELED, EXPIRED, REJECTED_BROKER,
                    PARTIALLY_FILLED_CANCELED, PARTIALLY_FILLED_EXPIRED, MANUAL_REVIEW)),
            Map.entry(MANUAL_REVIEW, EnumSet.of(ACKNOWLEDGED, PARTIALLY_FILLED, FILLED, CANCELED, EXPIRED,
                    PARTIALLY_FILLED_CANCELED, PARTIALLY_FILLED_EXPIRED, NOT_FOUND_CONFIRMED)),
            Map.entry(ACKNOWLEDGED, EnumSet.of(PARTIALLY_FILLED, FILLED, CANCEL_PENDING, CANCELED, EXPIRED)),
            Map.entry(PARTIALLY_FILLED, EnumSet.of(PARTIALLY_FILLED, FILLED, CANCEL_PENDING, PARTIALLY_FILLED_CANCELED,
                    PARTIALLY_FILLED_EXPIRED)),
            Map.entry(CANCEL_PENDING, EnumSet.of(PARTIALLY_FILLED, FILLED, CANCELED, PARTIALLY_FILLED_CANCELED, UNRESOLVED)),
            Map.entry(FILLED, EnumSet.noneOf(OrderState.class)),
            Map.entry(CANCELED, EnumSet.noneOf(OrderState.class)),
            Map.entry(EXPIRED, EnumSet.noneOf(OrderState.class)),
            Map.entry(REJECTED_BROKER, EnumSet.noneOf(OrderState.class)),
            Map.entry(PARTIALLY_FILLED_CANCELED, EnumSet.noneOf(OrderState.class)),
            Map.entry(PARTIALLY_FILLED_EXPIRED, EnumSet.noneOf(OrderState.class)),
            Map.entry(NOT_FOUND_CONFIRMED, EnumSet.noneOf(OrderState.class)),
            Map.entry(VOID_UNSENT, EnumSet.noneOf(OrderState.class)));

    public boolean canMoveTo(OrderState next) {
        return NEXT.get(this).contains(next);
    }

    public boolean isTerminal() {
        return NEXT.get(this).isEmpty();
    }

    /** 브로커 측에서 아직 체결될 수 있는 상태 (예약 유지 대상). */
    public boolean mayStillFill() {
        return this == DISPATCHING || this == UNRESOLVED || this == MANUAL_REVIEW || this == ACKNOWLEDGED
                || this == PARTIALLY_FILLED || this == CANCEL_PENDING;
    }

    public OrderState requireTransition(OrderState next) {
        if (!canMoveTo(next)) throw new IllegalStateException("illegal order transition " + this + " -> " + next);
        return next;
    }
}
