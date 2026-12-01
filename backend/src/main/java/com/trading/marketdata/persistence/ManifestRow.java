package com.trading.marketdata.persistence;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** tb_dataset_manifest 행. */
public class ManifestRow {
    private UUID manifestId;
    private String provider;
    private String universe;
    private LocalDate fromDate;
    private LocalDate toDate;
    private Instant knowledgeCutoff;
    private String calendarVersion;
    private String fxSource;
    private String contentHash;
    private int barRevisionCount;
    private String qualityExceptions;

    public UUID getManifestId() { return manifestId; }
    public void setManifestId(UUID v) { manifestId = v; }
    public String getProvider() { return provider; }
    public void setProvider(String v) { provider = v; }
    public String getUniverse() { return universe; }
    public void setUniverse(String v) { universe = v; }
    public LocalDate getFromDate() { return fromDate; }
    public void setFromDate(LocalDate v) { fromDate = v; }
    public LocalDate getToDate() { return toDate; }
    public void setToDate(LocalDate v) { toDate = v; }
    public Instant getKnowledgeCutoff() { return knowledgeCutoff; }
    public void setKnowledgeCutoff(Instant v) { knowledgeCutoff = v; }
    public String getCalendarVersion() { return calendarVersion; }
    public void setCalendarVersion(String v) { calendarVersion = v; }
    public String getFxSource() { return fxSource; }
    public void setFxSource(String v) { fxSource = v; }
    public String getContentHash() { return contentHash; }
    public void setContentHash(String v) { contentHash = v; }
    public int getBarRevisionCount() { return barRevisionCount; }
    public void setBarRevisionCount(int v) { barRevisionCount = v; }
    public String getQualityExceptions() { return qualityExceptions; }
    public void setQualityExceptions(String v) { qualityExceptions = v; }
}
