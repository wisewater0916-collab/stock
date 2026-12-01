package com.trading.executiongateway;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 브로커 경계 (설계서 15장). 이 인터페이스를 호출할 수 있는 것은 {@link ExecutionGateway}뿐이다 (ArchUnit 강제).
 * 결과가 불명확한 호출은 예외를 던지고, 호출자는 UNRESOLVED로 기록한다.
 */
public interface BrokerClient {

    String environment();

    BrokerAck submit(SubmitRequest request) throws BrokerUnavailableException;

    /** client reference로 주문 조회. 지원하지 않는 브로커는 대체 조회 경로를 쓴다 (10B.4). */
    Optional<BrokerOrderStatus> findByClientOrderId(String clientOrderId) throws BrokerUnavailableException;

    /** seq 이후의 이벤트 (체결 통보·상태 변경). 같은 이벤트가 중복 전달될 수 있다. */
    List<BrokerEvent> eventsSince(long sequence) throws BrokerUnavailableException;

    BrokerSnapshot snapshot() throws BrokerUnavailableException;

    record SubmitRequest(String accountId, String clientOrderId, String symbol, String side, String orderType,
                         long quantity, BigDecimal limitPrice, BigDecimal stopPrice, String timeInForce,
                         java.time.LocalDate session) {}

    record BrokerAck(String brokerOrderId, String clientOrderId, boolean accepted, String rejectReason) {}

    record BrokerOrderStatus(String brokerOrderId, String clientOrderId, String status, long quantity, long filled) {}

    record BrokerEvent(long sequence, String eventId, String type, String brokerOrderId, String clientOrderId,
                       String symbol, String side, String executionId, long quantity, BigDecimal price,
                       BigDecimal commission, java.time.Instant at) {}

    record BrokerSnapshot(BigDecimal cash, Map<String, Long> positions, List<BrokerOrderStatus> openOrders) {}

    class BrokerUnavailableException extends Exception {
        public BrokerUnavailableException(String message) {
            super(message);
        }
    }
}
