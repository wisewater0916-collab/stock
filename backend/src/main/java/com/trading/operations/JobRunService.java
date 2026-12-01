package com.trading.operations;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.operations.persistence.OpsMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

/**
 * 작업 실행 정책 (설계서 16.1). run_key(작업·계좌·세션)마다 한 번만 성공한다.
 * 실패하면 다음 tick에 다시 시도하고, {@link #MAX_ATTEMPTS}번을 넘기면 멈춘 채로 둔다 (dead-letter, SEV-2 로그).
 * 입력 데이터가 아직 없는 경우({@link DataNotReadyException})는 실패로 세지 않고 계속 기다린다.
 * 각 단계의 결과는 TB_JOB_STEP에 남는다. 단계 자체는 멱등이어야 한다.
 */
@Service
public class JobRunService {

    public static final int MAX_ATTEMPTS = 5;
    private static final Logger log = LoggerFactory.getLogger(JobRunService.class);

    public enum Outcome { SUCCEEDED, FAILED, WAITING_DATA, ALREADY_DONE, DEAD_LETTER, SKIPPED_LATE }

    /** 입력 데이터가 아직 없다 (재시도 가능, 횟수에 세지 않음). 예: 세션 일봉 미적재. */
    public static class DataNotReadyException extends RuntimeException {
        public DataNotReadyException(String message) {
            super(message);
        }
    }

    /** 단계 기록기. step()이 던진 예외는 작업 실패가 된다. */
    public interface Steps {
        void step(String name, StepBody body) throws Exception;

        void skip(String name, Map<String, Object> detail);
    }

    @FunctionalInterface
    public interface StepBody {
        Map<String, Object> run() throws Exception;
    }

    @FunctionalInterface
    public interface JobBody {
        void run(Steps steps) throws Exception;
    }

    private final OpsMapper db;
    private final ObjectMapper json;

    public JobRunService(OpsMapper db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public boolean isDone(String runKey) {
        OpsMapper.JobRunRow r = db.findRun(runKey);
        return r != null && ("SUCCEEDED".equals(r.status()) || "SKIPPED_LATE".equals(r.status()));
    }

    public Outcome run(String jobName, String runKey, JobBody body) {
        OpsMapper.JobRunRow existing = db.findRun(runKey);
        UUID runId;
        if (existing == null) {
            runId = UUID.randomUUID();
            if (db.insertRun(runId, jobName, runKey, "RUNNING") == 0) return Outcome.ALREADY_DONE;
        } else {
            if ("SUCCEEDED".equals(existing.status())) return Outcome.ALREADY_DONE;
            if ("SKIPPED_LATE".equals(existing.status())) return Outcome.SKIPPED_LATE;
            if (existing.attempts() >= MAX_ATTEMPTS) return Outcome.DEAD_LETTER;
            runId = existing.runId();
            db.restartRun(runId);
        }
        int[] no = {0};
        Steps steps = new Steps() {
            @Override
            public void step(String name, StepBody b) throws Exception {
                int n = ++no[0];
                try {
                    Map<String, Object> detail = b.run();
                    db.upsertStep(runId, n, name, "SUCCEEDED", write(detail == null ? Map.of() : detail));
                } catch (Exception e) {
                    db.upsertStep(runId, n, name, "FAILED", write(Map.of("error", String.valueOf(e.getMessage()))));
                    throw e;
                }
            }

            @Override
            public void skip(String name, Map<String, Object> detail) {
                db.upsertStep(runId, ++no[0], name, "SKIPPED", write(detail));
            }
        };
        try {
            body.run(steps);
            db.finishRun(runId, "SUCCEEDED", null);
            return Outcome.SUCCEEDED;
        } catch (DataNotReadyException e) {
            db.finishRun(runId, "WAITING_DATA", e.getMessage());
            log.info("job waiting for data: {} ({})", runKey, e.getMessage());
            return Outcome.WAITING_DATA;
        } catch (Exception e) {
            db.finishRun(runId, "FAILED", e.toString());
            OpsMapper.JobRunRow after = db.findRun(runKey);
            if (after != null && after.attempts() >= MAX_ATTEMPTS) {
                log.error("SEV-2 job dead-lettered after {} attempts: {} ({})", after.attempts(), runKey, e.toString());
            } else {
                log.warn("job failed, will retry: {} ({})", runKey, e.toString());
            }
            return Outcome.FAILED;
        }
    }

    /** 늦은 자동 catch-up 금지 작업을 건너뛴 것으로 기록한다 (16.1 misfire). 이미 기록이 있으면 그대로 둔다. */
    public boolean skipLate(String jobName, String runKey, String reason) {
        OpsMapper.JobRunRow existing = db.findRun(runKey);
        if (existing != null) {
            if (!"FAILED".equals(existing.status()) && !"RUNNING".equals(existing.status())
                    && !"WAITING_DATA".equals(existing.status())) return false;
            db.finishRun(existing.runId(), "SKIPPED_LATE", reason);
            return true;
        }
        UUID id = UUID.randomUUID();
        if (db.insertRun(id, jobName, runKey, "SKIPPED_LATE") == 0) return false;
        db.finishRun(id, "SKIPPED_LATE", reason);
        return true;
    }

    private String write(Map<String, Object> m) {
        try {
            return json.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
