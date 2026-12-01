package com.trading.marketdata.persistence;

import com.trading.common.TradingClock;
import com.trading.marketdata.BarValidator;
import com.trading.marketdata.CorporateAction;
import com.trading.marketdata.DailyBar;
import com.trading.marketdata.PitDataset;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.UniverseMembership;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Dataset manifest 생성·재현 (설계서 5.3, 2A.1). manifest는 (제공처, 유니버스, 기간, knowledge cutoff)로
 * 고정되고, revision이 추가 전용이므로 같은 조건으로 다시 조회하면 같은 content hash가 나와야 한다.
 * 재현하지 못하면 그 manifest로 결과를 만들지 않는다.
 */
@Service
public class ManifestService {

    public record CreateRequest(String provider, String universe, LocalDate from, LocalDate to, Instant knowledgeCutoff,
                                List<String> extraSymbols) {}

    public record LoadedManifest(ManifestRow row, PitDataset dataset) {}

    private final MarketDataMapper mapper;
    private final TradingCalendar calendar;
    private final TradingClock clock;

    public ManifestService(MarketDataMapper mapper, TradingCalendar calendar, TradingClock clock) {
        this.mapper = mapper;
        this.calendar = calendar;
        this.clock = clock;
    }

    @Transactional
    public ManifestRow create(CreateRequest req, String fxSource) {
        Instant cutoff = req.knowledgeCutoff() == null ? clock.now() : req.knowledgeCutoff();
        Built built = build(req.provider(), req.universe(), req.from(), req.to(), cutoff, req.extraSymbols());
        if (built.symbols.isEmpty()) throw new IllegalArgumentException("no symbols for universe " + req.universe());
        ManifestRow row = new ManifestRow();
        row.setManifestId(UUID.randomUUID());
        row.setProvider(req.provider());
        row.setUniverse(req.universe());
        row.setFromDate(req.from());
        row.setToDate(req.to());
        row.setKnowledgeCutoff(cutoff);
        row.setCalendarVersion(calendar.version());
        row.setFxSource(fxSource);
        row.setContentHash(built.dataset.contentHash());
        row.setBarRevisionCount(built.barCount);
        row.setQualityExceptions(toJson(built.exceptions));
        mapper.insertManifest(row);
        for (String s : built.symbols) mapper.insertManifestItem(row.getManifestId(), s);
        mapper.audit("system", "CREATE_MANIFEST", row.getManifestId().toString(),
                "{\"contentHash\":\"" + row.getContentHash() + "\",\"bars\":" + built.barCount + "}");
        return row;
    }

    @Transactional(readOnly = true)
    public LoadedManifest load(UUID manifestId) {
        ManifestRow row = mapper.findManifest(manifestId);
        if (row == null) throw new IllegalArgumentException("manifest not found: " + manifestId);
        List<String> items = mapper.manifestSymbols(manifestId);
        Built built = build(row.getProvider(), row.getUniverse(), row.getFromDate(), row.getToDate(),
                row.getKnowledgeCutoff(), items);
        if (!built.dataset.contentHash().equals(row.getContentHash())) {
            throw new IllegalStateException("manifest " + manifestId + " is not reproducible: stored "
                    + row.getContentHash() + " vs rebuilt " + built.dataset.contentHash());
        }
        return new LoadedManifest(row, built.dataset);
    }

    private record Built(PitDataset dataset, List<String> symbols, int barCount, List<String> exceptions) {}

    private Built build(String provider, String universe, LocalDate from, LocalDate to, Instant cutoff, List<String> extra) {
        List<UniverseMembership> members = mapper.memberships(universe, from, to, cutoff);
        Set<String> symbols = new TreeSet<>();
        members.forEach(m -> symbols.add(m.symbol()));
        if (extra != null) extra.forEach(s -> symbols.add(s.toUpperCase()));
        if (symbols.isEmpty()) return new Built(new PitDataset(universe, List.of(), List.of(), members), List.of(), 0, List.of());
        List<String> symList = new ArrayList<>(symbols);
        List<DailyBar> bars = mapper.barRevisions(provider, symList, from, to, cutoff);
        List<CorporateAction> actions = mapper.corporateActions(provider, symList, cutoff);

        // 품질 검증: cutoff 기준 최신 revision 계열로 검사하고 실패 봉을 신호 대상에서 제외한다
        Map<String, DailyBar> latest = new HashMap<>();
        for (DailyBar b : bars) latest.merge(b.symbol() + "|" + b.tradeDate(), b, (x, y) -> x.revision() >= y.revision() ? x : y);
        List<DailyBar> series = new ArrayList<>(latest.values());
        series.sort((a, b) -> a.symbol().equals(b.symbol()) ? a.tradeDate().compareTo(b.tradeDate()) : a.symbol().compareTo(b.symbol()));
        BarValidator validator = new BarValidator(calendar);
        Set<String> excluded = new HashSet<>();
        List<String> exceptions = new ArrayList<>();
        DailyBar prev = null;
        for (DailyBar b : series) {
            Optional<DailyBar> p = prev != null && prev.symbol().equals(b.symbol()) ? Optional.of(prev) : Optional.empty();
            for (BarValidator.Violation v : validator.validate(b, p)) {
                excluded.add(b.symbol() + "|" + b.tradeDate());
                exceptions.add(b.symbol() + "|" + b.tradeDate() + "|" + v.issue());
            }
            prev = b;
        }
        exceptions.sort(String::compareTo);
        return new Built(new PitDataset(universe, bars, actions, members, excluded), symList, bars.size(), exceptions);
    }

    private static String toJson(List<String> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(list.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return sb.append(']').toString();
    }
}
