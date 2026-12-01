package com.trading.marketdata.persistence;

import com.trading.common.Hashing;
import com.trading.common.TradingClock;
import com.trading.marketdata.BarValidator;
import com.trading.marketdata.CorporateAction;
import com.trading.marketdata.DailyBar;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.UniverseMembership;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * CSV 적재 (데이터 제공처는 Phase 0에서 확정하므로 제공처 중립 CSV로 시작한다).
 * 원본을 해시와 함께 불변 저장하고, 값이 바뀐 행만 새 revision으로 추가한다 (설계서 5.1).
 */
@Service
public class MarketDataImportService {

    /**
     * RESEARCH_BACKFILL: 과거 연구용. published_at이 없으면 "장 마감 + 가정 지연"을 available_at으로 쓰고 ASSUMED_LAG로 표시.
     * OPERATIONAL: 운영 수집. published_at이 없으면 시스템 최초 수신 시각(FIRST_SEEN).
     */
    public enum Mode { RESEARCH_BACKFILL, OPERATIONAL }

    public record ImportResult(Long payloadId, boolean duplicatePayload, int rowsRead, int inserted, int unchanged,
                               List<String> rejected, List<String> warnings) {}

    private final MarketDataMapper mapper;
    private final TradingCalendar calendar;
    private final TradingClock clock;
    private final Duration assumedLag;

    public MarketDataImportService(MarketDataMapper mapper, TradingCalendar calendar, TradingClock clock,
                                   org.springframework.core.env.Environment env) {
        this.mapper = mapper;
        this.calendar = calendar;
        this.clock = clock;
        this.assumedLag = Duration.parse(env.getProperty("trading.data.assumed-availability-lag", "PT2H"));
    }

    private Optional<Long> storePayload(String provider, String requestRef, String contentType, byte[] body) {
        String hash = Hashing.sha256(body);
        if (mapper.findPayloadByHash(provider, hash) != null) return Optional.empty();
        RawPayloadRow row = new RawPayloadRow();
        row.setProvider(provider);
        row.setRequestRef(requestRef);
        row.setContentType(contentType);
        row.setContentHash(hash);
        row.setBody(body);
        mapper.insertPayload(row);
        return Optional.of(row.getPayloadId());
    }

    /** CSV: symbol,date,open,high,low,close,volume[,published_at(ISO-8601)] */
    @Transactional
    public ImportResult importDailyBars(String provider, String requestRef, byte[] csv, Mode mode) {
        Optional<Long> payload = storePayload(provider, requestRef, "text/csv;daily-bars", csv);
        if (payload.isEmpty()) {
            return new ImportResult(null, true, 0, 0, 0, List.of(), List.of("identical payload already imported"));
        }
        List<String[]> rows = parse(csv, 7);
        List<String> rejected = new ArrayList<>(), warnings = new ArrayList<>();
        int inserted = 0, unchanged = 0;
        BarValidator validator = new BarValidator(calendar);
        Map<String, DailyBar> previousBySymbol = new HashMap<>();
        rows.sort(Comparator.<String[], String>comparing(r -> r[0]).thenComparing(r -> r[1]));
        Instant now = clock.now();
        for (String[] r : rows) {
            String symbol = r[0].trim().toUpperCase();
            try {
                LocalDate date = LocalDate.parse(r[1].trim());
                Instant published = r.length > 7 && !r[7].isBlank() ? Instant.parse(r[7].trim()) : null;
                Instant close = calendar.sessionClose(date);
                String basis;
                Instant available;
                if (published != null) {
                    basis = "PROVIDER_PUBLISHED";
                    available = published;
                } else if (mode == Mode.RESEARCH_BACKFILL) {
                    basis = "ASSUMED_LAG";
                    available = close.plus(assumedLag);
                } else {
                    basis = "FIRST_SEEN";
                    available = now;
                }
                if (available.isBefore(close)) available = close; // 장 마감 전에는 일봉이 존재할 수 없다
                DailyBar candidate = new DailyBar(symbol, date, dec(r[2]), dec(r[3]), dec(r[4]), dec(r[5]),
                        Long.parseLong(r[6].trim()), available, 1);
                List<BarValidator.Violation> v = validator.validate(candidate,
                        Optional.ofNullable(previousBySymbol.get(symbol)));
                boolean hard = v.stream().anyMatch(x -> x.issue() == BarValidator.Issue.NON_POSITIVE_PRICE
                        || x.issue() == BarValidator.Issue.OHLC_INCONSISTENT
                        || x.issue() == BarValidator.Issue.NON_TRADING_DAY);
                if (hard) {
                    rejected.add(symbol + "|" + date + "|" + v);
                    continue;
                }
                v.forEach(x -> warnings.add(x.symbol() + "|" + x.tradeDate() + "|" + x.issue() + "|" + x.detail()));
                previousBySymbol.put(symbol, candidate);

                DailyBar latest = mapper.latestBarRevision(provider, symbol, date);
                if (latest != null && sameValues(latest, candidate)) {
                    unchanged++;
                    continue;
                }
                int revision = latest == null ? 1 : latest.revision() + 1;
                if (latest != null && !latest.availableAt().isBefore(available)) {
                    // 정정 revision은 기존 revision보다 늦게 알려진 것이어야 한다
                    available = now.isAfter(latest.availableAt()) ? now : latest.availableAt().plusSeconds(1);
                    basis = "FIRST_SEEN";
                }
                DailyBar toStore = new DailyBar(symbol, date, candidate.open(), candidate.high(), candidate.low(),
                        candidate.close(), candidate.volume(), available, revision);
                mapper.insertBarRevision(provider, toStore, published, basis, payload.get());
                inserted++;
            } catch (RuntimeException e) {
                rejected.add(symbol + "|" + String.join(",", r) + "|" + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        mapper.audit("system", "IMPORT_DAILY_BARS", provider + ":" + requestRef,
                "{\"payloadId\":" + payload.get() + ",\"inserted\":" + inserted + ",\"rejected\":" + rejected.size() + "}");
        return new ImportResult(payload.get(), false, rows.size(), inserted, unchanged, rejected, warnings);
    }

    /** CSV: symbol,ex_date,type(SPLIT|CASH_DIVIDEND),value,published_at(ISO-8601, 필수) */
    @Transactional
    public ImportResult importCorporateActions(String provider, String requestRef, byte[] csv) {
        Optional<Long> payload = storePayload(provider, requestRef, "text/csv;corporate-actions", csv);
        if (payload.isEmpty()) return new ImportResult(null, true, 0, 0, 0, List.of(), List.of());
        List<String[]> rows = parse(csv, 5);
        List<String> rejected = new ArrayList<>();
        int inserted = 0;
        for (String[] r : rows) {
            try {
                String symbol = r[0].trim().toUpperCase();
                LocalDate ex = LocalDate.parse(r[1].trim());
                CorporateAction.Type type = CorporateAction.Type.valueOf(r[2].trim());
                int rev = mapper.maxCorporateActionRevision(provider, symbol, ex, type.name()) + 1;
                CorporateAction a = new CorporateAction(symbol, ex, type, dec(r[3]), Instant.parse(r[4].trim()), rev);
                inserted += mapper.insertCorporateAction(provider, a, payload.get());
            } catch (RuntimeException e) {
                rejected.add(String.join(",", r) + "|" + e.getMessage());
            }
        }
        return new ImportResult(payload.get(), false, rows.size(), inserted, rows.size() - inserted - rejected.size(),
                rejected, List.of());
    }

    /** CSV: universe,symbol,added_on,removed_on(빈칸 가능),published_at(ISO-8601, 필수) */
    @Transactional
    public ImportResult importUniverse(String provider, String requestRef, byte[] csv) {
        Optional<Long> payload = storePayload(provider, requestRef, "text/csv;universe", csv);
        if (payload.isEmpty()) return new ImportResult(null, true, 0, 0, 0, List.of(), List.of());
        List<String[]> rows = parse(csv, 5);
        List<String> rejected = new ArrayList<>();
        int inserted = 0;
        for (String[] r : rows) {
            try {
                UniverseMembership m = new UniverseMembership(r[0].trim(), r[1].trim().toUpperCase(),
                        LocalDate.parse(r[2].trim()), r[3].isBlank() ? null : LocalDate.parse(r[3].trim()),
                        Instant.parse(r[4].trim()));
                inserted += mapper.insertMembership(m, payload.get());
            } catch (RuntimeException e) {
                rejected.add(String.join(",", r) + "|" + e.getMessage());
            }
        }
        return new ImportResult(payload.get(), false, rows.size(), inserted, rows.size() - inserted - rejected.size(),
                rejected, List.of());
    }

    private static boolean sameValues(DailyBar a, DailyBar b) {
        return a.open().compareTo(b.open()) == 0 && a.high().compareTo(b.high()) == 0 && a.low().compareTo(b.low()) == 0
                && a.close().compareTo(b.close()) == 0 && a.volume() == b.volume();
    }

    private static BigDecimal dec(String s) {
        return new BigDecimal(s.trim()).setScale(6, java.math.RoundingMode.HALF_UP);
    }

    /** 헤더 1줄을 건너뛰는 단순 CSV (따옴표 없는 숫자·티커 데이터 전제). */
    static List<String[]> parse(byte[] csv, int minColumns) {
        String text = new String(csv, StandardCharsets.UTF_8).replace("﻿", "");
        List<String[]> out = new ArrayList<>();
        String[] lines = text.split("\\R");
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].isBlank()) continue;
            String[] cols = lines[i].split(",", -1);
            if (cols.length < minColumns) throw new IllegalArgumentException("line " + (i + 1) + ": expected >= " + minColumns + " columns");
            out.add(cols);
        }
        return out;
    }
}
