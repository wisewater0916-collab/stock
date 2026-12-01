package com.trading.operations.persistence;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.UUID;

/** 작업 실행 기록 (설계서 16.1). SQL은 mapper/operations/OpsMapper.xml. */
@Mapper
public interface OpsMapper {

    record JobRunRow(UUID runId, String status, int attempts) {}

    JobRunRow findRun(String runKey);

    int insertRun(@Param("runId") UUID runId, @Param("jobName") String jobName, @Param("runKey") String runKey,
                  @Param("status") String status);

    void restartRun(UUID runId);

    void finishRun(@Param("runId") UUID runId, @Param("status") String status, @Param("error") String error);

    void upsertStep(@Param("runId") UUID runId, @Param("stepNo") int stepNo, @Param("stepName") String stepName,
                    @Param("status") String status, @Param("detail") String detailJson);

    java.util.List<java.util.Map<String, Object>> recentRuns(@Param("account") String accountId, @Param("limit") int limit);
}
