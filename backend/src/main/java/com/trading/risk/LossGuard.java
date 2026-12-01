package com.trading.risk;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 손실 한도·낙폭 단계 (설계서 9.2). 장 마감 NAV를 순서대로 받아 다음 세션의 진입 허용과 위험률 배수를 정한다.
 * 외부 현금흐름이 있는 계좌는 현금흐름 보정 수익률을 넣어야 한다 (PAPER/백테스트는 외부 흐름 없음).
 * 여러 축소 규칙은 가장 낮은 위험률을 적용한다.
 */
public final class LossGuard {

    public enum Stage { NORMAL, WARN, HALF_RISK, HALTED }

    private final RiskPolicy policy;
    private final Deque<BigDecimal> recentNav = new ArrayDeque<>();
    private BigDecimal peak;
    private BigDecimal lastNav;
    private BigDecimal lastDayReturn = BigDecimal.ZERO;
    private int halfRiskSessionsLeft;
    private Stage stage = Stage.NORMAL;
    private boolean haltLatched;

    public LossGuard(RiskPolicy policy) {
        this.policy = policy;
    }

    /** 세션 종료 NAV 기록. 다음 세션 판단에 쓰인다. */
    public void onSessionClose(BigDecimal nav) {
        if (halfRiskSessionsLeft > 0) halfRiskSessionsLeft--;
        if (lastNav != null) {
            lastDayReturn = nav.subtract(lastNav).divide(lastNav, 8, RoundingMode.HALF_UP);
        }
        recentNav.addLast(nav);
        while (recentNav.size() > 6) recentNav.removeFirst();
        if (recentNav.size() == 6) {
            BigDecimal first = recentNav.peekFirst();
            BigDecimal fiveDay = nav.subtract(first).divide(first, 8, RoundingMode.HALF_UP);
            if (fiveDay.compareTo(policy.fiveDayLossLimit().negate()) <= 0) halfRiskSessionsLeft = 5;
        }
        lastNav = nav;
        peak = peak == null ? nav : peak.max(nav);
        BigDecimal dd = drawdown();
        if (dd.compareTo(policy.drawdownHalt()) >= 0) haltLatched = true; // 사람 검토 전까지 해제하지 않는다
        if (haltLatched) stage = Stage.HALTED;
        else if (dd.compareTo(policy.drawdownHalfRisk()) >= 0) stage = Stage.HALF_RISK;
        else if (dd.compareTo(policy.drawdownWarn()) >= 0) stage = Stage.WARN;
        else stage = Stage.NORMAL;
    }

    public BigDecimal drawdown() {
        if (peak == null || peak.signum() == 0) return BigDecimal.ZERO;
        return peak.subtract(lastNav).divide(peak, 8, RoundingMode.HALF_UP);
    }

    public Stage stage() {
        return stage;
    }

    /** 다음 세션 신규 진입 차단 사유 (null = 허용). */
    public String entryBlockReason() {
        if (stage == Stage.HALTED) return "DRAWDOWN_HALT";
        if (lastNav == null) return null;
        if (lastDayReturn.compareTo(policy.dailyLossLimit().negate()) <= 0) return "PRIOR_DAY_LOSS";
        return null;
    }

    public BigDecimal riskMultiplier() {
        BigDecimal m = BigDecimal.ONE;
        if (stage == Stage.HALF_RISK) m = new BigDecimal("0.5");
        if (halfRiskSessionsLeft > 0) m = m.min(new BigDecimal("0.5"));
        return m;
    }
}
