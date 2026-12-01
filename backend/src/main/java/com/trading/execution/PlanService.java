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
import com.trading.execution.persistence.ExecutionMapper;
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

    /** ratcheted: E2 계좌에서 청산 신호로 보호 stop을 끌어올린 종목 (주문은 보호 갱신이 낸다). */
    public record ReserveResult(List<UUID> intents, List<String> skipped, List<String> ratcheted) {}

    /** 승인 마감: 개장 90분 전 (설계서 3장 승인 창 21:00 KST ≈ 개장 90분 전). */
    public static final Duration APPROVAL_CUTOFF = Duration.ofMinutes(90);
    /** 제출 마감: 개장 15분 전까지 예약·제출을 끝낸다. 그 뒤에는 늦은 자동 제출을 하지 않는다 (16.1). */
    public static final Duration SUBMIT_CUTOFF = Duration.ofMinutes(15);
    /** E2 끌어올리기 폭: 직전 종가 × (1 − 0.3%) (ADR 0001 #13). */
    public static final BigDecimal E2_RATCHET_PCT = new BigDecimal("0.003");

    private final ExecutionMapper db;
    private final AccountService accounts;
    private final PortfolioQuery portfolio;
    private final TradingCalendar calendar;
    private final TradingClock clock;
    private final ObjectMapper json;
    private final NavService nav;

    public PlanService(ExecutionMapper db, AccountService accounts, PortfolioQuery portfolio, TradingCalendar calendar,
                       TradingClock clock, ObjectMapper json, NavService nav) {
        this.nav = nav;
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

        // 청산: 보유 포지션. E1은 다음 세션 시가 매도, E2는 보호 stop 끌어올리기 (9.6A).
        // E2에서 이미 청산 신호를 받은 포지션은 보호 갱신이 매 세션 stop을 올리므로 다시 평가하지 않는다.
        List<PortfolioQuery.Position> positions = portfolio.positions(accountId);
        boolean e2 = acct.exitTier() == AccountService.ExitTier.E2_STOP_RATCHET;
        List<HeldPosition> held = new ArrayList<>();
        for (PortfolioQuery.Position p : positions) {
            if (e2 && p.exitRequestedSession() != null) continue;
            int sessions = p.openedSession() == null ? 0 : countSessions(p.openedSession(), view);
            held.add(new HeldPosition(p.symbol(), p.quantity(), p.openedSession(), p.avgCost(), p.stopPrice(), sessions));
        }
        for (ExitDecision x : strategy.evaluateExits(view, held)) {
            PortfolioQuery.Position p = positions.stream().filter(q -> q.symbol().equals(x.symbol())).findFirst().orElseThrow();
            BigDecimal ratchet = null;
            if (e2) {
                BigDecimal close = view.latestBar(p.symbol()).map(b -> b.close()).orElse(null);
                if (close == null) continue; // 시세 없이 끌어올릴 가격을 정할 수 없다. 기존 보호 유지
                ratchet = ratchetStop(close);
            }
            items.add(new PlanItem(no++, p.symbol(), "SELL", "STRATEGY_EXIT", p.quantity(), null, ratchet,
                    BigDecimal.ZERO, BigDecimal.ZERO, new LinkedHashMap<>(x.evidence())));
        }

        // 진입
        String block = acct.entryHalted() ? acct.haltReason()
                : acct.controlState() != AccountService.ControlState.APP_CONTROL ? acct.controlState().name() : null;
        PortfolioSnapshot snap = portfolio.snapshot(accountId, targetSession, view, risk, block, nav.riskMultiplier(accountId));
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

        int revision = db.nextPlanRevision(accountId, targetSession);
        // 새 revision이 생기면 이전 revision의 승인 가능성은 사라진다
        db.invalidateOpenPlans(accountId, targetSession);
        UUID planId = UUID.randomUUID();
        Instant expires = calendar.sessionOpen(targetSession).minus(APPROVAL_CUTOFF);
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
        db.insertPlan(planId, accountId, targetSession, revision, strategy.version(), risk.policy().version(),
                ts(view.asOf()), hash, canonical, ts(expires));
        for (PlanItem it : items) {
            db.insertPlanItem(planId, it.itemNo(), it.symbol(), it.side(), it.intentRole(), it.quantity(), it.limitPrice(),
                    it.stopPrice(), it.reservedCash(), it.reservedRisk(), write(it.evidence()));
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
        Map<String, Object> p = db.lockPlan(planId);
        if (p == null) throw new IllegalArgumentException("unknown plan " + planId);
        if (!"READY".equals(p.get("status"))) throw new IllegalStateException("plan is " + p.get("status"));
        if (!p.get("content_hash").toString().equals(shownHash)) throw new IllegalStateException("plan hash mismatch");
        Instant expires = ((java.sql.Timestamp) p.get("expires_at")).toInstant();
        if (!clock.now().isBefore(expires)) {
            db.setPlanStatus(planId, "EXPIRED");
            throw new IllegalStateException("plan expired");
        }
        db.insertApproval(UUID.randomUUID(), planId, shownHash, approver);
        db.setPlanStatus(planId, "APPROVED");
    }

    /** 승인 nonce 수명 (설계서 14장: 짧은 수명, 1회용). */
    public static final Duration NONCE_TTL = Duration.ofMinutes(5);

    /**
     * TOTP 재인증을 통과한 사용자에게 승인 nonce를 발급한다. nonce는 사용자·계획 revision·내용 해시에 묶인다.
     * 호출자(API)가 재인증을 끝낸 뒤 부른다.
     */
    @Transactional
    public String issueApprovalNonce(UUID planId, String shownHash, String username) {
        Map<String, Object> p = db.lockPlan(planId);
        if (p == null) throw new IllegalArgumentException("unknown plan " + planId);
        if (!"READY".equals(p.get("status"))) throw new IllegalStateException("plan is " + p.get("status"));
        if (!p.get("content_hash").toString().equals(shownHash)) throw new IllegalStateException("plan hash mismatch");
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String nonce = java.util.HexFormat.of().formatHex(raw);
        Instant now = clock.now();
        db.insertApprovalNonce(Hashing.sha256(nonce), username, planId, shownHash, ts(now), ts(now.plus(NONCE_TTL)));
        return nonce;
    }

    /** nonce를 소비하고 같은 트랜잭션에서 승인한다. nonce가 틀리거나 만료·재사용이면 승인하지 않는다. */
    @Transactional
    public void approveWithNonce(UUID planId, String shownHash, String username, String nonce) {
        if (nonce == null || nonce.isBlank()) throw new IllegalStateException("approval nonce required");
        int n = db.consumeApprovalNonce(Hashing.sha256(nonce), username, planId, shownHash, ts(clock.now()));
        if (n != 1) throw new IllegalStateException("approval nonce invalid, expired or already used");
        approve(planId, shownHash, username);
    }

    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

    @Transactional
    public void reject(UUID planId, String actor) {
        int n = db.rejectReadyPlan(planId);
        if (n == 0) throw new IllegalStateException("plan not READY");
    }

    /**
     * 승인 해시 검증 → 리스크 재검증 + 예약 + Order Intent + Outbox를 한 트랜잭션으로 커밋한다 (10.4).
     * 진입은 APP_CONTROL·신규 진입 허용 상태에서만, 청산은 APP_CONTROL이면 허용한다.
     */
    @Transactional
    public ReserveResult reserve(UUID planId, MarketView view, RiskEngine risk) {
        Map<String, Object> p = db.lockApprovedPlan(planId);
        if (p == null) throw new IllegalStateException("plan not approved: " + planId);
        String accountId = (String) p.get("account_id");
        AccountService.Account acct = accounts.lock(accountId);
        if (!"APPROVED".equals(p.get("status"))) throw new IllegalStateException("plan is " + p.get("status"));
        String recomputed = Hashing.sha256((String) p.get("content"));
        if (!p.get("approved_hash").equals(p.get("content_hash")) || !recomputed.equals(p.get("content_hash"))) {
            throw new IllegalStateException("approval hash does not match plan content");
        }
        // 승인은 승인 마감 전에 끝났다. 예약·제출은 제출 마감 전까지만 (늦은 자동 제출 금지)
        LocalDate session = ((java.sql.Date) p.get("target_session")).toLocalDate();
        if (!clock.now().isBefore(calendar.sessionOpen(session).minus(SUBMIT_CUTOFF))) {
            db.setPlanStatus(planId, "EXPIRED");
            throw new IllegalStateException("plan expired: submission window closed");
        }
        if (acct.controlState() != AccountService.ControlState.APP_CONTROL) {
            throw new IllegalStateException("account is " + acct.controlState());
        }
        List<PlanItem> items = db.planItems(planId).stream()
                .map(r -> new PlanItem(r.itemNo(), r.symbol(), r.side(), r.intentRole(), r.quantity(), r.limitPrice(),
                        r.stopPrice(), r.reservedCash(), r.reservedRisk(), Map.<String, String>of()))
                .toList();
        List<UUID> intents = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> ratcheted = new ArrayList<>();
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
                PortfolioSnapshot snap = portfolio.snapshot(accountId, session, view, risk, null, nav.riskMultiplier(accountId));
                EntryCandidate c = new EntryCandidate("PLAN", it.symbol(), it.limitPrice(), it.limitPrice(), it.stopPrice(),
                        view.latestBar(it.symbol()).map(b -> b.close()).orElse(it.limitPrice()),
                        BigDecimal.valueOf(Long.MAX_VALUE), 0, BigDecimal.ZERO, new java.util.TreeMap<>());
                RiskDecision d = risk.evaluateEntry(c, snap);
                riskCheck(planId, it.itemNo(), d.approved() && d.quantity() >= it.quantity(), d.reasons(), d.inputs(), risk);
                if (!d.approved() || d.quantity() < it.quantity()) {
                    skipped.add(it.symbol() + ":REJECTED_RISK:" + d.reasons() + ":" + d.quantity());
                    continue;
                }
                intents.add(createIntent(accountId, "PLAN_ITEM", planId + "#" + it.itemNo(), it.intentRole(), it.symbol(),
                        it.side(), session, "LIMIT", it.limitPrice(), null, it.stopPrice(), it.reservedCash(),
                        it.reservedRisk(), it.quantity()));
            } else if (it.stopPrice() != null) {
                // E2: 주문을 내지 않고 보호 stop을 끌어올린다. 실제 매도 주문은 보호 갱신이 하나만 낸다
                if (held.getOrDefault(it.symbol(), 0L) <= 0) {
                    skipped.add(it.symbol() + ":NO_POSITION");
                    continue;
                }
                db.markExitRequested(accountId, it.symbol(), session, it.stopPrice());
                ratcheted.add(it.symbol());
            } else {
                long available = held.getOrDefault(it.symbol(), 0L) - reservedSellQty(accountId, it.symbol());
                if (available < it.quantity()) {
                    skipped.add(it.symbol() + ":SELL_QTY_UNAVAILABLE");
                    continue;
                }
                intents.add(createIntent(accountId, "PLAN_ITEM", planId + "#" + it.itemNo(), it.intentRole(), it.symbol(),
                        it.side(), session, "MARKET", null, null, null, BigDecimal.ZERO, BigDecimal.ZERO, it.quantity()));
            }
        }
        db.setPlanStatus(planId, "RESERVED");
        return new ReserveResult(intents, skipped, ratcheted);
    }

    /** 해당 세션의 승인된 최신 계획 (없으면 null). */
    public UUID approvedPlanId(String accountId, LocalDate session) {
        return db.approvedPlanFor(accountId, session);
    }

    /** 미종료 매도 intent가 잡고 있는 수량 (이중 매도 방지, 9.4). */
    public long reservedSellQty(String accountId, String symbol) {
        return db.openSellQuantity(accountId, symbol);
    }

    /** 예약 + Order Intent + 주문 + Outbox. 호출자가 계좌를 잠근 트랜잭션 안에서 부른다. */
    UUID createIntent(String accountId, String sourceType, String sourceId, String role, String symbol, String side,
                      LocalDate session, String orderType, BigDecimal limit, BigDecimal stop, BigDecimal protectiveStop,
                      BigDecimal resCash, BigDecimal resRisk, long qty) {
        UUID intentId = UUID.randomUUID();
        String clientOrderId = accountId + "-" + intentId; // 시도 번호를 넣지 않는다 (10.1)
        int n = db.insertIntent(intentId, accountId, sourceType, sourceId, role, symbol, side, orderType, qty, limit, stop,
                protectiveStop, session, clientOrderId);
        if (n == 0) throw new IllegalStateException("duplicate intent for " + sourceType + ":" + sourceId);
        db.insertReservation(intentId, accountId, resCash, resRisk, qty, symbol, session);
        db.insertOrder(intentId, accountId, OrderState.INTENT_COMMITTED.requireTransition(OrderState.DISPATCH_READY).name(), qty);
        db.insertOutbox(intentId);
        return intentId;
    }

    static BigDecimal ratchetStop(BigDecimal lastClose) {
        return com.trading.common.Money.tickDown(lastClose.multiply(BigDecimal.ONE.subtract(E2_RATCHET_PCT)));
    }

    private void riskCheck(UUID planId, int itemNo, boolean passed, List<String> reasons, Map<String, String> inputs, RiskEngine risk) {
        db.insertRiskCheck(planId, itemNo, passed, write(reasons), write(inputs), risk.policy().version());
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
