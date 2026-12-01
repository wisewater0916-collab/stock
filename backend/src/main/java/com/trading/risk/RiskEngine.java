package com.trading.risk;

import com.trading.strategy.EntryCandidate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 사이징과 사전 검증 (설계서 9.1~9.3). 전략은 수량을 정하지 않고, 이 엔진이 최종 거부권을 가진다.
 * 백테스트·PAPER·LIVE에서 같은 코드를 쓴다.
 */
public final class RiskEngine {

    private final RiskPolicy policy;
    private final CostModel costs;

    public RiskEngine(RiskPolicy policy, CostModel costs) {
        this.policy = policy;
        this.costs = costs;
    }

    public RiskPolicy policy() {
        return policy;
    }

    public RiskDecision evaluateEntry(EntryCandidate c, PortfolioSnapshot s) {
        List<String> reasons = new ArrayList<>();
        TreeMap<String, String> in = new TreeMap<>();
        in.put("equity", s.equity().toPlainString());
        in.put("freeCash", s.freeCash().toPlainString());
        in.put("grossExposure", s.grossExposure().toPlainString());
        in.put("openRisk", s.openRisk().toPlainString());
        in.put("positionCount", Integer.toString(s.positionCount()));
        in.put("dailyNewRisk", s.dailyNewRisk().toPlainString());
        in.put("dailyOrderCount", Integer.toString(s.dailyOrderCount()));
        in.put("riskMultiplier", s.riskMultiplier().toPlainString());
        in.put("limitHigh", c.limitHigh().toPlainString());
        in.put("stop", c.stopPrice().toPlainString());

        // 1. 운영 상태·손실 한도
        if (s.entryBlockReason() != null) reasons.add("ENTRY_BLOCKED:" + s.entryBlockReason());
        // 2. 종목
        if (s.occupiedSymbols().contains(c.symbol())) reasons.add("SYMBOL_OCCUPIED");
        // 3. 주문: 가격 band·일일 주문 수
        BigDecimal band = c.limitHigh().subtract(c.referenceClose()).abs()
                .divide(c.referenceClose(), 8, RoundingMode.HALF_UP);
        if (band.compareTo(policy.priceBand()) > 0) reasons.add("PRICE_BAND");
        if (s.dailyOrderCount() >= policy.maxDailyOrders()) reasons.add("DAILY_ORDER_LIMIT");
        // 4. 포트폴리오
        if (s.positionCount() >= policy.maxPositions()) reasons.add("MAX_POSITIONS");
        if (s.equity().signum() <= 0) reasons.add("NO_EQUITY");
        if (c.stopPrice().compareTo(c.limitLow()) >= 0) reasons.add("STOP_NOT_BELOW_ENTRY");

        BigDecimal fee = costs.perShareFee(c.limitHigh());
        BigDecimal worstEntry = c.limitHigh().add(fee);
        BigDecimal stressedExit = c.stopPrice().multiply(BigDecimal.ONE.subtract(policy.stopGapBuffer()))
                .subtract(costs.perShareFee(c.stopPrice()));
        BigDecimal perShareRisk = worstEntry.subtract(stressedExit);
        in.put("worstEntry", scale(worstEntry));
        in.put("stressedExit", scale(stressedExit));
        if (perShareRisk.signum() <= 0) reasons.add("NON_POSITIVE_RISK");

        if (!reasons.isEmpty()) {
            return reject(c, worstEntry, stressedExit, reasons, null, in);
        }

        BigDecimal riskRate = policy.riskPerTrade().multiply(s.riskMultiplier());
        Map<String, Long> caps = new LinkedHashMap<>();
        caps.put("RISK_BUDGET", floor(s.equity().multiply(riskRate), perShareRisk));
        caps.put("MAX_WEIGHT", floor(s.equity().multiply(policy.maxWeightPerSymbol()), worstEntry));
        caps.put("CASH", floor(s.freeCash().subtract(s.equity().multiply(policy.minCashRatio())), worstEntry));
        caps.put("GROSS_EXPOSURE", floor(s.equity().multiply(policy.maxGrossExposure()).subtract(s.grossExposure()), worstEntry));
        caps.put("OPEN_RISK", floor(s.equity().multiply(policy.maxOpenRisk()).subtract(s.openRisk()), perShareRisk));
        caps.put("DAILY_NEW_RISK", floor(s.equity().multiply(policy.maxDailyNewRisk()).subtract(s.dailyNewRisk()), perShareRisk));

        String binding = null;
        long qty = Long.MAX_VALUE;
        for (Map.Entry<String, Long> e : caps.entrySet()) {
            in.put("cap." + e.getKey(), Long.toString(e.getValue()));
            if (e.getValue() < qty) {
                qty = e.getValue();
                binding = e.getKey();
            }
        }
        if (qty <= 0) {
            reasons.add("SIZING_IMPOSSIBLE");
            return reject(c, worstEntry, stressedExit, reasons, binding, in);
        }
        BigDecimal q = BigDecimal.valueOf(qty);
        return new RiskDecision(c.symbol(), true, qty, worstEntry, stressedExit,
                worstEntry.multiply(q).setScale(6, RoundingMode.HALF_UP),
                perShareRisk.multiply(q).setScale(6, RoundingMode.HALF_UP),
                List.of(), binding, in, policy.version());
    }

    private RiskDecision reject(EntryCandidate c, BigDecimal worstEntry, BigDecimal stressedExit, List<String> reasons,
                                String binding, TreeMap<String, String> in) {
        return new RiskDecision(c.symbol(), false, 0, worstEntry, stressedExit, BigDecimal.ZERO, BigDecimal.ZERO,
                List.copyOf(reasons), binding, in, policy.version());
    }

    private static long floor(BigDecimal amount, BigDecimal perUnit) {
        if (amount.signum() <= 0) return 0;
        return amount.divide(perUnit, 0, RoundingMode.FLOOR).longValueExact();
    }

    private static String scale(BigDecimal v) {
        return v.setScale(6, RoundingMode.HALF_UP).toPlainString();
    }

    /** 포지션의 stop 기준 예상 손실 (open risk 구성요소). */
    public BigDecimal positionRisk(long qty, BigDecimal markPrice, BigDecimal stopPrice) {
        BigDecimal stressed = stopPrice.multiply(BigDecimal.ONE.subtract(policy.stopGapBuffer()));
        BigDecimal perShare = markPrice.subtract(stressed);
        return perShare.signum() <= 0 ? BigDecimal.ZERO : perShare.multiply(BigDecimal.valueOf(qty));
    }
}
