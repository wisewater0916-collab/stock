package com.trading.marketdata.feed.eodhd;

import com.trading.common.TradingClock;
import com.trading.marketdata.CorporateAction;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.UniverseMembership;
import com.trading.marketdata.feed.SessionDataFeed;
import com.trading.marketdata.persistence.MarketDataImportService;
import com.trading.marketdata.persistence.MarketDataImportService.ActionRecord;
import com.trading.marketdata.persistence.MarketDataImportService.BarRecord;
import com.trading.marketdata.persistence.MarketDataImportService.ImportResult;
import com.trading.marketdata.persistence.MarketDataMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * EODHD 수집 (D009).
 * <pre>
 * 운영(매 세션 마감 후)  분할·배당(그날 전체) → 그 세션 일봉(편입 종목 + 필수 종목) → 직전 N세션 재확인(정정 감지)
 * 백필(연구용)           종목마다 분할·배당 이력 → 기간 일봉. available_at은 "마감 + 가정 지연"(ASSUMED_LAG)
 * </pre>
 * EODHD volume은 분할이 반영돼 있으므로, 알려진 분할로 되돌려 원 거래량으로 저장한다
 * (저장은 원가격·원 거래량, 조정은 AdjustedSeries가 시점에 알려진 기업행위로 한다).
 */
public class EodhdFeedService implements SessionDataFeed {

    private static final Logger log = LoggerFactory.getLogger(EodhdFeedService.class);

    public record BackfillSymbolResult(String symbol, int bars, int inserted, int unchanged, int rejected,
                                       int actionsInserted, String error) {}

    private final EodhdClient client;
    private final MarketDataImportService importer;
    private final MarketDataMapper mapper;
    private final TradingCalendar calendar;
    private final TradingClock clock;
    private final EodhdProperties props;

    public EodhdFeedService(EodhdClient client, MarketDataImportService importer, MarketDataMapper mapper,
                            TradingCalendar calendar, TradingClock clock, EodhdProperties props) {
        this.client = client;
        this.importer = importer;
        this.mapper = mapper;
        this.calendar = calendar;
        this.clock = clock;
        this.props = props;
    }

    @Override
    public String provider() {
        return props.provider();
    }

    @Override
    public boolean autoSyncEnabled() {
        return props.autoSync();
    }

    // ------------------------------------------------------------------ 운영

    @Override
    public SyncResult syncSession(LocalDate session, String universe, Collection<String> required) {
        if (!calendar.isTradingDay(session)) throw new IllegalArgumentException(session + " is not a trading day");
        Instant now = clock.now();
        if (now.isBefore(calendar.sessionClose(session))) {
            throw new NotReadyException("session " + session + " has not closed yet");
        }
        Set<String> requiredSet = normalize(required);
        Set<String> symbols = new TreeSet<>(requiredSet);
        symbols.addAll(activeMembers(universe, session, now));

        // 1. 기업행위 먼저 (같은 날 분할이면 거래량 되돌리기에 필요하다). 최초 수신 시각을 available_at으로 쓴다
        int actions = importBulkActions(session, symbols, now);

        // 2. 세션 일봉
        EodhdClient.Fetched<EodhdClient.EodRow> fetched = client.bulkEod(session, symbols);
        List<EodhdClient.EodRow> rows = fetched.records().stream()
                .filter(r -> r.date().equals(session) && symbols.contains(r.symbol())).toList();
        Set<String> received = new HashSet<>();
        rows.forEach(r -> received.add(r.symbol()));
        List<String> missing = symbols.stream().filter(s -> !received.contains(s)).toList();
        if (rows.isEmpty()) {
            throw new NotReadyException("EODHD has no bars for " + session + " yet (" + fetched.records().size()
                    + " rows for other dates)");
        }
        ImportResult r = importer.importBarRecords(provider(), fetched.requestRef(), "application/json;eodhd-bulk-eod",
                fetched.body(), toRecords(rows), MarketDataImportService.Mode.OPERATIONAL);

        // 3. 준비 판정: 필수 종목이 모두 있고 받은 비율이 기준 이상이어야 계획에 쓴다
        List<String> missingRequired = missing.stream().filter(requiredSet::contains).toList();
        BigDecimal coverage = BigDecimal.valueOf(received.size())
                .divide(BigDecimal.valueOf(symbols.size()), 4, RoundingMode.HALF_UP);
        if (!missingRequired.isEmpty() || coverage.compareTo(props.minCoverage()) < 0) {
            throw new NotReadyException("session " + session + " incomplete: received " + received.size() + "/"
                    + symbols.size() + ", missing required " + missingRequired);
        }

        // 4. 직전 세션 재확인 (EODHD는 정정 시 덮어쓰고 이력을 주지 않는다 → 바뀐 값은 새 revision)
        int revalidated = 0, corrections = 0;
        LocalDate d = session;
        for (int i = 0; i < props.revalidateSessions(); i++) {
            d = calendar.previousTradingDay(d);
            try {
                EodhdClient.Fetched<EodhdClient.EodRow> past = client.bulkEod(d, symbols);
                LocalDate day = d;
                List<EodhdClient.EodRow> pastRows = past.records().stream()
                        .filter(x -> x.date().equals(day) && symbols.contains(x.symbol())).toList();
                ImportResult pr = importer.importBarRecords(provider(), past.requestRef(),
                        "application/json;eodhd-bulk-eod", past.body(), toRecords(pastRows),
                        MarketDataImportService.Mode.OPERATIONAL);
                corrections += pr.inserted();
                revalidated++;
                if (pr.inserted() > 0) {
                    log.warn("EODHD corrections detected for {}: {} bar revisions added", d, pr.inserted());
                }
            } catch (RuntimeException e) {
                // 재확인 실패는 오늘 계획을 막지 않는다 (다음 날 다시 확인한다)
                log.warn("EODHD revalidation of {} failed: {}", d, e.getMessage());
            }
        }
        if (!r.rejected().isEmpty()) log.warn("EODHD {} rejected bars: {}", session, r.rejected());
        return new SyncResult(session, symbols.size(), received.size(), r.inserted(), r.unchanged(),
                r.rejected().size(), actions, missing, revalidated, corrections);
    }

    private int importBulkActions(LocalDate session, Set<String> symbols, Instant now) {
        int inserted = 0;
        EodhdClient.Fetched<EodhdClient.SplitRow> splits = client.bulkSplits(session);
        List<ActionRecord> splitRecords = new ArrayList<>();
        for (EodhdClient.SplitRow s : splits.records()) {
            if (symbols.contains(s.symbol())) {
                splitRecords.add(new ActionRecord(s.symbol(), s.exDate(), CorporateAction.Type.SPLIT, s.ratio(), now));
            }
        }
        inserted += importer.importActionRecords(provider(), splits.requestRef(), "application/json;eodhd-bulk-splits",
                splits.body(), splitRecords).inserted();

        EodhdClient.Fetched<EodhdClient.DividendRow> divs = client.bulkDividends(session);
        List<ActionRecord> divRecords = new ArrayList<>();
        for (EodhdClient.DividendRow dv : divs.records()) {
            if (symbols.contains(dv.symbol()) && "USD".equalsIgnoreCase(dv.currency()) && dv.amount().signum() > 0) {
                divRecords.add(new ActionRecord(dv.symbol(), dv.exDate(), CorporateAction.Type.CASH_DIVIDEND,
                        dv.amount(), now));
            }
        }
        inserted += importer.importActionRecords(provider(), divs.requestRef(), "application/json;eodhd-bulk-dividends",
                divs.body(), divRecords).inserted();
        return inserted;
    }

    private Set<String> activeMembers(String universe, LocalDate session, Instant now) {
        Set<String> out = new TreeSet<>();
        if (universe == null || universe.isBlank()) return out;
        for (UniverseMembership m : mapper.memberships(universe, session, session, now)) {
            if (m.memberOn(session, now)) out.add(m.symbol());
        }
        return out;
    }

    // ------------------------------------------------------------------ 백필

    /**
     * 한 종목의 과거 데이터를 받는다. 분할·배당은 배당락일(첫 거래일) 개장 시각에 알려졌다고 본다
     * (실제 발표는 더 이르므로 미래 정보가 섞이지 않는 보수적 가정). 다시 돌려도 안전하다.
     */
    public BackfillSymbolResult backfillSymbol(String symbol, LocalDate from, LocalDate to) {
        String sym = symbol.trim().toUpperCase();
        int actions = 0;
        try {
            EodhdClient.Fetched<EodhdClient.SplitRow> splits = client.splits(sym);
            List<ActionRecord> recs = new ArrayList<>();
            for (EodhdClient.SplitRow s : splits.records()) {
                recs.add(new ActionRecord(sym, s.exDate(), CorporateAction.Type.SPLIT, s.ratio(), knownBy(s.exDate())));
            }
            actions += importer.importActionRecords(provider(), splits.requestRef(), "application/json;eodhd-splits",
                    splits.body(), recs).inserted();

            EodhdClient.Fetched<EodhdClient.DividendRow> divs = client.dividends(sym, from);
            List<ActionRecord> drecs = new ArrayList<>();
            for (EodhdClient.DividendRow dv : divs.records()) {
                if (!"USD".equalsIgnoreCase(dv.currency()) || dv.amount().signum() <= 0) continue;
                drecs.add(new ActionRecord(sym, dv.exDate(), CorporateAction.Type.CASH_DIVIDEND, dv.amount(),
                        knownBy(dv.exDate())));
            }
            actions += importer.importActionRecords(provider(), divs.requestRef(), "application/json;eodhd-dividends",
                    divs.body(), drecs).inserted();

            EodhdClient.Fetched<EodhdClient.EodRow> bars = client.eod(sym, from, to);
            List<EodhdClient.EodRow> rows = bars.records().stream()
                    .filter(r -> !r.date().isBefore(from) && !r.date().isAfter(to)).toList();
            if (rows.isEmpty()) {
                return new BackfillSymbolResult(sym, 0, 0, 0, 0, actions, "no bars returned");
            }
            ImportResult r = importer.importBarRecords(provider(), bars.requestRef(), "application/json;eodhd-eod",
                    bars.body(), toRecords(rows), MarketDataImportService.Mode.RESEARCH_BACKFILL);
            return new BackfillSymbolResult(sym, rows.size(), r.inserted(), r.unchanged(), r.rejected().size(), actions,
                    r.duplicatePayload() ? "identical payload already imported" : null);
        } catch (RuntimeException e) {
            log.warn("EODHD backfill {} failed: {}", sym, e.getMessage());
            return new BackfillSymbolResult(sym, 0, 0, 0, 0, actions, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** 기준일이 휴장일이면 다음 거래일 개장. */
    private Instant knownBy(LocalDate exDate) {
        LocalDate d = calendar.isTradingDay(exDate) ? exDate : calendar.nextTradingDay(exDate);
        return calendar.sessionOpen(d);
    }

    // ------------------------------------------------------------------ 공통

    /** EODHD 거래량(분할 반영)을 원 거래량으로: 그 날짜 이후 분할 비율의 곱으로 나눈다. */
    List<BarRecord> toRecords(List<EodhdClient.EodRow> rows) {
        if (rows.isEmpty()) return List.of();
        List<String> symbols = rows.stream().map(EodhdClient.EodRow::symbol).distinct().toList();
        Map<String, List<CorporateAction>> splits = new HashMap<>();
        for (CorporateAction a : mapper.latestSplits(provider(), symbols)) {
            splits.computeIfAbsent(a.symbol(), k -> new ArrayList<>()).add(a);
        }
        List<BarRecord> out = new ArrayList<>(rows.size());
        for (EodhdClient.EodRow r : rows) {
            BigDecimal factor = BigDecimal.ONE;
            for (CorporateAction a : splits.getOrDefault(r.symbol(), List.of())) {
                if (a.exDate().isAfter(r.date())) factor = factor.multiply(a.value());
            }
            long volume = factor.compareTo(BigDecimal.ONE) == 0 ? r.volume()
                    : BigDecimal.valueOf(r.volume()).divide(factor, 0, RoundingMode.HALF_UP).longValue();
            out.add(new BarRecord(r.symbol(), r.date(), r.open(), r.high(), r.low(), r.close(), volume, null));
        }
        return out;
    }

    private static Set<String> normalize(Collection<String> symbols) {
        Set<String> out = new TreeSet<>();
        if (symbols != null) symbols.forEach(s -> out.add(s.trim().toUpperCase()));
        return out;
    }
}
