package com.trading.backtest;

import com.trading.common.Hashing;
import com.trading.common.Money;
import com.trading.common.ReplayClock;
import com.trading.marketdata.DailyBar;
import com.trading.marketdata.FxRates;
import com.trading.marketdata.MarketView;
import com.trading.marketdata.PitDataset;
import com.trading.marketdata.TradingCalendar;
import com.trading.risk.CostModel;
import com.trading.risk.LossGuard;
import com.trading.risk.PortfolioSnapshot;
import com.trading.risk.RiskDecision;
import com.trading.risk.RiskEngine;
import com.trading.strategy.EntryCandidate;
import com.trading.strategy.EntryFilter;
import com.trading.strategy.ExitDecision;
import com.trading.strategy.HeldPosition;
import com.trading.strategy.TradingStrategy;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * 일봉 백테스트 엔진 (설계서 11장).
 * <p>
 * 하루의 순서: [세션 D] 청산 예약 시가 매도 → 보호 stop → 진입 지정가 체결 → 종가 평가 →
 * [D 마감 + decisionLag] 시점 봉인 MarketView로 청산·진입 판단 → 리스크 사이징·예약 → D+1 주문.
 * <p>
 * 전략은 판단 시점의 MarketView만 보고, 체결 시뮬레이션만 해당 세션의 실제 봉을 쓴다.
 * 같은 봉에서 진입 후 손절가에 닿으면 보수적으로 손절로 처리하고 시퀀스 불명으로 집계한다 (8A.1).
 */
public final class BacktestEngine {

    private final PitDataset data;
    private final TradingCalendar calendar;
    private final FxRates fx;

    public BacktestEngine(PitDataset data, TradingCalendar calendar, FxRates fx) {
        this.data = data;
        this.calendar = calendar;
        this.fx = fx;
    }

    public BacktestResult run(TradingStrategy strategy, List<EntryFilter> filters, BacktestConfig cfg) {
        return new Run(strategy, filters, cfg).execute();
    }

    private static final class Position {
        final String symbol;
        final LocalDate entryDate;
        final BigDecimal entryPrice;
        final BigDecimal entryCost;
        long qty;
        BigDecimal stop;
        int holdingSessions;
        boolean exitRequested;
        ExitDecision.Reason exitReason;
        int sessionsSinceExitSignal;
        BigDecimal lastClose;

        Position(String symbol, LocalDate entryDate, BigDecimal entryPrice, BigDecimal entryCost, long qty, BigDecimal stop) {
            this.symbol = symbol;
            this.entryDate = entryDate;
            this.entryPrice = entryPrice;
            this.entryCost = entryCost;
            this.qty = qty;
            this.stop = stop;
            this.lastClose = entryPrice;
        }
    }

    private record PendingEntry(EntryCandidate candidate, RiskDecision decision) {}

    private record Settlement(LocalDate settleDate, BigDecimal amount) {}

    private final class Run {
        final TradingStrategy strategy;
        final List<EntryFilter> filters;
        final BacktestConfig cfg;
        final CostModel costs;
        final RiskEngine risk;
        final LossGuard lossGuard;
        final Hashing.Chain events = new Hashing.Chain();
        final ReplayClock clock;

        final List<Position> positions = new ArrayList<>();
        final List<PendingEntry> pendingEntries = new ArrayList<>();
        final List<Settlement> settlements = new ArrayList<>();
        final List<BacktestTrade> trades = new ArrayList<>();
        final List<NavPoint> nav = new ArrayList<>();
        final SortedMap<String, Integer> rejections = new TreeMap<>();
        BigDecimal cash;
        BigDecimal reservedCash = BigDecimal.ZERO;
        BigDecimal totalCosts = BigDecimal.ZERO;
        BigDecimal benchmarkShares;
        BigDecimal benchmarkCash;
        int signals, entryOrders, filledOrders, partialFills, unfilledOrders, ambiguous, missingBars;

        Run(TradingStrategy strategy, List<EntryFilter> filters, BacktestConfig cfg) {
            this.strategy = strategy;
            this.filters = List.copyOf(filters);
            this.cfg = cfg;
            this.costs = cfg.costs();
            this.risk = new RiskEngine(cfg.riskPolicy(), costs);
            this.lossGuard = new LossGuard(cfg.riskPolicy());
            LocalDate first = firstSession();
            this.cash = Money.scale(cfg.initialCapitalKrw().divide(fx.usdKrw(first), Money.SCALE, RoundingMode.HALF_UP));
            this.clock = new ReplayClock(calendar.sessionOpen(first).minusSeconds(1));
        }

        LocalDate firstSession() {
            LocalDate d = cfg.startDate();
            while (!calendar.isTradingDay(d)) d = d.plusDays(1);
            return d;
        }

        BacktestResult execute() {
            event("CONFIG|" + cfg + "|" + strategy.version() + "|" + data.contentHash());
            LocalDate d = firstSession();
            while (!d.isAfter(cfg.endDate())) {
                Instant decisionTime = calendar.sessionClose(d).plus(cfg.decisionLag());
                clock.advanceTo(decisionTime);
                MarketView view = data.viewAt(clock.now());
                settle(d);
                runSession(d, view);
                BigDecimal navUsd = markToMarket(d, view);
                lossGuard.onSessionClose(navUsd);
                boolean last = calendar.nextTradingDay(d).isAfter(cfg.endDate());
                decide(d, view, navUsd, !last);
                d = calendar.nextTradingDay(d);
            }
            return finish();
        }

        void settle(LocalDate d) {
            Iterator<Settlement> it = settlements.iterator();
            while (it.hasNext()) {
                Settlement s = it.next();
                if (!s.settleDate().isAfter(d)) {
                    cash = cash.add(s.amount());
                    it.remove();
                }
            }
        }

        Optional<DailyBar> sessionBar(MarketView view, String symbol, LocalDate d) {
            return view.latestBar(symbol).filter(b -> b.tradeDate().equals(d));
        }

        void runSession(LocalDate d, MarketView view) {
            // 1. 청산·보호 stop (기존 포지션)
            for (Iterator<Position> it = positions.iterator(); it.hasNext(); ) {
                Position p = it.next();
                Optional<DailyBar> bar = sessionBar(view, p.symbol, d);
                if (bar.isEmpty()) {
                    missingBars++;
                    event(d + "|NO_BAR|" + p.symbol);
                    continue;
                }
                DailyBar b = bar.get();
                if (p.exitRequested && cfg.exitTier() == BacktestConfig.ExitTier.E1_NEXT_OPEN) {
                    BacktestTrade.ExitReason r = p.exitReason == ExitDecision.Reason.MAX_HOLDING
                            ? BacktestTrade.ExitReason.MAX_HOLDING : BacktestTrade.ExitReason.SIGNAL;
                    close(p, d, costs.adverseSell(b.open()), r, false);
                    it.remove();
                    continue;
                }
                if (b.open().compareTo(p.stop) <= 0) {
                    close(p, d, costs.adverseSell(b.open()), stopReason(p, BacktestTrade.ExitReason.STOP_GAP), false);
                    it.remove();
                } else if (b.low().compareTo(p.stop) <= 0) {
                    close(p, d, costs.adverseSell(p.stop), stopReason(p, BacktestTrade.ExitReason.STOP), false);
                    it.remove();
                }
            }

            // 2. 진입 지정가
            BigDecimal participation = cfg.fillModel() == BacktestConfig.FillModel.CONSERVATIVE
                    ? cfg.participationCap().divide(BigDecimal.valueOf(2), 8, RoundingMode.HALF_UP)
                    : cfg.participationCap();
            for (PendingEntry pe : pendingEntries) {
                EntryCandidate c = pe.candidate();
                reservedCash = reservedCash.subtract(pe.decision().reservedCash());
                Optional<DailyBar> bar = sessionBar(view, c.symbol(), d);
                if (bar.isEmpty()) {
                    missingBars++;
                    unfilledOrders++;
                    event(d + "|EXPIRE_NO_BAR|" + c.symbol());
                    continue;
                }
                DailyBar b = bar.get();
                BigDecimal limit = c.limitHigh();
                BigDecimal fillPrice = null;
                if (cfg.fillModel() == BacktestConfig.FillModel.BASE && b.open().compareTo(limit) <= 0) {
                    fillPrice = b.open();
                } else if (b.low().compareTo(limit.subtract(Money.TICK)) <= 0) {
                    fillPrice = cfg.fillModel() == BacktestConfig.FillModel.BASE ? limit.min(b.open()) : limit;
                }
                long maxQty = c.averageVolume().multiply(participation).setScale(0, RoundingMode.FLOOR).longValue();
                long qty = Math.min(pe.decision().quantity(), maxQty);
                if (fillPrice == null || qty <= 0) {
                    unfilledOrders++;
                    event(d + "|EXPIRE|" + c.symbol() + "|" + pe.decision().quantity());
                    continue;
                }
                if (qty < pe.decision().quantity()) partialFills++;
                filledOrders++;
                BigDecimal notional = fillPrice.multiply(BigDecimal.valueOf(qty));
                BigDecimal commission = costs.commission(notional);
                cash = cash.subtract(notional).subtract(commission);
                totalCosts = totalCosts.add(commission);
                Position p = new Position(c.symbol(), d, Money.scale(fillPrice), commission, qty, c.stopPrice());
                event(d + "|BUY|" + c.symbol() + "|" + qty + "|" + Money.scale(fillPrice).toPlainString());
                // 같은 봉 손절: 진입 이후 경로에서 손절가 도달 가능 → 손절 우선 (보수적)
                if (b.low().compareTo(p.stop) <= 0) {
                    ambiguous++;
                    BigDecimal exit = fillPrice.min(p.stop);
                    p.holdingSessions = 1;
                    close(p, d, costs.adverseSell(exit), BacktestTrade.ExitReason.STOP_SAME_BAR, true);
                } else {
                    positions.add(p);
                }
            }
            pendingEntries.clear();
        }

        BacktestTrade.ExitReason stopReason(Position p, BacktestTrade.ExitReason base) {
            // E2에서 끌어올린 stop으로 청산되면 신호 청산으로 집계한다
            if (p.exitRequested) {
                return p.exitReason == ExitDecision.Reason.MAX_HOLDING
                        ? BacktestTrade.ExitReason.MAX_HOLDING : BacktestTrade.ExitReason.SIGNAL;
            }
            return base;
        }

        void close(Position p, LocalDate d, BigDecimal price, BacktestTrade.ExitReason reason, boolean ambiguousSeq) {
            BigDecimal notional = price.multiply(BigDecimal.valueOf(p.qty));
            BigDecimal commission = costs.commission(notional);
            BigDecimal sec = costs.secFee(notional);
            BigDecimal proceeds = notional.subtract(commission).subtract(sec);
            LocalDate settle = d;
            for (int i = 0; i < cfg.settlementDays(); i++) settle = calendar.nextTradingDay(settle);
            settlements.add(new Settlement(settle, proceeds));
            totalCosts = totalCosts.add(commission).add(sec);
            BigDecimal cost = p.entryPrice.multiply(BigDecimal.valueOf(p.qty)).add(p.entryCost);
            BigDecimal pnl = Money.scale(proceeds.subtract(cost));
            int signalLag = p.exitRequested ? p.sessionsSinceExitSignal + 1 : -1;
            trades.add(new BacktestTrade(p.symbol, p.entryDate, p.entryPrice, p.qty, d, Money.scale(price), reason,
                    Math.max(p.holdingSessions, 1), pnl, Money.scale(p.entryCost.add(commission).add(sec)),
                    signalLag, ambiguousSeq));
            event(d + "|SELL|" + p.symbol + "|" + p.qty + "|" + Money.scale(price).toPlainString() + "|" + reason);
        }

        BigDecimal markToMarket(LocalDate d, MarketView view) {
            BigDecimal holdings = BigDecimal.ZERO;
            for (Position p : positions) {
                sessionBar(view, p.symbol, d).ifPresent(b -> p.lastClose = b.close());
                p.holdingSessions++;
                if (p.exitRequested) p.sessionsSinceExitSignal++;
                holdings = holdings.add(p.lastClose.multiply(BigDecimal.valueOf(p.qty)));
            }
            BigDecimal unsettled = settlements.stream().map(Settlement::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal navUsd = Money.scale(cash.add(unsettled).add(holdings));
            BigDecimal exposure = navUsd.signum() == 0 ? BigDecimal.ZERO : holdings.divide(navUsd, 6, RoundingMode.HALF_UP);
            BigDecimal navKrw = navUsd.multiply(fx.usdKrw(d)).setScale(0, RoundingMode.HALF_UP);
            nav.add(new NavPoint(d, navUsd, navKrw, exposure, benchmark(d, view)));
            event(d + "|NAV|" + navUsd.toPlainString());
            return navUsd;
        }

        /** SPY 보유 벤치마크: 첫 세션 시가에 정수 주 매수, 이후 조정 종가로 평가 (배당 재투자 근사). */
        BigDecimal benchmark(LocalDate d, MarketView view) {
            List<DailyBar> adj = view.adjustedBars(cfg.benchmarkSymbol(), 1);
            if (adj.isEmpty() || !adj.get(0).tradeDate().equals(d)) {
                return nav.isEmpty() ? null : nav.get(nav.size() - 1).benchmarkUsd();
            }
            if (benchmarkShares == null) {
                Optional<DailyBar> raw = sessionBar(view, cfg.benchmarkSymbol(), d);
                if (raw.isEmpty()) return null;
                BigDecimal start = Money.scale(cfg.initialCapitalKrw().divide(fx.usdKrw(d), Money.SCALE, RoundingMode.HALF_UP));
                BigDecimal px = raw.get().open();
                BigDecimal shares = start.divide(px.multiply(BigDecimal.ONE.add(costs.commissionRate())), 0, RoundingMode.FLOOR);
                BigDecimal spent = px.multiply(shares);
                benchmarkCash = start.subtract(spent).subtract(costs.commission(spent));
                // 원가격 수량을 조정 종가 단위로 환산해 이후 배당·분할을 반영한다
                benchmarkShares = shares.multiply(raw.get().close()).divide(adj.get(0).close(), 8, RoundingMode.HALF_UP);
            }
            return Money.scale(benchmarkCash.add(benchmarkShares.multiply(adj.get(0).close())));
        }

        void decide(LocalDate d, MarketView view, BigDecimal navUsd, boolean allowNewOrders) {
            // 청산 판단
            List<HeldPosition> held = new ArrayList<>();
            for (Position p : positions) {
                if (!p.exitRequested) {
                    held.add(new HeldPosition(p.symbol, p.qty, p.entryDate, p.entryPrice, p.stop, p.holdingSessions));
                }
            }
            for (ExitDecision x : strategy.evaluateExits(view, held)) {
                for (Position p : positions) {
                    if (p.symbol.equals(x.symbol()) && !p.exitRequested) {
                        p.exitRequested = true;
                        p.exitReason = x.reason();
                        p.sessionsSinceExitSignal = 0;
                        event(d + "|EXIT_SIGNAL|" + p.symbol + "|" + x.reason());
                    }
                }
            }
            if (cfg.exitTier() == BacktestConfig.ExitTier.E2_STOP_RATCHET) {
                for (Position p : positions) {
                    if (p.exitRequested) {
                        BigDecimal ratchet = Money.tickDown(p.lastClose.multiply(BigDecimal.ONE.subtract(cfg.e2RatchetPct())));
                        if (ratchet.compareTo(p.stop) > 0) {
                            p.stop = ratchet;
                            event(d + "|RATCHET|" + p.symbol + "|" + ratchet.toPlainString());
                        }
                    }
                }
            }
            if (!allowNewOrders) return;

            // 진입 판단
            List<EntryCandidate> candidates = strategy.findEntries(view);
            signals += candidates.size();
            Set<String> occupied = new HashSet<>();
            positions.forEach(p -> occupied.add(p.symbol));
            BigDecimal gross = BigDecimal.ZERO;
            BigDecimal openRisk = BigDecimal.ZERO;
            for (Position p : positions) {
                gross = gross.add(p.lastClose.multiply(BigDecimal.valueOf(p.qty)));
                openRisk = openRisk.add(risk.positionRisk(p.qty, p.lastClose, p.stop));
            }
            BigDecimal dailyNewRisk = BigDecimal.ZERO;
            int orders = (int) positions.stream().filter(p -> p.exitRequested).count();
            String block = lossGuard.entryBlockReason();
            for (EntryCandidate c : candidates) {
                Optional<String> veto = Optional.empty();
                for (EntryFilter f : filters) {
                    veto = f.reject(c.symbol(), view.asOf());
                    if (veto.isPresent()) {
                        count("FILTER:" + f.name());
                        event(d + "|VETO|" + c.symbol() + "|" + f.name() + "|" + veto.get());
                        break;
                    }
                }
                if (veto.isPresent()) continue;
                PortfolioSnapshot snap = new PortfolioSnapshot(navUsd, cash.subtract(reservedCash), gross, openRisk,
                        occupied.size(), dailyNewRisk, orders, Set.copyOf(occupied), lossGuard.riskMultiplier(), block);
                RiskDecision rd = risk.evaluateEntry(c, snap);
                event(d + "|RISK|" + c.symbol() + "|" + rd.approved() + "|" + rd.quantity() + "|" + rd.reasons()
                        + "|" + rd.bindingConstraint());
                if (!rd.approved()) {
                    rd.reasons().forEach(this::count);
                    continue;
                }
                entryOrders++;
                orders++;
                pendingEntries.add(new PendingEntry(c, rd));
                reservedCash = reservedCash.add(rd.reservedCash());
                gross = gross.add(rd.reservedCash());
                openRisk = openRisk.add(rd.reservedRisk());
                dailyNewRisk = dailyNewRisk.add(rd.reservedRisk());
                occupied.add(c.symbol());
            }
        }

        void count(String reason) {
            rejections.merge(reason, 1, Integer::sum);
        }

        void event(String line) {
            events.add(line);
        }

        BacktestResult finish() {
            SortedMap<String, BigDecimal> metrics = PerformanceCalculator.compute(nav, trades, totalCosts);
            metrics.put("signals", BigDecimal.valueOf(signals));
            metrics.put("entryOrders", BigDecimal.valueOf(entryOrders));
            metrics.put("filledOrders", BigDecimal.valueOf(filledOrders));
            metrics.put("partialFills", BigDecimal.valueOf(partialFills));
            metrics.put("unfilledOrders", BigDecimal.valueOf(unfilledOrders));
            metrics.put("unfilledRate", entryOrders == 0 ? BigDecimal.ZERO
                    : BigDecimal.valueOf(unfilledOrders).divide(BigDecimal.valueOf(entryOrders), 6, RoundingMode.HALF_UP));
            metrics.put("ambiguousFills", BigDecimal.valueOf(ambiguous));
            metrics.put("missingBars", BigDecimal.valueOf(missingBars));
            metrics.put("pitViolations", BigDecimal.valueOf(data.pitViolations()));
            metrics.put("openPositionsAtEnd", BigDecimal.valueOf(positions.size()));
            return new BacktestResult(cfg, strategy.version(), risk.policy().version(), calendar.version(),
                    data.contentHash(), events.hex(), List.copyOf(nav), List.copyOf(trades), metrics,
                    rejections, positions.size());
        }
    }
}
