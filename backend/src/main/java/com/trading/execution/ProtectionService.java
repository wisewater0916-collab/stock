package com.trading.execution;

import com.trading.execution.persistence.ExecutionMapper;
import com.trading.marketdata.MarketView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 보호 주문 갱신과 coverage (설계서 9.4, 9.7, 9.8).
 * <p>PAPER는 세션을 넘어 유지되는 보호 주문을 가정하지 않는다 (9.8 "매일 앱이 다시 제출해야 하는 DAY 보호는 PAPER에서 검증").
 * 그래서 개장 전에 보유 포지션마다 그 세션의 DAY STOP 매도를 하나씩 낸다. 한 포지션에 동시에 살아 있는 매도는
 * 언제나 하나뿐이다: E1 청산 매도가 이미 있으면 보호를 내지 않고, E2는 청산을 보호 stop 끌어올리기로만 한다.
 * <p>이전 세션 매도가 아직 끝나지 않았다고 기록돼 있으면(만료 미확인·UNRESOLVED) 새 보호를 겹쳐 내지 않는다
 * (REPLACE_UNRESOLVED). 그 포지션은 보호 부족으로 보고 신규 진입을 막는다.
 */
@Service
public class ProtectionService {

    public static final String SOURCE_TYPE = "PROTECTION";
    public static final String DEGRADED = "PROTECTION_DEGRADED";

    public record RenewResult(List<UUID> intents, List<String> skipped) {}

    public record Coverage(List<String> covered, List<String> uncovered) {
        public boolean complete() {
            return uncovered.isEmpty();
        }
    }

    private final ExecutionMapper db;
    private final AccountService accounts;
    private final PortfolioQuery portfolio;
    private final PlanService plans;

    public ProtectionService(ExecutionMapper db, AccountService accounts, PortfolioQuery portfolio, PlanService plans) {
        this.db = db;
        this.accounts = accounts;
        this.portfolio = portfolio;
        this.plans = plans;
    }

    /** 세션 보호 intent 생성 (멱등: 같은 종목·세션은 한 번만). 제출은 Gateway dispatch가 한다. */
    @Transactional
    public RenewResult renew(String accountId, LocalDate session, MarketView view) {
        AccountService.Account acct = accounts.lock(accountId);
        List<UUID> intents = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        if (acct.controlState() != AccountService.ControlState.APP_CONTROL) {
            // MANUAL/HANDOVER/RETURNING 동안 보호는 사람이 맡는다 (10B). 앱은 매도도 내지 않는다
            skipped.add("CONTROL:" + acct.controlState());
            return new RenewResult(intents, skipped);
        }
        boolean e2 = acct.exitTier() == AccountService.ExitTier.E2_STOP_RATCHET;
        for (PortfolioQuery.Position p : portfolio.positions(accountId)) {
            String sourceId = p.symbol() + "@" + session;
            if (db.intentExists(accountId, SOURCE_TYPE, sourceId)) continue;
            if (p.stopPrice() == null) {
                skipped.add(p.symbol() + ":NO_STOP"); // 외부 매수 등. 사람이 손절가를 정해야 한다
                continue;
            }
            if (db.priorSessionOpenSells(accountId, p.symbol(), session) > 0) {
                skipped.add(p.symbol() + ":PRIOR_SELL_OPEN");
                continue;
            }
            BigDecimal stop = p.stopPrice();
            if (e2 && p.exitRequestedSession() != null) {
                // 청산 신호 후에는 매 세션 직전 종가 바로 아래로 끌어올린다 (내리지는 않는다)
                BigDecimal close = view.latestBar(p.symbol()).map(b -> b.close()).orElse(null);
                if (close != null) {
                    BigDecimal ratchet = PlanService.ratchetStop(close);
                    if (ratchet.compareTo(stop) > 0) {
                        db.raisePositionStop(accountId, p.symbol(), ratchet);
                        stop = ratchet;
                    }
                }
            }
            long available = p.quantity() - plans.reservedSellQty(accountId, p.symbol());
            if (available <= 0) continue; // 이번 세션 청산 매도가 이미 전량을 덮는다
            intents.add(plans.createIntent(accountId, SOURCE_TYPE, sourceId, "PROTECTIVE_EXIT", p.symbol(), "SELL",
                    session, "STOP", null, stop, null, BigDecimal.ZERO, BigDecimal.ZERO, available));
        }
        return new RenewResult(intents, skipped);
    }

    /**
     * 제출 후 coverage 확인 (9.7). 브로커 접수가 확인된 이번 세션 매도 잔량이 보유량 이상이어야 PROTECTED.
     * 부족하면 신규 진입을 막고, 모두 덮이면 이 사유의 정지만 푼다.
     */
    @Transactional
    public Coverage checkCoverage(String accountId, LocalDate session) {
        accounts.lock(accountId);
        List<String> covered = new ArrayList<>(), uncovered = new ArrayList<>();
        for (PortfolioQuery.Position p : portfolio.positions(accountId)) {
            long c = db.sessionSellCoverage(accountId, p.symbol(), session);
            if (c >= p.quantity()) covered.add(p.symbol());
            else uncovered.add(p.symbol() + ":" + c + "/" + p.quantity());
        }
        if (uncovered.isEmpty()) accounts.clearHalt(accountId, DEGRADED, "protection");
        else accounts.haltEntries(accountId, DEGRADED, "protection");
        return new Coverage(covered, uncovered);
    }
}
