package com.trading.operations;

import com.trading.common.TradingClock;
import com.trading.execution.AccountService;
import com.trading.execution.InboxService;
import com.trading.execution.NavService;
import com.trading.execution.PlanService;
import com.trading.execution.PortfolioQuery;
import com.trading.execution.ProtectionService;
import com.trading.execution.ReconciliationService;
import com.trading.executiongateway.ExecutionGateway;
import com.trading.executiongateway.PaperSessionRunner;
import com.trading.marketdata.MarketView;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.feed.SessionDataFeed;
import com.trading.marketdata.persistence.ManifestRow;
import com.trading.marketdata.persistence.ManifestService;
import com.trading.risk.CostModel;
import com.trading.risk.RiskEngine;
import com.trading.risk.RiskPolicy;
import com.trading.strategy.TradingStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * PAPER 일일 운영 (설계서 3장 운영 일과, 16장 작업). 시각은 뉴욕 거래 캘린더로 정한다 (휴장·조기 폐장·서머타임 반영).
 * <pre>
 * 마감 + 데이터 지연 후  POST_CLOSE(S): [PaperBroker 세션 체결] → 이벤트 동기화 → 대사 → NAV·손실 한도 → 다음 세션 계획
 * 승인 창                 사용자가 계획 revision을 승인 (승인 마감 = 개장 90분 전)
 * 개장 60분 전 ~ 15분 전   PRE_OPEN(N): 이벤트 동기화 → 승인 계획 예약 → 보호 갱신 → Gateway 제출 → coverage 확인
 * 개장 15분 전 이후        PRE_OPEN을 못 했으면 늦게 제출하지 않는다 (SKIPPED_LATE, 보유가 있으면 신규 진입 정지)
 * </pre>
 * {@link #tick()}은 몇 분마다 불러도 된다. 같은 작업·계좌·세션은 한 번만 성공한다.
 */
public class DailyOperationsService {

    public static final String POST_CLOSE = "POST_CLOSE";
    public static final String PRE_OPEN = "PRE_OPEN";
    public static final String PRE_OPEN_MISSED = "PRE_OPEN_MISSED";

    private static final Logger log = LoggerFactory.getLogger(DailyOperationsService.class);

    private final OpsProperties props;
    private final TradingClock clock;
    private final TradingCalendar calendar;
    private final JobRunService jobs;
    private final AccountService accounts;
    private final PortfolioQuery portfolio;
    private final PlanService plans;
    private final ProtectionService protection;
    private final NavService nav;
    private final ReconciliationService recon;
    private final ManifestService manifests;
    private final ExecutionGateway gateway;
    private final PaperSessionRunner paperSession; // 내부 모의 브로커일 때만 (세션 체결을 일봉으로 돌린다)
    private final Duration dataLag;
    private final String fxSource;
    private final TradingStrategy strategy;
    private final SessionDataFeed dataFeed;
    private final RiskEngine risk = new RiskEngine(RiskPolicy.defaults(), CostModel.defaults());

    public DailyOperationsService(OpsProperties props, TradingClock clock, TradingCalendar calendar, JobRunService jobs,
                                  AccountService accounts, PortfolioQuery portfolio, PlanService plans,
                                  ProtectionService protection, NavService nav, ReconciliationService recon,
                                  ManifestService manifests, ExecutionGateway gateway,
                                  PaperSessionRunner paperSession, Duration dataLag, String fxSource,
                                  TradingStrategy strategy) {
        this(props, clock, calendar, jobs, accounts, portfolio, plans, protection, nav, recon, manifests, gateway,
                paperSession, dataLag, fxSource, strategy, null);
    }

    /** @param dataFeed 제공처 자동 수집기 (없으면 일봉은 CSV로 수동 적재해야 한다) */
    public DailyOperationsService(OpsProperties props, TradingClock clock, TradingCalendar calendar, JobRunService jobs,
                                  AccountService accounts, PortfolioQuery portfolio, PlanService plans,
                                  ProtectionService protection, NavService nav, ReconciliationService recon,
                                  ManifestService manifests, ExecutionGateway gateway,
                                  PaperSessionRunner paperSession, Duration dataLag, String fxSource,
                                  TradingStrategy strategy, SessionDataFeed dataFeed) {
        this.dataFeed = dataFeed;
        this.strategy = strategy;
        this.fxSource = fxSource;
        this.props = props;
        this.clock = clock;
        this.calendar = calendar;
        this.jobs = jobs;
        this.accounts = accounts;
        this.portfolio = portfolio;
        this.plans = plans;
        this.protection = protection;
        this.nav = nav;
        this.recon = recon;
        this.manifests = manifests;
        this.gateway = gateway;
        this.paperSession = paperSession;
        this.dataLag = dataLag;
    }

    /** 기본 PAPER 계좌가 없으면 만든다. */
    public void ensureAccount() {
        if (!accounts.paperAccountIds().contains(props.accountId())) {
            accounts.createPaperAccount(props.accountId(), props.initialCashUsd());
            log.info("created PAPER account {} with {} USD", props.accountId(), props.initialCashUsd());
        }
    }

    /** 지금 할 일이 있으면 한다. */
    public void tick() {
        ensureAccount();
        Instant now = clock.now();
        LocalDate today = now.atZone(TradingCalendar.NEW_YORK).toLocalDate();
        // PaperBroker는 프로세스당 한 계좌만 흉내 낸다. 운영 대상은 설정한 계좌 하나
        for (String account : List.of(props.accountId())) {
            // 1. 마지막으로 끝난 세션의 마감 작업 (데이터 작업은 안전하게 다시 돌릴 수 있다)
            LocalDate closed = lastClosedSession(now, today);
            jobs.run(POST_CLOSE, key(POST_CLOSE, account, closed), steps -> postClose(account, closed, steps));

            // 2. 개장 전 작업: 창 안에서만. 창이 지났는데 안 했으면 늦게 하지 않는다
            if (calendar.isTradingDay(today)) {
                Instant open = calendar.sessionOpen(today);
                Instant start = open.minus(Duration.ofMinutes(props.preOpenLeadMinutes()));
                Instant cutoff = open.minus(PlanService.SUBMIT_CUTOFF);
                String k = key(PRE_OPEN, account, today);
                if (!now.isBefore(start) && now.isBefore(cutoff)) {
                    jobs.run(PRE_OPEN, k, steps -> preOpen(account, today, steps));
                } else if (!now.isBefore(cutoff) && !jobs.isDone(k)) {
                    missedPreOpen(account, today, k);
                }
            }
        }
    }

    /** 마감 + 데이터 지연이 지난 가장 최근 세션. */
    LocalDate lastClosedSession(Instant now, LocalDate today) {
        LocalDate d = calendar.isTradingDay(today) ? today : calendar.previousTradingDay(today);
        while (now.isBefore(calendar.sessionClose(d).plus(dataLag))) d = calendar.previousTradingDay(d);
        return d;
    }

    void postClose(String account, LocalDate session, JobRunService.Steps steps) throws Exception {
        if (dataFeed != null) {
            steps.step("market-data", () -> {
                Set<String> required = new TreeSet<>(props.extraSymbols());
                portfolio.positions(account).forEach(p -> required.add(p.symbol()));
                try {
                    SessionDataFeed.SyncResult r = dataFeed.syncSession(session, props.universe(), required);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("provider", dataFeed.provider());
                    m.put("requested", r.requested());
                    m.put("received", r.received());
                    m.put("inserted", r.barsInserted());
                    m.put("unchanged", r.barsUnchanged());
                    m.put("rejected", r.barsRejected());
                    m.put("actions", r.actionsInserted());
                    m.put("missing", r.missing().size() > 20 ? r.missing().subList(0, 20) : r.missing());
                    m.put("corrections", r.correctionsInserted());
                    return m;
                } catch (SessionDataFeed.NotReadyException e) {
                    throw new JobRunService.DataNotReadyException(e.getMessage());
                }
            });
        }
        if (paperSession != null) {
            steps.step("paper-session", () -> {
                try {
                    return Map.of("symbols", paperSession.runSession(session));
                } catch (PaperSessionRunner.SessionBarsMissingException e) {
                    throw new JobRunService.DataNotReadyException(e.getMessage());
                }
            });
        }
        steps.step("sync", () -> {
            InboxService.ApplyResult r = recon.sync(account, gateway);
            return Map.of("stored", r.stored(), "duplicates", r.duplicates(), "fills", r.fillsApplied(), "external", r.external());
        });
        steps.step("reconcile", () -> {
            ReconciliationService.Result r = recon.reconcile(account, gateway);
            return Map.of("matched", r.matched(), "differences", r.differences(), "unresolvedLeft", r.unresolvedLeft());
        });
        MarketView view = decisionView(account, session);
        steps.step("nav", () -> {
            NavService.NavResult r = nav.recordClose(account, session, view);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("nav", r.nav().toPlainString());
            m.put("drawdown", r.drawdown().toPlainString());
            m.put("stage", r.stage().name());
            m.put("entryBlock", String.valueOf(r.entryBlock()));
            m.put("riskMultiplier", r.riskMultiplier().toPlainString());
            m.put("unpriced", r.unpriced());
            return m;
        });
        LocalDate next = calendar.nextTradingDay(session);
        if (!clock.now().isBefore(calendar.sessionOpen(next).minus(PlanService.APPROVAL_CUTOFF))) {
            steps.skip("plan", Map.of("reason", "approval window for " + next + " already closed"));
            return;
        }
        steps.step("plan", () -> {
            PlanService.Plan p = plans.createPlan(account, next, strategy, List.of(), view, risk);
            log.info("PLAN_READY account={} session={} revision={} items={} hash={} (approve before {})", account, next,
                    p.revision(), p.items().size(), p.contentHash(), p.expiresAt());
            return Map.of("planId", p.planId().toString(), "revision", p.revision(), "items", p.items().size(),
                    "contentHash", p.contentHash(), "expiresAt", p.expiresAt().toString());
        });
    }

    void preOpen(String account, LocalDate session, JobRunService.Steps steps) throws Exception {
        steps.step("sync", () -> Map.of("fills", recon.sync(account, gateway).fillsApplied()));
        MarketView view = decisionView(account, calendar.previousTradingDay(session));
        UUID planId = plans.approvedPlanId(account, session);
        if (planId == null) {
            steps.skip("reserve", Map.of("reason", "no approved plan"));
        } else {
            steps.step("reserve", () -> {
                try {
                    PlanService.ReserveResult r = plans.reserve(planId, view, risk);
                    return Map.of("planId", planId.toString(), "intents", r.intents().size(), "skipped", r.skipped(),
                            "ratcheted", r.ratcheted());
                } catch (IllegalStateException e) {
                    // 권한 상태·해시·창 문제는 재시도로 풀리지 않는다. 기록하고 보호 갱신은 계속한다
                    return Map.of("planId", planId.toString(), "rejected", e.getMessage());
                }
            });
        }
        steps.step("protection", () -> {
            ProtectionService.RenewResult r = protection.renew(account, session, view);
            return Map.of("intents", r.intents().size(), "skipped", r.skipped());
        });
        steps.step("dispatch", () -> {
            ExecutionGateway.DispatchResult r = gateway.dispatch(account);
            return Map.of("sent", r.sent(), "acknowledged", r.acknowledged(), "rejected", r.rejected(),
                    "unresolved", r.unresolved(), "voided", r.voided());
        });
        steps.step("coverage", () -> {
            ProtectionService.Coverage c = protection.checkCoverage(account, session);
            if (!c.complete()) log.error("SEV-1 protection coverage incomplete account={} session={} {}", account, session, c.uncovered());
            return Map.of("covered", c.covered(), "uncovered", c.uncovered());
        });
        accounts.clearHalt(account, PRE_OPEN_MISSED, "ops");
    }

    private void missedPreOpen(String account, LocalDate session, String key) {
        if (!jobs.skipLate(PRE_OPEN, key, "pre-open window missed; no late submission")) return;
        boolean exposed = !portfolio.positions(account).isEmpty();
        if (exposed) accounts.haltEntries(account, PRE_OPEN_MISSED, "ops");
        log.error("SEV-2 pre-open job missed account={} session={} exposed={} (operator review)", account, session, exposed);
    }

    /** 판단 시점(now)에 알려진 데이터로 manifest를 만들어 봉인한 뒤 view를 연다 (계획 내용에 manifest id가 들어간다). */
    private MarketView decisionView(String account, LocalDate through) {
        Instant now = clock.now();
        Set<String> extra = new TreeSet<>(props.extraSymbols());
        portfolio.positions(account).forEach(p -> extra.add(p.symbol()));
        ManifestRow row;
        try {
            row = manifests.create(new ManifestService.CreateRequest(props.provider(), props.universe(),
                through.minusDays(props.lookbackDays()), through, now, new ArrayList<>(extra)), fxSource);
        } catch (IllegalArgumentException e) {
            throw new JobRunService.DataNotReadyException("no market data: " + e.getMessage());
        }
        return manifests.load(row.getManifestId()).dataset().viewAt(now);
    }

    static String key(String job, String account, LocalDate session) {
        return job + ":" + account + ":" + session;
    }
}
