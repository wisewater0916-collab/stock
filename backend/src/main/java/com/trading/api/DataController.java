package com.trading.api;

import com.trading.backtest.persistence.BacktestService;
import com.trading.marketdata.persistence.ManifestRow;
import com.trading.marketdata.persistence.ManifestService;
import com.trading.marketdata.persistence.MarketDataImportService;
import com.trading.marketdata.persistence.MarketDataMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/** 데이터 적재·manifest API. 인증(비밀번호+TOTP)은 후속 단계이므로 로컬 바인딩에서만 연다. */
@RestController
@RequestMapping("/api/data")
public class DataController {

    private final MarketDataImportService importer;
    private final ManifestService manifests;
    private final MarketDataMapper mapper;
    private final BacktestService backtests;

    public DataController(MarketDataImportService importer, ManifestService manifests, MarketDataMapper mapper,
                          BacktestService backtests) {
        this.importer = importer;
        this.manifests = manifests;
        this.mapper = mapper;
        this.backtests = backtests;
    }

    @PostMapping("/bars")
    public MarketDataImportService.ImportResult importBars(@RequestParam String provider, @RequestParam MultipartFile file,
                                                           @RequestParam(defaultValue = "RESEARCH_BACKFILL") MarketDataImportService.Mode mode)
            throws IOException {
        return importer.importDailyBars(provider, file.getOriginalFilename(), file.getBytes(), mode);
    }

    @PostMapping("/corporate-actions")
    public MarketDataImportService.ImportResult importActions(@RequestParam String provider, @RequestParam MultipartFile file)
            throws IOException {
        return importer.importCorporateActions(provider, file.getOriginalFilename(), file.getBytes());
    }

    @PostMapping("/universe")
    public MarketDataImportService.ImportResult importUniverse(@RequestParam String provider, @RequestParam MultipartFile file)
            throws IOException {
        return importer.importUniverse(provider, file.getOriginalFilename(), file.getBytes());
    }

    @PostMapping("/manifests")
    public ManifestRow createManifest(@RequestBody ManifestService.CreateRequest req) {
        return manifests.create(req, backtests.fxSource());
    }

    @GetMapping("/manifests")
    public List<ManifestRow> listManifests() {
        return mapper.listManifests();
    }

    @GetMapping("/manifests/{id}")
    public ManifestRow manifest(@PathVariable UUID id) {
        return mapper.findManifest(id);
    }
}
