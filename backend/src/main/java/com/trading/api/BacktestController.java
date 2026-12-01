package com.trading.api;

import com.trading.backtest.persistence.BacktestMapper;
import com.trading.backtest.persistence.BacktestService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/backtests")
public class BacktestController {

    private final BacktestService service;
    private final BacktestMapper mapper;

    public BacktestController(BacktestService service, BacktestMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @PostMapping
    public BacktestService.RunSummary run(@RequestBody BacktestService.RunRequest req) {
        return service.run(req);
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return mapper.listRuns(100);
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable UUID id) {
        Map<String, Object> run = mapper.findRun(id);
        if (run == null) return ResponseEntity.notFound().build();
        Map<String, Object> out = new LinkedHashMap<>(run);
        out.put("metrics", mapper.metrics(id));
        out.put("trades", mapper.trades(id));
        out.put("nav", mapper.nav(id));
        return ResponseEntity.ok(out);
    }
}
