package com.trading.execution;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.common.Hashing;
import com.trading.common.TradingClock;
import com.trading.marketdata.MarketView;
import com.trading.risk.PortfolioSnapshot;
import com.trading.risk.RiskDecision;
import com.trading.risk.RiskEngine;
import com.trading.strategy.EntryCandidate;
import com.trading.strategy.EntryFilter;
import com.trading.strategy.ExitDecision;
import com.trading.strategy.HeldPosition;
import com.trading.strategy.TradingStrategy;
import com.trading.marketdata.TradingCalendar;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 다음 세션 주문 계획 → 승인 → 예약 (설계서 3장, 10.2, 10.4).
 * 계획은 canonical JSON 해시로 봉인되고, 승인은 해시가 일치할 때만 유효하다.
 * 예약 단계는 계좌 잠금 아래에서 리스크를 다시 계산하며, 승인 수량보다 커지거나 작아지면 그 항목을 실행하지 않는다.
 */
@Service
public class PlanService {

    public record PlanItem(int itemNo, String symbol, String side, String intentRole, long quantity, BigDecimal limitPrice,
                           BigDecimal stopPrice, BigDecimal reservedCash, BigDecimal reservedRisk, Map<String, String> evidence) {}

    public record Plan(UUID planId, String accountId, LocalDate targetSession, int revision, String strategyVersion,
                       String policyVersion, Instant decisionAsOf, String contentHash, List<PlanItem> items, Instant expiresAt) {}

    public record ReserveResult(List<UUID> intents, List<String> skipped) {}

    private final JdbcClient db;
    private final AccountService accounts;
    private final PortfolioQuery portfolio;
    private final TradingCalendar calendar;
    private final TradingClock clock;
    private final ObjectMapper json;

    public PlanService(JdbcClient db, AccountService accounts, PortfolioQuery portfolio, TradingCalendar calendar,
                       TradingClock clock, ObjectMapper json) {
        this.db = db;
        this.accounts = accounts;
        this.portfolio = portfolio;
        this.calendar = calendar;
        this.clock = clock;
        this.json = json;
    }

    @Transactional
    public Plan createPlan(String accountId, LocalDate targetSession, TradingStrategy strategy, List<EntryFilter> filters,
                           MarketView view, RiskEngine risk) {
        AccountService.Account acct = accounts.lock(accountId);
        List<PlanItem> items = new ArrayList<>();
        int no = 1;

        // 청산: 보유 포지션 (E1 근사: 다음 세션 시가 매도)
        List<PortfolioQuery.Position> positions = portfolio.positions(accountId);
        List<HeldPosition> held = new ArrayList<>();
        for (PortfolioQuery.Position p : positions) {
            int sessions = p.openedSession() == null ? 0 : countSessions(p.openedSession(), view);
            held.add(new HeldPosition(p.symbol(), p.quantity(), p.openedSession(), p.avgCost(), p.stopPrice(), sessions));
        }
        for (ExitDecision x : strategy.evaluateExits(view, held)) {
            PortfolioQuery.Position p = positions.stream().filter(q -> q.symbol().equals(x.symbol())).findFirst().orElseThrow();
            items.add(new PlanItem(no++, p.symbol(), "SELL", "STRATEGY_EXIT", p.quantity(), null, null,
                    BigDecimal.ZERO, BigDecimal.ZERO, new LinkedHashMap<>(x.evidence())));
        }

        // 진입
        String block = acct.entryHalted() ? acct.haltReason()
                : acct.controlState() != AccountService.ControlState.APP_CONTROL ? acct.controlState().name() : null;
        PortfolioSnapshot snap = portfolio.snapshot(accountId, targetSession, view, risk, block);
        Set<String> occupied = new HashSet<>(snap.occupiedSymbols());
        BigDecimal freeCash = snap.freeCash(), gross = snap.grossExposure(), openRisk = snap.openRisk(),
                newRisk = snap.dailyNewRisk();
        int count = snap.positionCount(), orders = snap.dailyOrderCount() + items.size();
        for (EntryCandidate c : strategy.findEntries(view)) {
            Optional<String> veto = filters.stream().map(f -> f.reject(c.symbol(), view.asOf()).map(r -> f.name() + ":" + r))
                    .flatMap(Optional::stream).findFirst();
            if (veto.isPresent()) continue;
            PortfolioSnapshot s = new PortfolioSnapshot(snap.equity(), freeCash, gross, openRisk, count, newRisk, orders,
                    Set.copyOf(occupied), snap.riskMultiplier(), block);
            RiskDecision d = risk.evaluateEntry(c, s);
            if (!d.approved()) continue;
            Map<String, String> ev = new LinkedHashMap<>(c.evidence());
            ev.put("limitRange", c.limitLow().toPlainString() + "~" + c.limitHigh().toPlainString());
            ev.put("bindingConstraint", String.valueOf(d.bindingConstraint()));
            items.add(new PlanItem(no++, c.symbol(), "BUY", "ENTRY", d.quantity(), c.limitHigh(), c.stopPrice(),
                    d.reservedCash(), d.reservedRisk(), ev));
            freeCash = freeCash.subtract(d.reservedCash());
            gross = gross.add(d.reservedCash());
            openRisk = openRisk.add(d.reservedRisk());
            newRisk = newRisk.add(d.reservedRisk());
            count++;
            orders++;
            occupied.add(c.symbol());
        }

        int revision = db.sql("SELECT COALESCE(MAX(revision), 0) + 1 FROM tb_order_plan_revision WHERE account_id = ? AND target_session = ?")
                .params(accountId, targetSession).query(Integer.class).single();
        // 새 revision이 생기면 이전 revision의 승인 가능성은 사라진다
        db.sql("UPDATE tb_order_plan_revision SET status = 'INVALIDATED' WHERE account_id = ? AND target_session = ? AND status IN ('READY', 'APPROVED')")
                .params(accountId, targetSession).update();
        UUID planId = UUID.randomUUID();
        Instant expires = calendar.sessionOpen(targetSession).minus(Duration.ofMinutes(30));
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("accountId", accountId);
        content.put("targetSession", targetSession.toString());
        content.put("revision", revision);
        content.put("strategyVersion", strategy.version());
        content.put("policyVersion", risk.policy().version());
        content.put("manifest", view.manifestId());
        content.put("decisionAsOf", view.asOf().toString());
        content.put("items", items);
        String canonical = write(content);
        String hash = Hashing.sha256(canonical);
        db.sql("""
                INSERT INTO tb_order_plan_revision (plan_id, account_id, target_session, revision, strategy_version,
                       policy_version, decision_as_of, content_hash, content, status, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'READY', ?)""")
                .params(planId, accountId, targetSession, revision, strategy.version(), risk.policy().version(),
                        ts(view.asOf()), hash, canonical, ts(expires)).update();
        for (PlanItem it : items) {
            db.sql("""
                    INSERT INTO tb_order_plan_item (plan_id, item_no, symbol, side, intent_role, quantity, limit_price,
                           stop_price, reserved_cash, reserved_risk, evidence)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)""")
                    .params(planId, it.itemNo(), it.symbol(), it.side(), it.intentRole(), it.quantity(), it.limitPrice(),
                            it.stopPrice(), it.reservedCash(), it.reservedRisk(), write(it.evidence())).update();
        }
        return new Plan(planId, accountId, targetSession, revision, strategy.version(), risk.policy().version(),
                view.asOf(), hash, items, expires);
    }

    private int countSessions(LocalDate opened, MarketView view) {
        LocalDate asOfDate = view.asOf().atZone(TradingCalendar.NEW_YORK).toLocalDate();
        int n = 0;
        for (LocalDate d = opened; !d.isAfter(asOfDate); d = d.plusDays(1)) if (calendar.isTradingDay(d)) n++;
        return n;
    }

    /** 사용자 승인. 화면에 보인 해시와 저장된 해시가 같아야 하고, READY·미만료 revision만 승인할 수 있다. */
    @Transactional
    public void approve(UUID planId, String shownHash, String approver) {
        Map<String, Object> p = db.sql("SELECT status, content_hash, expires_at FROM tb_order_plan_revision WHERE plan_id = ? FOR UPDATE")
                .param(planId).query().singleRow();
        if (!"READY".equals(p.get("status"))) throw new IllegalStateException("plan is " + p.get("status"));
        if (!p.get("content_hash").toString().equals(shownHash)) throw new IllegalStateException("plan hash mismatch");
        Instant expires = ((java.sql.Timestamp) p.get("expires_at")).toInstant();
        if (!clock.now().isBefore(expires)) {
            db.sql("UPDATE tb_order_plan_revision SET status = 'EXPIRED' WHERE plan_id = ?").param(planId).update();
            throw new IllegalStateException("plan expired");
        }
        db.sql("INSERT INTO tb_approval (approval_id, plan_id, approved_hash, approver) VALUES (?, ?, ?, ?)")
                .params(UUID.randomUUID(), planId, shownHash, approver).update();
        db.sql("UPDATE tb_order_plan_revision SET status = 'APPROVED' WHERE plan_id = ?").param(planId).update();
    }

    @Transactional
    public void reject(UUID planId, String actor) {
        int n = db.sql("UPDATE tb_order_plan_revision SET status = 'REJECTED' WHERE plan_id = ? AND status = 'READY'")
                .param(planId).update();
        if (n == 0) throw new IllegalStateException("plan not READY");
    }

    /**
     * 승인 해시 검증 → 리스크 재검증 + 예약 + Order Intent + Outbox를 한 트랜잭션으로 커밋한다 (10.4).
     * 진입은 APP_CONTROL·신규 진입 허용 상태에서만, 청산은 APP_CONTROL이면 허용한다.
     */
    @Transactional
    public ReserveResult reserve(UUID planId, MarketView view, RiskEngine risk) {
        Map<String, Object> p = db.sql("""
                SELECT p.account_id, p.target_session, p.status, p.content_hash, p.content, p.expires_at,
                       a.approved_hash
                  FROM tb_order_plan_revision p JOIN tb_approval a ON a.plan_id = p.plan_id
                 WHERE p.plan_id = ? FOR UPDATE OF p""").param(planId).query().singleRow();
        String accountId = (String) p.get("account_id");
        AccountService.Account acct = accounts.lock(accountId);
        if (!"APPROVED".equals(p.get("status"))) throw new IllegalStateException("plan is " + p.get("status"));
        String recomputed = Hashing.sha256((String) p.get("content"));
        if (!p.get("approved_hash").equals(p.get("content_hash")) || !recomputed.equals(p.get("content_hash"))) {
            throw new IllegalStateException("approval hash does not match plan content");
        }
        if (!clock.now().isBefore(((java.sql.Timestamp) p.get("expires_at")).toInstant())) {
            db.sql("UPDATE tb_order_plan_revision SET status = 'EXPIRED' WHERE plan_id = ?").param(planId).update();
            throw new IllegalStateException("plan expired");
        }
        LocalDate session = ((java.sql.Date) p.get("target_session")).toLocalDate();
        if (acct.controlState() != AccountService.ControlState.APP_CONTROL) {
            throw new IllegalStateException("account is " + acct.controlState());
        }
        List<PlanItem> items = db.sql("""
                SELECT item_no, symbol, side, intent_role, quantity, limit_price, stop_price, reserved_cash, reserved_risk
                  FROM tb_order_plan_item WHERE plan_id = ? ORDER BY item_no""").param(planId)
                .query((rs, i) -> new PlanItem(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5),
                        rs.getBigDecimal(6), rs.getBigDecimal(7), rs.getBigDecimal(8), rs.getBigDecimal(9), Map.of()))
                .list();
        List<UUID> intents = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Map<String, Long> held = new LinkedHashMap<>();
        portfolio.positions(accountId).forEach(x -> held.put(x.symbol(), x.quantity()));
        String block = acct.entryHalted() ? acct.haltReason() : null;
        for (PlanItem it : items) {
            if ("ENTRY".equals(it.intentRole())) {
                if (block != null) {
                    skipped.add(it.symbol() + ":ENTRY_BLOCKED:" + block);
                    riskCheck(planId, it.itemNo(), false, List.of("ENTRY_BLOCKED:" + block), Map.of(), risk);
                    continue;
                }
                PortfolioSnapshot snap = portfolio.snapshot(accountId, session, view, risk, null);
                EntryCandidate c = new EntryCandidate("PLAN", it.symbol(), it.limitPrice(), it.limitPrice(), it.stopPrice(),
                        view.latestBar(it.symbol()).map(b -> b.close()).orElse(it.limitPrice()),
                        BigDecimal.valueOf(Long.MAX_VALUE), 0, BigDecimal.ZERO, new java.util.TreeMap<>());
                RiskDecision d = risk.evaluateEntry(c, snap);
                riskCheck(planId, it.itemNo(), d.approved() && d.quantity() >= it.quantity(), d.reasons(), d.inputs(), risk);
                if (!d.approved() || d.quantity() < it.quantity()) {
                    skipped.add(it.symbol() + ":REJECTED_RISK:" + d.reasons() + ":" + d.quantity());
                    continue;
                }
                intents.add(createIntent(accountId, planId, it, session, "LIMIT", it.limitPrice(), null, it.stopPrice(),
                        it.reservedCash(), it.reservedRisk(), it.quantity()));
            } else {
                long available = held.getOrDefault(it.symbol(), 0L) - reservedSellQty(accountId, it.symbol());
                if (available < it.quantity()) {
                    skipped.add(it.symbol() + ":SELL_QTY_UNAVAILABLE");
                    continue;
                }
                intents.add(createIntent(accountId, planId, it, session, "MARKET", null, null, null,
                        BigDecimal.ZERO, BigDecimal.ZERO, it.quantity()));
            }
        }
        db.sql("UPDATE tb_order_plan_revision SET status = 'RESERVED' WHERE plan_id = ?").param(planId).update();
        return new ReserveResult(intents, skipped);
    }

    /** 미종료 매도 intent가 잡고 있는 수량 (이중 매도 방지, 9.4). */
    public long reservedSellQty(String accountId, String symbol) {
        return db.sql("""
                SELECT COALESCE(SUM(o.requested_qty - o.cumulative_filled), 0) FROM tb_order o
                  JOIN tb_order_intent i ON i.intent_id = o.intent_id
                 WHERE i.account_id = ? AND i.symbol = ? AND i.side = 'SELL'
                   AND o.state IN ('DISPATCH_READY', 'DISPATCHING', 'UNRESOLVED', 'MANUAL_REVIEW', 'ACKNOWLEDGED',
                                   'PARTIALLY_FILLED', 'CANCEL_PENDING')""")
                .params(accountId, symbol).query(Long.class).single();
    }

    UUID createIntent(String accountId, Object sourceId, PlanItem it, LocalDate session, String orderType,
                      BigDecimal limit, BigDecimal stop, BigDecimal protectiveStop, BigDecimal resCash, BigDecimal resRisk,
                      long qty) {
        UUID intentId = UUID.randomUUID();
        String clientOrderId = accountId + "-" + intentId; // 시도 번호를 넣지 않는다 (10.1)
        int n = db.sql("""
                INSERT INTO tb_order_intent (intent_id, account_id, source_type, source_id, intent_role, generation, symbol,
                       side, order_type, quantity, limit_price, stop_price, protective_stop, target_session, client_order_id)
                VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING""")
                .params(intentId, accountId, "PLAN_ITEM", sourceId + "#" + it.itemNo(), it.intentRole(), it.symbol(),
                        it.side(), orderType, qty, limit, stop, protectiveStop, session, clientOrderId).update();
        if (n == 0) throw new IllegalStateException("duplicate intent for " + sourceId + "#" + it.itemNo());
        db.sql("""
                INSERT INTO tb_risk_reservation (intent_id, account_id, reserved_cash, reserved_risk, reserved_qty,
                       initial_cash, initial_risk, symbol, target_session)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(intentId, accountId, resCash, resRisk, qty, resCash, resRisk, it.symbol(), session).update();
        db.sql("INSERT INTO tb_order (intent_id, account_id, state, requested_qty) VALUES (?, ?, ?, ?)")
                .params(intentId, accountId, OrderState.INTENT_COMMITTED.requireTransition(OrderState.DISPATCH_READY).name(), qty)
                .update();
        db.sql("INSERT INTO tb_outbox (intent_id, command, status) VALUES (?, 'SUBMIT', 'PENDING')").param(intentId).update();
        return intentId;
    }

    private void riskCheck(UUID planId, int itemNo, boolean passed, List<String> reasons, Map<String, String> inputs, RiskEngine risk) {
        db.sql("""
                INSERT INTO tb_risk_check (plan_id, item_no, passed, reasons, inputs, policy_version)
                VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?)""")
                .params(planId, itemNo, passed, write(reasons), write(inputs), risk.policy().version()).update();
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static java.sql.Timestamp ts(Instant i) {
        return java.sql.Timestamp.from(i);
    }
}
