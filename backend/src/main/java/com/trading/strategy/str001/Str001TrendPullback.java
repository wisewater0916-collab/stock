package com.trading.strategy.str001;

import com.trading.analysis.Indicators;
import com.trading.common.Money;
import com.trading.marketdata.DailyBar;
import com.trading.marketdata.MarketView;
import com.trading.strategy.EntryCandidate;
import com.trading.strategy.ExitDecision;
import com.trading.strategy.HeldPosition;
import com.trading.strategy.TradingStrategy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * STR001 추세 중 눌림목 (설계서 8.1).
 * <ul>
 *   <li>레짐: 지수 프록시(SPY) 종가 &gt; 200일선</li>
 *   <li>유니버스: 시점별 구성 종목 중 20일 평균 거래대금 하한 이상, 상위 N</li>
 *   <li>진입: 종가 &gt; 50일선 AND RSI(3) &lt; 20 → 다음 세션 DAY 지정가, 범위 전일 종가 −0.5% ~ +0.3%</li>
 *   <li>손절: 최악 진입가 − 2 × ATR(14)</li>
 *   <li>청산: 종가 &gt; 5일선이면 다음 세션 청산, 최대 보유 10거래일</li>
 * </ul>
 * 지표는 조정 계열, 주문 가격은 원가격을 쓴다. 데이터가 부족하면 신호를 내지 않는다.
 * 실적 발표 제한·AI veto는 {@link com.trading.strategy.EntryFilter}로 전략 밖에서 적용하고 사유를 기록한다.
 */
public final class Str001TrendPullback implements TradingStrategy {

    public static final String ID = "STR001";

    private final Str001Parameters p;

    public Str001TrendPullback(Str001Parameters parameters) {
        this.p = parameters;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String version() {
        return ID + "@" + p.hash();
    }

    public Str001Parameters parameters() {
        return p;
    }

    public boolean regimeAllowsEntry(MarketView market) {
        List<DailyBar> idx = market.adjustedBars(p.regimeSymbol(), p.regimeSmaDays());
        if (idx.size() < p.regimeSmaDays()) return false;
        Optional<BigDecimal> sma = Indicators.sma(idx, p.regimeSmaDays());
        return sma.isPresent() && idx.get(idx.size() - 1).close().compareTo(sma.get()) > 0;
    }

    @Override
    public List<EntryCandidate> findEntries(MarketView market) {
        if (!regimeAllowsEntry(market)) return List.of();

        record Liquid(String symbol, BigDecimal adv) {}
        List<Liquid> liquid = new ArrayList<>();
        for (String s : market.universe()) {
            if (s.equals(p.regimeSymbol())) continue;
            Indicators.averageDollarVolume(market.dailyBars(s, p.liquidityDays()), p.liquidityDays())
                    .filter(adv -> adv.compareTo(p.minAverageDollarVolume()) >= 0)
                    .ifPresent(adv -> liquid.add(new Liquid(s, adv)));
        }
        liquid.sort(Comparator.comparing(Liquid::adv).reversed().thenComparing(Liquid::symbol));

        List<EntryCandidate> out = new ArrayList<>();
        for (Liquid l : liquid.subList(0, Math.min(p.topByDollarVolume(), liquid.size()))) {
            evaluateEntry(market, l.symbol(), l.adv()).ifPresent(out::add);
        }
        out.sort(Comparator.comparing(EntryCandidate::rank).thenComparing(EntryCandidate::symbol));
        return out;
    }

    private Optional<EntryCandidate> evaluateEntry(MarketView market, String symbol, BigDecimal adv) {
        List<DailyBar> adj = market.adjustedBars(symbol, p.indicatorLookback());
        if (adj.size() < Math.max(p.trendSmaDays(), p.atrDays() + 1) + 1) return Optional.empty();
        DailyBar lastAdj = adj.get(adj.size() - 1);
        Optional<DailyBar> lastRaw = market.latestBar(symbol);
        if (lastRaw.isEmpty() || !lastRaw.get().tradeDate().equals(lastAdj.tradeDate())) return Optional.empty();

        BigDecimal sma50 = Indicators.sma(adj, p.trendSmaDays()).orElse(null);
        BigDecimal rsi = Indicators.rsi(adj, p.rsiDays()).orElse(null);
        BigDecimal atrAdj = Indicators.atr(adj, p.atrDays()).orElse(null);
        if (sma50 == null || rsi == null || atrAdj == null) return Optional.empty();
        if (lastAdj.close().compareTo(sma50) <= 0 || rsi.compareTo(p.rsiEntryBelow()) >= 0) return Optional.empty();

        // 원가격 기준 주문 가격. 조정 ATR을 원가격 단위로 환산한다 (최근 봉은 조정계수 1이므로 대개 동일).
        BigDecimal rawClose = lastRaw.get().close();
        BigDecimal ratio = rawClose.divide(lastAdj.close(), 12, java.math.RoundingMode.HALF_UP);
        BigDecimal atrRaw = atrAdj.multiply(ratio);
        BigDecimal limitLow = Money.tickDown(rawClose.multiply(BigDecimal.ONE.subtract(p.limitBelowClosePct())));
        BigDecimal limitHigh = Money.tickDown(rawClose.multiply(BigDecimal.ONE.add(p.limitAboveClosePct())));
        BigDecimal stop = Money.tickDown(limitHigh.subtract(atrRaw.multiply(p.stopAtrMultiple())));
        if (stop.signum() <= 0) return Optional.empty();

        BigDecimal avgVol = Indicators.averageVolume(market.dailyBars(symbol, p.liquidityDays()), p.liquidityDays())
                .orElse(BigDecimal.ZERO);

        SortedMap<String, String> ev = new TreeMap<>();
        ev.put("asOf", market.asOf().toString());
        ev.put("barDate", lastAdj.tradeDate().toString());
        ev.put("closeAdj", lastAdj.close().toPlainString());
        ev.put("sma" + p.trendSmaDays(), sma50.toPlainString());
        ev.put("rsi" + p.rsiDays(), rsi.toPlainString());
        ev.put("atr" + p.atrDays(), atrRaw.setScale(6, java.math.RoundingMode.HALF_UP).toPlainString());
        ev.put("adv" + p.liquidityDays(), adv.toPlainString());
        ev.put("manifest", market.manifestId());
        ev.put("version", version());
        return Optional.of(new EntryCandidate(ID, symbol, limitLow, limitHigh, stop, rawClose, avgVol,
                p.maxHoldingDays(), rsi, ev));
    }

    @Override
    public List<ExitDecision> evaluateExits(MarketView market, List<HeldPosition> positions) {
        List<ExitDecision> out = new ArrayList<>();
        for (HeldPosition pos : positions) {
            SortedMap<String, String> ev = new TreeMap<>();
            ev.put("holdingDays", Integer.toString(pos.holdingDays()));
            if (pos.holdingDays() >= p.maxHoldingDays()) {
                out.add(new ExitDecision(pos.symbol(), ExitDecision.Reason.MAX_HOLDING, ev));
                continue;
            }
            List<DailyBar> adj = market.adjustedBars(pos.symbol(), p.exitSmaDays());
            Optional<BigDecimal> sma = Indicators.sma(adj, p.exitSmaDays());
            if (sma.isPresent() && adj.get(adj.size() - 1).close().compareTo(sma.get()) > 0) {
                ev.put("close", adj.get(adj.size() - 1).close().toPlainString());
                ev.put("sma" + p.exitSmaDays(), sma.get().toPlainString());
                out.add(new ExitDecision(pos.symbol(), ExitDecision.Reason.SIGNAL, ev));
            }
        }
        out.sort(Comparator.comparing(ExitDecision::symbol));
        return out;
    }
}
