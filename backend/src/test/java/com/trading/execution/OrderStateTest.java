package com.trading.execution;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderStateTest {

    @Test
    void terminalStatesNeverRegress() {
        for (OrderState s : OrderState.values()) {
            if (!s.isTerminal()) continue;
            for (OrderState t : OrderState.values()) assertThat(s.canMoveTo(t)).as("%s -> %s", s, t).isFalse();
        }
    }

    @Test
    void unresolvedCannotBeResentOrVoided() {
        assertThat(OrderState.UNRESOLVED.canMoveTo(OrderState.DISPATCHING)).isFalse();
        assertThat(OrderState.UNRESOLVED.canMoveTo(OrderState.VOID_UNSENT)).isFalse();
        assertThat(OrderState.UNRESOLVED.canMoveTo(OrderState.NOT_FOUND_CONFIRMED)).isFalse(); // 수동 판정(MANUAL_REVIEW) 경유
        assertThat(OrderState.MANUAL_REVIEW.canMoveTo(OrderState.NOT_FOUND_CONFIRMED)).isTrue();
    }

    @Test
    void illegalTransitionThrows() {
        assertThatThrownBy(() -> OrderState.FILLED.requireTransition(OrderState.ACKNOWLEDGED))
                .isInstanceOf(IllegalStateException.class);
        assertThat(OrderState.DISPATCH_READY.requireTransition(OrderState.DISPATCHING)).isEqualTo(OrderState.DISPATCHING);
    }
}
