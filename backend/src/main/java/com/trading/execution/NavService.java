package com.trading.execution;

import com.trading.execution.persistence.ExecutionMapper;
import com.trading.marketdata.DailyBar;
import com.trading.marketdata.MarketView;
import com.trading.risk.LossGuard;
import com.trading.risk.RiskPolicy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 일별 NAV와 손실 한도 (설계서 9.2). 장 마감 종가로 NAV를 한 번 기록하고(추가 전용), 단계는 기록 전체를
 * {@link LossGuard}에 처음부터 다시 넣어 정한다. 백테스트와 같은 규칙을 쓴다.
 * <ul>
 *   <li>DRAWDOWN_HALT: 낙폭 −12%. 사람이 해제할 때까지 유지 (자동 해제 없음).</li>
 *   <li>PRIOR_DAY_LOSS: 전일 손실 한도. 다음 세션 하루만 신규 진입 정지, 다음 마감 평가에서 자동 해제.</li>
 *   <li>위험률 배수: HALF_RISK·5일 손실 규칙이면 0.5.</li>
 * </ul>
 */
@Service
public class NavService {

    public static final String DRAWDOWN_HALT = "DRAWDOWN_HALT";
    public static final String PRIOR_DAY_LOSS = "PRIOR_DAY_LOSS";

    public record NavResult(BigDecimal nav, BigDecimal drawdown, LossGuard.Stage stage, String entryBlock,
                            BigDecimal riskMultiplier, List<String> unpriced) {}

    private final ExecutionMapper db;
    private final AccountService accounts;
    private final PortfolioQuery portfolio;
    private final RiskPolicy policy;

    public NavService(ExecutionMapper db, AccountService accounts, PortfolioQuery portfolio) {
        this.db = db;
        this.accounts = accounts;
        this.portfolio = portfolio;
        this.policy = RiskPolicy.defaults();
    }

    /**
     * 세션 마감 NAV를 기록하고 손실 한도를 계좌 정지 사유에 반영한다. 같은 세션을 다시 부르면 기존 기록을 쓴다 (멱등).
     * 종가가 없는 보유 종목은 마지막으로 알려진 종가로 평가하고 unpriced에 남긴다.
     */
    @Transactional
    public NavResult recordClose(String accountId, LocalDate session, MarketView view) {
        accounts.lock(accountId);
        BigDecimal cash = portfolio.cash(accountId);
        BigDecimal holdings = BigDecimal.ZERO;
        List<String> unpriced = new ArrayList<>();
        for (PortfolioQuery.Position p : portfolio.positions(accountId)) {
            Optional<DailyBar> bar = view.latestBar(p.symbol());
            if (bar.isEmpty() || !bar.get().tradeDate().equals(session)) unpriced.add(p.symbol());
            BigDecimal px = bar.map(DailyBar::close).orElse(p.avgCost());
            holdings = holdings.add(px.multiply(BigDecimal.valueOf(p.quantity())));
        }
        db.insertNav(accountId, session, cash, holdings, cash.add(holdings), unpriced.isEmpty() ? null : String.join(",", unpriced));

        LossGuard guard = replay(accountId, session);
        String block = guard.entryBlockReason();
        if (DRAWDOWN_HALT.equals(block)) accounts.haltEntries(accountId, DRAWDOWN_HALT, "loss-guard");
        if (PRIOR_DAY_LOSS.equals(block)) accounts.haltEntries(accountId, PRIOR_DAY_LOSS, "loss-guard");
        else accounts.clearHalt(accountId, PRIOR_DAY_LOSS, "loss-guard");
        List<ExecutionMapper.NavRow> rows = db.navHistory(accountId, session);
        BigDecimal last = rows.get(rows.size() - 1).nav();
        return new NavResult(last, guard.drawdown(), guard.stage(), block, guard.riskMultiplier(), unpriced);
    }

    /** 다음 계획의 위험률 배수 (기록이 없으면 1). */
    public BigDecimal riskMultiplier(String accountId) {
        return replay(accountId, LocalDate.of(9999, 12, 31)).riskMultiplier();
    }

    private LossGuard replay(String accountId, LocalDate through) {
        LossGuard guard = new LossGuard(policy);
        for (ExecutionMapper.NavRow r : db.navHistory(accountId, through)) guard.onSessionClose(r.nav());
        return guard;
    }
}
