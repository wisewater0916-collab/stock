package com.trading.marketdata.feed.eodhd;

import com.trading.common.TradingClock;
import com.trading.marketdata.TradingCalendar;
import com.trading.marketdata.persistence.MarketDataMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 과거 데이터 백필을 백그라운드 스레드 하나에서 돌린다 (한 번에 하나). 종목 단위로 끝나므로 중간에 멈춰도
 * 다시 시작하면 이미 받은 원본은 건너뛴다. 진행 상황은 메모리에만 있고, 적재 결과는 감사 로그에 남는다.
 */
public class EodhdBackfillRunner implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(EodhdBackfillRunner.class);

    public record Request(String universe, List<String> symbols, LocalDate from, LocalDate to) {}

    public record Status(boolean running, Instant startedAt, Instant finishedAt, LocalDate from, LocalDate to,
                         int total, int done, int barsInserted, int failed,
                         List<EodhdFeedService.BackfillSymbolResult> failures) {}

    private final EodhdFeedService feed;
    private final MarketDataMapper mapper;
    private final TradingCalendar calendar;
    private final TradingClock clock;
    private final EodhdProperties props;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "eodhd-backfill");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Status status = new Status(false, null, null, null, null, 0, 0, 0, 0, List.of());

    public EodhdBackfillRunner(EodhdFeedService feed, MarketDataMapper mapper, TradingCalendar calendar,
                               TradingClock clock, EodhdProperties props) {
        this.feed = feed;
        this.mapper = mapper;
        this.calendar = calendar;
        this.clock = clock;
        this.props = props;
    }

    /** 대상 종목: 유니버스에 한 번이라도 속했던 종목(상장폐지 포함) + 지정 종목. */
    public synchronized Status start(Request req) {
        if (running.get()) throw new IllegalStateException("backfill already running");
        Set<String> symbols = new TreeSet<>();
        if (req.universe() != null && !req.universe().isBlank()) symbols.addAll(mapper.universeSymbols(req.universe()));
        if (req.symbols() != null) req.symbols().forEach(s -> symbols.add(s.trim().toUpperCase()));
        if (symbols.isEmpty()) throw new IllegalArgumentException("no symbols: load the universe first or pass symbols");
        LocalDate from = req.from() == null ? props.backfillFrom() : req.from();
        LocalDate to = req.to() == null ? lastClosedSession() : req.to();
        if (from.isAfter(to)) throw new IllegalArgumentException("from " + from + " is after to " + to);
        List<String> list = new ArrayList<>(symbols);
        running.set(true);
        status = new Status(true, clock.now(), null, from, to, list.size(), 0, 0, 0, List.of());
        mapper.audit("system", "EODHD_BACKFILL_START", from + ".." + to,
                "{\"symbols\":" + list.size() + "}");
        executor.submit(() -> run(list, from, to));
        return status;
    }

    public Status status() {
        return status;
    }

    private void run(List<String> symbols, LocalDate from, LocalDate to) {
        int done = 0, inserted = 0;
        List<EodhdFeedService.BackfillSymbolResult> failures = new ArrayList<>();
        try {
            for (String s : symbols) {
                EodhdFeedService.BackfillSymbolResult r = feed.backfillSymbol(s, from, to);
                done++;
                inserted += r.inserted();
                if (r.error() != null && !r.error().startsWith("identical payload")) failures.add(r);
                status = new Status(true, status.startedAt(), null, from, to, symbols.size(), done, inserted,
                        failures.size(), Collections.unmodifiableList(new ArrayList<>(failures)));
            }
        } catch (RuntimeException e) {
            log.error("EODHD backfill aborted", e);
        } finally {
            status = new Status(false, status.startedAt(), clock.now(), from, to, symbols.size(), done, inserted,
                    failures.size(), Collections.unmodifiableList(failures));
            running.set(false);
            log.info("EODHD backfill finished: {}/{} symbols, {} bars inserted, {} failed", done, symbols.size(),
                    inserted, failures.size());
            mapper.audit("system", "EODHD_BACKFILL_DONE", from + ".." + to,
                    "{\"symbols\":" + done + ",\"barsInserted\":" + inserted + ",\"failed\":" + failures.size() + "}");
        }
    }

    private LocalDate lastClosedSession() {
        Instant now = clock.now();
        LocalDate d = now.atZone(TradingCalendar.NEW_YORK).toLocalDate();
        if (!calendar.isTradingDay(d)) d = calendar.previousTradingDay(d);
        while (now.isBefore(calendar.sessionClose(d))) d = calendar.previousTradingDay(d);
        return d;
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
