package com.trading.executiongateway;

import com.trading.common.Money;
import com.trading.marketdata.DailyBar;
import com.trading.risk.CostModel;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * 내부 모의 브로커 (설계서 4.1 PaperBroker). 백테스트와 같은 일봉 체결 규칙으로 세션 단위 체결을 만들고,
 * 장애 시험을 위해 "접수 후 응답 유실", "연결 거부", "이벤트 중복 전달"을 주입할 수 있다.
 * client_order_id가 같으면 새 주문을 만들지 않는다 (client reference 지원 브로커 모델).
 */
public final class PaperBroker implements BrokerClient {

    public enum Fault { NONE, CONNECTION_REFUSED, ACCEPTED_RESPONSE_LOST, UNAVAILABLE }

    private static final class Order {
        final String brokerOrderId;
        final SubmitRequest req;
        String status = "ACCEPTED";
        long filled;

        Order(String id, SubmitRequest req) {
            this.brokerOrderId = id;
            this.req = req;
        }
    }

    private final CostModel costs;
    private final Map<String, Order> byClientId = new LinkedHashMap<>();
    private final List<BrokerEvent> events = new ArrayList<>();
    private final Map<String, Long> positions = new TreeMap<>();
    private BigDecimal cash;
    private long nextOrder = 1, nextSeq = 1, nextExec = 1;
    private Fault nextSubmitFault = Fault.NONE;
    private boolean unavailable;
    private boolean duplicateDelivery;
    private int submitCalls;

    public PaperBroker(BigDecimal initialCash, CostModel costs) {
        this.cash = Money.scale(initialCash);
        this.costs = costs;
    }

    @Override
    public String environment() {
        return "PAPER";
    }

    // ---- 장애 주입 ----
    public synchronized void failNextSubmit(Fault f) {
        nextSubmitFault = f;
    }

    public synchronized void setUnavailable(boolean v) {
        unavailable = v;
    }

    public synchronized void setDuplicateDelivery(boolean v) {
        duplicateDelivery = v;
    }

    public synchronized int submitCalls() {
        return submitCalls;
    }

    public synchronized long ordersAccepted() {
        return byClientId.size();
    }

    private void checkUp() throws BrokerUnavailableException {
        if (unavailable) throw new BrokerUnavailableException("paper broker unavailable (injected)");
    }

    @Override
    public synchronized BrokerAck submit(SubmitRequest r) throws BrokerUnavailableException {
        submitCalls++;
        checkUp();
        Fault f = nextSubmitFault;
        nextSubmitFault = Fault.NONE;
        if (f == Fault.CONNECTION_REFUSED) throw new BrokerUnavailableException("connection refused (injected)");
        Order existing = byClientId.get(r.clientOrderId());
        if (existing != null) return new BrokerAck(existing.brokerOrderId, r.clientOrderId(), true, null);
        if (r.quantity() <= 0) return new BrokerAck(null, r.clientOrderId(), false, "INVALID_QTY");
        if ("SELL".equals(r.side()) && positions.getOrDefault(r.symbol(), 0L) < r.quantity() + openSellQty(r.symbol())) {
            return new BrokerAck(null, r.clientOrderId(), false, "INSUFFICIENT_POSITION");
        }
        Order o = new Order("P" + (nextOrder++), r);
        byClientId.put(r.clientOrderId(), o);
        emit("ACK", o, null, 0, null, BigDecimal.ZERO, Instant.EPOCH);
        if (f == Fault.ACCEPTED_RESPONSE_LOST) throw new BrokerUnavailableException("response lost after accept (injected)");
        return new BrokerAck(o.brokerOrderId, r.clientOrderId(), true, null);
    }

    private long openSellQty(String symbol) {
        return byClientId.values().stream()
                .filter(o -> o.req.symbol().equals(symbol) && "SELL".equals(o.req.side()) && "ACCEPTED".equals(o.status))
                .mapToLong(o -> o.req.quantity() - o.filled).sum();
    }

    @Override
    public synchronized Optional<BrokerOrderStatus> findByClientOrderId(String clientOrderId) throws BrokerUnavailableException {
        checkUp();
        Order o = byClientId.get(clientOrderId);
        return o == null ? Optional.empty() : Optional.of(status(o));
    }

    private static BrokerOrderStatus status(Order o) {
        return new BrokerOrderStatus(o.brokerOrderId, o.req.clientOrderId(), o.status, o.req.quantity(), o.filled);
    }

    @Override
    public synchronized List<BrokerEvent> eventsSince(long sequence) throws BrokerUnavailableException {
        checkUp();
        List<BrokerEvent> out = new ArrayList<>();
        for (BrokerEvent e : events) if (e.sequence() > sequence) out.add(e);
        if (duplicateDelivery) out.addAll(new ArrayList<>(out));
        return out;
    }

    @Override
    public synchronized BrokerSnapshot snapshot() throws BrokerUnavailableException {
        checkUp();
        List<BrokerOrderStatus> open = byClientId.values().stream()
                .filter(o -> "ACCEPTED".equals(o.status)).map(PaperBroker::status).toList();
        Map<String, Long> pos = new TreeMap<>();
        positions.forEach((k, v) -> { if (v != 0) pos.put(k, v); });
        return new BrokerSnapshot(cash, pos, open);
    }

    /**
     * 세션 체결. bars는 해당 세션의 실제 일봉. DAY 주문은 세션 종료 시 잔량 만료.
     * 지정가 매수: 시가 ≤ 지정가면 시가, 저가가 지정가를 1틱 통과하면 지정가. stop 매도: 시가/발동가 중 불리한 값.
     */
    public synchronized void runSession(LocalDate session, Map<String, DailyBar> bars, Instant closeTime) {
        for (Order o : byClientId.values()) {
            if (!"ACCEPTED".equals(o.status) || !o.req.session().equals(session)) continue;
            DailyBar b = bars.get(o.req.symbol());
            BigDecimal px = b == null ? null : fillPrice(o.req, b);
            if (px != null) {
                long qty = o.req.quantity() - o.filled;
                if ("SELL".equals(o.req.side())) qty = Math.min(qty, positions.getOrDefault(o.req.symbol(), 0L));
                if (qty > 0) fill(o, qty, px, closeTime);
            }
            if ("ACCEPTED".equals(o.status) && "DAY".equals(o.req.timeInForce())) {
                o.status = "EXPIRED";
                emit("EXPIRED", o, null, 0, null, BigDecimal.ZERO, closeTime);
            }
        }
    }

    private BigDecimal fillPrice(SubmitRequest r, DailyBar b) {
        switch (r.orderType()) {
            case "LIMIT" -> {
                if ("BUY".equals(r.side())) {
                    if (b.open().compareTo(r.limitPrice()) <= 0) return b.open();
                    if (b.low().compareTo(r.limitPrice().subtract(Money.TICK)) <= 0) return r.limitPrice();
                } else {
                    if (b.open().compareTo(r.limitPrice()) >= 0) return b.open();
                    if (b.high().compareTo(r.limitPrice().add(Money.TICK)) >= 0) return r.limitPrice();
                }
                return null;
            }
            case "MARKET" -> {
                return "BUY".equals(r.side()) ? costs.adverseBuy(b.open()) : costs.adverseSell(b.open());
            }
            case "STOP" -> {
                if (b.open().compareTo(r.stopPrice()) <= 0) return costs.adverseSell(b.open());
                if (b.low().compareTo(r.stopPrice()) <= 0) return costs.adverseSell(r.stopPrice());
                return null;
            }
            default -> throw new IllegalArgumentException(r.orderType());
        }
    }

    private void fill(Order o, long qty, BigDecimal price, Instant at) {
        BigDecimal notional = price.multiply(BigDecimal.valueOf(qty));
        BigDecimal commission = costs.commission(notional);
        if ("BUY".equals(o.req.side())) {
            cash = cash.subtract(notional).subtract(commission);
            positions.merge(o.req.symbol(), qty, Long::sum);
        } else {
            BigDecimal fee = commission.add(costs.secFee(notional));
            cash = cash.add(notional).subtract(fee);
            commission = fee;
            positions.merge(o.req.symbol(), -qty, Long::sum);
        }
        o.filled += qty;
        if (o.filled == o.req.quantity()) o.status = "FILLED";
        emit("FILL", o, "E" + (nextExec++), qty, Money.scale(price), Money.scale(commission), at);
    }

    /** 사용자가 MTS로 직접 낸 주문을 흉내 낸다 (client_order_id 없음 → EXTERNAL). */
    public synchronized void externalFill(String symbol, String side, long qty, BigDecimal price, LocalDate session, Instant at) {
        SubmitRequest r = new SubmitRequest("EXT", "EXT-" + nextOrder, symbol, side, "MARKET", qty, null, null, "DAY", session);
        Order o = new Order("P" + (nextOrder++), r);
        fill(o, qty, price, at);
        BrokerEvent last = events.remove(events.size() - 1);
        events.add(new BrokerEvent(last.sequence(), last.eventId(), last.type(), last.brokerOrderId(), null,
                last.symbol(), last.side(), last.executionId(), last.quantity(), last.price(), last.commission(), last.at()));
    }

    private void emit(String type, Order o, String execId, long qty, BigDecimal price, BigDecimal commission, Instant at) {
        long seq = nextSeq++;
        events.add(new BrokerEvent(seq, type + "-" + seq, type, o.brokerOrderId, o.req.clientOrderId(), o.req.symbol(),
                o.req.side(), execId, qty, price, commission, at));
    }

    /** 해당 세션에 아직 살아 있는 주문의 종목 (세션 체결에 필요한 일봉 목록). */
    public synchronized java.util.Set<String> openSymbols(LocalDate session) {
        java.util.Set<String> out = new java.util.TreeSet<>();
        for (Order o : byClientId.values()) {
            if ("ACCEPTED".equals(o.status) && o.req.session().equals(session)) out.add(o.req.symbol());
        }
        return out;
    }

    public synchronized Map<String, String> orderStatuses() {
        Map<String, String> m = new HashMap<>();
        byClientId.forEach((k, v) -> m.put(k, v.status));
        return m;
    }
}
