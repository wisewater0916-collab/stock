package com.trading.marketdata;

import com.trading.common.Hashing;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * 고정된 dataset manifest의 메모리 사본 (설계서 5.3). 백테스트는 이 객체에서 {@link #viewAt(Instant)}로
 * 시점 봉인 MarketView를 얻는다. DB 적재본은 {@code DailyBarRepository}에서 같은 규칙(SQL)으로 조회한다.
 */
public final class PitDataset {

    private final String universeName;
    private final Map<String, NavigableMap<LocalDate, List<DailyBar>>> bars = new HashMap<>();
    private final Map<String, List<CorporateAction>> actions = new HashMap<>();
    private final List<UniverseMembership> memberships;
    private final String contentHash;
    private final Set<String> qualityExcluded;
    private final AtomicLong pitViolations = new AtomicLong();

    public PitDataset(String universeName, List<DailyBar> barRevisions, List<CorporateAction> corporateActions,
                      List<UniverseMembership> memberships) {
        this(universeName, barRevisions, corporateActions, memberships, Set.of());
    }

    /**
     * @param qualityExcluded 품질 검증 실패 "symbol|tradeDate" 목록. 해당 봉이 최신인 시점에는 유니버스에서 제외한다 (5.1).
     */
    public PitDataset(String universeName, List<DailyBar> barRevisions, List<CorporateAction> corporateActions,
                      List<UniverseMembership> memberships, Set<String> qualityExcluded) {
        this.universeName = universeName;
        this.qualityExcluded = Set.copyOf(qualityExcluded);
        for (DailyBar b : barRevisions) {
            bars.computeIfAbsent(b.symbol(), k -> new TreeMap<>())
                    .computeIfAbsent(b.tradeDate(), k -> new ArrayList<>()).add(b);
        }
        bars.values().forEach(m -> m.values().forEach(l -> l.sort(Comparator.comparingInt(DailyBar::revision))));
        for (CorporateAction a : corporateActions) {
            actions.computeIfAbsent(a.symbol(), k -> new ArrayList<>()).add(a);
        }
        this.memberships = List.copyOf(memberships);
        this.contentHash = computeHash(barRevisions, corporateActions, memberships);
    }

    /** manifest 내용 해시: 모든 revision을 정렬한 정규 문자열의 SHA-256. */
    private static String computeHash(List<DailyBar> b, List<CorporateAction> a, List<UniverseMembership> m) {
        Hashing.Chain chain = new Hashing.Chain();
        b.stream().map(DailyBar::canonical).sorted().forEach(chain::add);
        a.stream().map(Object::toString).sorted().forEach(chain::add);
        m.stream().map(Object::toString).sorted().forEach(chain::add);
        return chain.hex();
    }

    public String contentHash() {
        return contentHash;
    }

    public Set<String> symbols() {
        return Collections.unmodifiableSet(bars.keySet());
    }

    /** 봉인 시점 이후 데이터 접근 시도(=버그) 횟수. 시점 감사 지표로 보고하며 0이어야 한다. */
    public long pitViolations() {
        return pitViolations.get();
    }

    public MarketView viewAt(Instant asOf) {
        return new View(asOf);
    }

    private final class View implements MarketView {
        private final Instant asOf;
        private final LocalDate asOfDate;

        View(Instant asOf) {
            this.asOf = asOf;
            this.asOfDate = asOf.atZone(TradingCalendar.NEW_YORK).toLocalDate();
        }

        @Override
        public String manifestId() {
            return contentHash;
        }

        @Override
        public Instant asOf() {
            return asOf;
        }

        @Override
        public List<DailyBar> dailyBars(String symbol, int lookback) {
            NavigableMap<LocalDate, List<DailyBar>> series = bars.get(symbol);
            if (series == null || lookback <= 0) return List.of();
            List<DailyBar> out = new ArrayList<>(lookback);
            for (List<DailyBar> revisions : series.headMap(asOfDate, true).descendingMap().values()) {
                DailyBar known = null;
                for (DailyBar r : revisions) {
                    if (!r.availableAt().isAfter(asOf)) known = r; // 오름차순: 마지막으로 알려진 revision
                }
                if (known != null) {
                    out.add(known);
                    if (out.size() == lookback) break;
                }
            }
            Collections.reverse(out);
            for (DailyBar b : out) {
                if (b.availableAt().isAfter(asOf)) pitViolations.incrementAndGet();
            }
            return out;
        }

        @Override
        public List<DailyBar> adjustedBars(String symbol, int lookback) {
            List<DailyBar> raw = dailyBars(symbol, lookback);
            List<CorporateAction> known = actions.getOrDefault(symbol, List.of()).stream()
                    .filter(a -> !a.availableAt().isAfter(asOf) && !a.exDate().isAfter(asOfDate))
                    .collect(Collectors.toMap(a -> a.exDate() + "|" + a.type(), a -> a,
                            (x, y) -> x.revision() >= y.revision() ? x : y))
                    .values().stream().toList();
            return AdjustedSeries.adjust(raw, known);
        }

        @Override
        public Set<String> universe() {
            Set<String> out = new TreeSet<>();
            for (UniverseMembership m : memberships) {
                if (m.universe().equals(universeName) && m.memberOn(asOfDate, asOf)) out.add(m.symbol());
            }
            if (!qualityExcluded.isEmpty()) {
                out.removeIf(sym -> latestBar(sym)
                        .map(b -> qualityExcluded.contains(sym + "|" + b.tradeDate())).orElse(false));
            }
            return out;
        }
    }
}
