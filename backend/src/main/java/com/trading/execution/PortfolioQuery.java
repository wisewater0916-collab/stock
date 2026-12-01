package com.trading.execution;

import com.trading.marketdata.MarketView;
import com.trading.risk.PortfolioSnapshot;
import com.trading.risk.RiskEngine;
import com.trading.execution.persistence.ExecutionMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 원장·포지션·예약으로 리스크 입력을 만든다 (설계서 9.3: 보유 + 미체결 + 예약의 최악 체결 포함).
 * 호출자는 계좌 행을 잠근 트랜잭션 안에서 호출해야 한다.
 */
@Component
public class PortfolioQuery {

    /** exitRequestedSession: E2 계좌에서 청산 신호를 받은 세션 (null = 보유 유지). */
    public record Position(String symbol, long quantity, BigDecimal avgCost, BigDecimal stopPrice, LocalDate openedSession,
                           LocalDate exitRequestedSession) {}

    private final ExecutionMapper db;

    public PortfolioQuery(ExecutionMapper db) {
        this.db = db;
    }

    public BigDecimal cash(String accountId) {
        return db.cash(accountId);
    }

    public List<Position> positions(String accountId) {
        return db.openPositions(accountId);
    }

    public PortfolioSnapshot snapshot(String accountId, LocalDate targetSession, MarketView view, RiskEngine risk,
                                      String entryBlockReason, BigDecimal riskMultiplier) {
        BigDecimal cash = cash(accountId);
        BigDecimal holdings = BigDecimal.ZERO, openRisk = BigDecimal.ZERO;
        Set<String> occupied = new HashSet<>();
        List<Position> pos = positions(accountId);
        for (Position p : pos) {
            BigDecimal mark = view.latestBar(p.symbol()).map(b -> b.close()).orElse(p.avgCost());
            holdings = holdings.add(mark.multiply(BigDecimal.valueOf(p.quantity())));
            if (p.stopPrice() != null) openRisk = openRisk.add(risk.positionRisk(p.quantity(), mark, p.stopPrice()));
            occupied.add(p.symbol());
        }
        List<ExecutionMapper.ReservationRow> res = db.activeReservations(accountId);
        BigDecimal reservedCash = BigDecimal.ZERO, dailyNewRisk = BigDecimal.ZERO;
        for (ExecutionMapper.ReservationRow r : res) {
            reservedCash = reservedCash.add(r.reservedCash());
            openRisk = openRisk.add(r.reservedRisk());
            if (r.reservedCash().signum() > 0) occupied.add(r.symbol());
            if (r.targetSession().equals(targetSession)) dailyNewRisk = dailyNewRisk.add(r.reservedRisk());
        }
        int orders = db.intentCount(accountId, targetSession);
        BigDecimal equity = cash.add(holdings);
        return new PortfolioSnapshot(equity, cash.subtract(reservedCash), holdings.add(reservedCash), openRisk,
                occupied.size(), dailyNewRisk, orders, Set.copyOf(occupied), riskMultiplier, entryBlockReason);
    }
}
