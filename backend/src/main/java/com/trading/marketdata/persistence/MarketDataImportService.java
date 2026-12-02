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
 * 시장 데이터 적재. CSV(수동)와 제공처 수집기(EODHD 등)가 같은 핵심 경로를 쓴다.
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

    /** 제공처 중립 일봉 레코드 (원가격). publishedAt은 제공처가 공개 시각을 줄 때만. */
    public record BarRecord(String symbol, LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                            BigDecimal close, long volume, Instant publishedAt) {}

    /** 제공처 중립 기업행위 레코드. availableAt은 호출자가 정한다 (공개 시각, 배당락일 개장, 또는 최초 수신). */
    public record ActionRecord(String symbol, LocalDate exDate, CorporateAction.Type type, BigDecimal value,
                               Instant availableAt) {}

    /** CSV: symbol,date,open,high,low,close,volume[,published_at(ISO-8601)] */
    @Transactional
    public ImportResult importDailyBars(String provider, String requestRef, byte[] csv, Mode mode) {
        List<String[]> rows = parse(csv, 7);
        List<BarRecord> records = new ArrayList<>(rows.size());
        List<String> parseErrors = new ArrayList<>();
        for (String[] r : rows) {
            try {
                Instant published = r.length > 7 && !r[7].isBlank() ? Instant.parse(r[7].trim()) : null;
                records.add(new BarRecord(r[0].trim().toUpperCase(), LocalDate.parse(r[1].trim()), dec(r[2]), dec(r[3]),
                        dec(r[4]), dec(r[5]), Long.parseLong(r[6].trim()), published));
            } catch (RuntimeException e) {
                parseErrors.add(r[0].trim().toUpperCase() + "|" + String.join(",", r) + "|"
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        return importBarRecords(provider, requestRef, "text/csv;daily-bars", csv, records, mode, parseErrors);
    }

    /**
     * 일봉 적재 핵심. 원본(body)을 해시로 불변 저장하고, 값이 바뀐 행만 새 revision으로 추가한다.
     * 같은 원본을 다시 받으면 아무것도 하지 않는다.
     */
    @Transactional
    public ImportResult importBarRecords(String provider, String requestRef, String contentType, byte[] body,
                                         List<BarRecord> records, Mode mode) {
        return importBarRecords(provider, requestRef, contentType, body, records, mode, List.of());
    }

    private ImportResult importBarRecords(String provider, String requestRef, String contentType, byte[] body,
                                          List<BarRecord> records, Mode mode, List<String> parseErrors) {
        Optional<Long> payload = storePayload(provider, requestRef, contentType, body);
        if (payload.isEmpty()) {
            return new ImportResult(null, true, 0, 0, 0, List.of(), List.of("identical payload already imported"));
        }
        List<String> rejected = new ArrayList<>(parseErrors), warnings = new ArrayList<>();
        int inserted = 0, unchanged = 0;
        BarValidator validator = new BarValidator(calendar);
        Map<String, DailyBar> previousBySymbol = new HashMap<>();
        List<BarRecord> sorted = new ArrayList<>(records);
        sorted.sort(Comparator.comparing(BarRecord::symbol).thenComparing(BarRecord::date));
        Instant now = clock.now();
        for (BarRecord r : sorted) {
            String symbol = r.symbol();
            LocalDate date = r.date();
            try {
                Instant published = r.publishedAt();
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
                DailyBar candidate = new DailyBar(symbol, date, scale(r.open()), scale(r.high()), scale(r.low()),
                        scale(r.close()), r.volume(), available, 1);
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
                rejected.add(symbol + "|" + date + "|" + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        mapper.audit("system", "IMPORT_DAILY_BARS", provider + ":" + requestRef,
                "{\"payloadId\":" + payload.get() + ",\"inserted\":" + inserted + ",\"rejected\":" + rejected.size() + "}");
        return new ImportResult(payload.get(), false, records.size() + parseErrors.size(), inserted, unchanged,
                rejected, warnings);
    }

    /** CSV: symbol,ex_date,type(SPLIT|CASH_DIVIDEND),value,published_at(ISO-8601, 필수) */
    @Transactional
    public ImportResult importCorporateActions(String provider, String requestRef, byte[] csv) {
        List<String[]> rows = parse(csv, 5);
        List<ActionRecord> records = new ArrayList<>(rows.size());
        List<String> parseErrors = new ArrayList<>();
        for (String[] r : rows) {
            try {
                records.add(new ActionRecord(r[0].trim().toUpperCase(), LocalDate.parse(r[1].trim()),
                        CorporateAction.Type.valueOf(r[2].trim()), dec(r[3]), Instant.parse(r[4].trim())));
            } catch (RuntimeException e) {
                parseErrors.add(String.join(",", r) + "|" + e.getMessage());
            }
        }
        return importActionRecords(provider, requestRef, "text/csv;corporate-actions", csv, records, parseErrors);
    }

    /**
     * 기업행위 적재 핵심. 같은 (종목, 기준일, 유형)의 최신 revision과 값이 같으면 건너뛰고,
     * 값이 바뀌었을 때만 새 revision을 추가한다 (매일 같은 기업행위를 다시 받아도 revision이 늘지 않는다).
     */
    @Transactional
    public ImportResult importActionRecords(String provider, String requestRef, String contentType, byte[] body,
                                            List<ActionRecord> records) {
        return importActionRecords(provider, requestRef, contentType, body, records, List.of());
    }

    private ImportResult importActionRecords(String provider, String requestRef, String contentType, byte[] body,
                                             List<ActionRecord> records, List<String> parseErrors) {
        Optional<Long> payload = storePayload(provider, requestRef, contentType, body);
        if (payload.isEmpty()) return new ImportResult(null, true, 0, 0, 0, List.of(), List.of());
        List<String> rejected = new ArrayList<>(parseErrors);
        int inserted = 0, unchanged = 0;
        for (ActionRecord r : records) {
            try {
                CorporateAction latest = mapper.latestCorporateAction(provider, r.symbol(), r.exDate(), r.type().name());
                BigDecimal value = scale(r.value());
                if (latest != null && latest.value().compareTo(value) == 0) {
                    unchanged++;
                    continue;
                }
                Instant available = r.availableAt();
                if (latest != null && !latest.availableAt().isBefore(available)) {
                    // 정정은 기존 revision보다 늦게 알려진 것이어야 한다
                    Instant now = clock.now();
                    available = now.isAfter(latest.availableAt()) ? now : latest.availableAt().plusSeconds(1);
                }
                int rev = latest == null ? 1 : latest.revision() + 1;
                CorporateAction a = new CorporateAction(r.symbol(), r.exDate(), r.type(), value, available, rev);
                inserted += mapper.insertCorporateAction(provider, a, payload.get());
            } catch (RuntimeException e) {
                rejected.add(r + "|" + e.getMessage());
            }
        }
        mapper.audit("system", "IMPORT_CORPORATE_ACTIONS", provider + ":" + requestRef,
                "{\"payloadId\":" + payload.get() + ",\"inserted\":" + inserted + ",\"rejected\":" + rejected.size() + "}");
        return new ImportResult(payload.get(), false, records.size() + parseErrors.size(), inserted, unchanged,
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
        return scale(new BigDecimal(s.trim()));
    }

    private static BigDecimal scale(BigDecimal v) {
        return v.setScale(6, java.math.RoundingMode.HALF_UP);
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
