package com.trading.api;

import com.trading.marketdata.feed.SessionDataFeed;
import com.trading.marketdata.feed.eodhd.EodhdBackfillRunner;
import com.trading.marketdata.feed.eodhd.EodhdFeedService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;

/**
 * 제공처 수집 API (EODHD, D009). 일일 수집은 PAPER 마감 작업이 자동으로 하고, 여기서는 수동 재수집과 백필을 연다.
 * EODHD_API_KEY가 없으면 503.
 */
@RestController
@RequestMapping("/api/data/feed")
public class DataFeedController {

    private final ObjectProvider<EodhdFeedService> feed;
    private final ObjectProvider<EodhdBackfillRunner> backfill;
    private final String universe;
    private final List<String> extraSymbols;

    public DataFeedController(ObjectProvider<EodhdFeedService> feed, ObjectProvider<EodhdBackfillRunner> backfill,
                              @Value("${trading.ops.universe:SP500}") String universe,
                              @Value("${trading.ops.extra-symbols:SPY}") List<String> extraSymbols) {
        this.feed = feed;
        this.backfill = backfill;
        this.universe = universe;
        this.extraSymbols = extraSymbols;
    }

    /** 한 세션을 지금 수집한다 (자동 수집이 실패했거나 확인용). */
    @PostMapping("/sync")
    public SessionDataFeed.SyncResult sync(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate session) {
        try {
            return feed().syncSession(session, universe, extraSymbols);
        } catch (SessionDataFeed.NotReadyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    /** 백필 시작. universe를 주면 그 유니버스에 한 번이라도 속했던 종목 전부 (상장폐지 포함). */
    @PostMapping("/backfill")
    public EodhdBackfillRunner.Status startBackfill(@RequestBody EodhdBackfillRunner.Request req) {
        try {
            return runner().start(req);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    @GetMapping("/backfill")
    public EodhdBackfillRunner.Status backfillStatus() {
        return runner().status();
    }

    private EodhdFeedService feed() {
        EodhdFeedService f = feed.getIfAvailable();
        if (f == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "EODHD_API_KEY is not configured");
        return f;
    }

    private EodhdBackfillRunner runner() {
        EodhdBackfillRunner r = backfill.getIfAvailable();
        if (r == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "EODHD_API_KEY is not configured");
        return r;
    }
}
