package com.trading.execution;

import com.trading.marketdata.MarketView;
import com.trading.risk.PortfolioSnapshot;
import com.trading.risk.RiskEngine;
import org.springframework.jdbc.core.simple.JdbcClient;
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

    public record Position(String symbol, long quantity, BigDecimal avgCost, BigDecimal stopPrice, LocalDate openedSession) {}

    private final JdbcClient db;

    public PortfolioQuery(JdbcClient db) {
        this.db = db;
    }

    public BigDecimal cash(String accountId) {
        return db.sql("SELECT COALESCE(SUM(amount), 0) FROM tb_cash_ledger WHERE account_id = ?")
                .param(accountId).query(BigDecimal.class).single();
    }

    public List<Position> positions(String accountId) {
        return db.sql("SELECT symbol, quantity, avg_cost, stop_price, opened_session FROM tb_position WHERE account_id = ? AND quantity > 0 ORDER BY symbol")
                .param(accountId)
                .query((rs, i) -> new Position(rs.getString(1), rs.getLong(2), rs.getBigDecimal(3), rs.getBigDecimal(4),
                        rs.getObject(5, LocalDate.class)))
                .list();
    }

    public PortfolioSnapshot snapshot(String accountId, LocalDate targetSession, MarketView view, RiskEngine risk,
                                      String entryBlockReason) {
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
        record Res(String symbol, BigDecimal cash, BigDecimal risk, LocalDate session) {}
        List<Res> res = db.sql("SELECT symbol, reserved_cash, reserved_risk, target_session FROM tb_risk_reservation WHERE account_id = ? AND NOT released")
                .param(accountId).query((rs, i) -> new Res(rs.getString(1), rs.getBigDecimal(2), rs.getBigDecimal(3),
                        rs.getObject(4, LocalDate.class))).list();
        BigDecimal reservedCash = BigDecimal.ZERO, dailyNewRisk = BigDecimal.ZERO;
        for (Res r : res) {
            reservedCash = reservedCash.add(r.cash());
            openRisk = openRisk.add(r.risk());
            if (r.cash().signum() > 0) occupied.add(r.symbol());
            if (r.session().equals(targetSession)) dailyNewRisk = dailyNewRisk.add(r.risk());
        }
        int orders = db.sql("SELECT COUNT(*) FROM tb_order_intent WHERE account_id = ? AND target_session = ?")
                .params(accountId, targetSession).query(Integer.class).single();
        BigDecimal equity = cash.add(holdings);
        return new PortfolioSnapshot(equity, cash.subtract(reservedCash), holdings.add(reservedCash), openRisk,
                occupied.size(), dailyNewRisk, orders, Set.copyOf(occupied), BigDecimal.ONE, entryBlockReason);
    }
}
