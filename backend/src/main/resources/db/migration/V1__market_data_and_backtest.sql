-- 설계서 13장 1단계 범위: 시점별 시장 데이터, dataset manifest, 전략 버전, 백테스트, 감사.
-- 규칙: 금액 NUMERIC(20,6), 시각 TIMESTAMPTZ(UTC), 거래일 DATE(뉴욕). revision·원본·감사는 추가 전용.

-- 추가 전용 테이블의 UPDATE/DELETE 차단
CREATE OR REPLACE FUNCTION forbid_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'table % is append-only (% not allowed)', TG_TABLE_NAME, TG_OP;
END;
$$ LANGUAGE plpgsql;

-- 원본 payload: 내용 해시로 불변 보관. 정규화 행은 payload_id로 역추적한다.
CREATE TABLE tb_raw_payload (
    payload_id      BIGSERIAL PRIMARY KEY,
    provider        TEXT        NOT NULL,
    request_ref     TEXT        NOT NULL,
    content_type    TEXT        NOT NULL,
    content_hash    CHAR(64)    NOT NULL,
    byte_size       INTEGER     NOT NULL,
    body            BYTEA       NOT NULL,
    received_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (provider, content_hash)
);
CREATE TRIGGER tb_raw_payload_append_only BEFORE UPDATE OR DELETE ON tb_raw_payload
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

CREATE TABLE tb_instrument (
    symbol          TEXT PRIMARY KEY,
    name            TEXT,
    exchange        TEXT,
    sector          TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 일봉 revision (원가격). 정정은 새 revision. available_at ≤ asOf 인 것만 신호에 쓴다.
CREATE TABLE tb_daily_bar_revision (
    provider             TEXT          NOT NULL,
    symbol               TEXT          NOT NULL,
    trade_date           DATE          NOT NULL,
    revision             INTEGER       NOT NULL CHECK (revision >= 1),
    open_price           NUMERIC(20,6) NOT NULL CHECK (open_price > 0),
    high_price           NUMERIC(20,6) NOT NULL CHECK (high_price > 0),
    low_price            NUMERIC(20,6) NOT NULL CHECK (low_price > 0),
    close_price          NUMERIC(20,6) NOT NULL CHECK (close_price > 0),
    volume               BIGINT        NOT NULL CHECK (volume >= 0),
    currency             CHAR(3)       NOT NULL DEFAULT 'USD',
    source_published_at  TIMESTAMPTZ,
    available_at         TIMESTAMPTZ   NOT NULL,
    system_first_seen_at TIMESTAMPTZ   NOT NULL DEFAULT now(),
    availability_basis   TEXT          NOT NULL CHECK (availability_basis IN ('PROVIDER_PUBLISHED', 'ASSUMED_LAG', 'FIRST_SEEN')),
    payload_id           BIGINT        NOT NULL REFERENCES tb_raw_payload (payload_id),
    PRIMARY KEY (provider, symbol, trade_date, revision),
    CHECK (low_price <= open_price AND low_price <= close_price AND high_price >= open_price AND high_price >= close_price)
);
CREATE INDEX ix_daily_bar_symbol_date ON tb_daily_bar_revision (provider, symbol, trade_date DESC, available_at);
CREATE TRIGGER tb_daily_bar_revision_append_only BEFORE UPDATE OR DELETE ON tb_daily_bar_revision
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

CREATE TABLE tb_corporate_action_revision (
    provider        TEXT          NOT NULL,
    symbol          TEXT          NOT NULL,
    ex_date         DATE          NOT NULL,
    action_type     TEXT          NOT NULL CHECK (action_type IN ('SPLIT', 'CASH_DIVIDEND')),
    revision        INTEGER       NOT NULL CHECK (revision >= 1),
    action_value    NUMERIC(20,6) NOT NULL CHECK (action_value > 0),
    available_at    TIMESTAMPTZ   NOT NULL,
    payload_id      BIGINT        NOT NULL REFERENCES tb_raw_payload (payload_id),
    PRIMARY KEY (provider, symbol, ex_date, action_type, revision)
);
CREATE TRIGGER tb_corporate_action_revision_append_only BEFORE UPDATE OR DELETE ON tb_corporate_action_revision
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

-- 시점별 유니버스 (현재 구성 종목을 과거 전 기간에 적용하지 않는다)
CREATE TABLE tb_universe_membership (
    universe        TEXT        NOT NULL,
    symbol          TEXT        NOT NULL,
    added_on        DATE        NOT NULL,
    removed_on      DATE,
    available_at    TIMESTAMPTZ NOT NULL,
    payload_id      BIGINT      NOT NULL REFERENCES tb_raw_payload (payload_id),
    PRIMARY KEY (universe, symbol, added_on),
    CHECK (removed_on IS NULL OR removed_on > added_on)
);

CREATE TABLE tb_trading_calendar_version (
    version         TEXT PRIMARY KEY,
    source          TEXT        NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
INSERT INTO tb_trading_calendar_version (version, source) VALUES ('NYSE-RULES-v1', 'rule-based + NYSE special closure notices');

CREATE TABLE tb_fx_rate (
    pair            CHAR(7)       NOT NULL,
    rate_date       DATE          NOT NULL,
    source          TEXT          NOT NULL,
    rate            NUMERIC(20,6) NOT NULL CHECK (rate > 0),
    available_at    TIMESTAMPTZ   NOT NULL,
    PRIMARY KEY (pair, rate_date, source)
);

-- Dataset manifest: 신호·백테스트·승인 계획이 참조하는 고정 데이터 범위
CREATE TABLE tb_dataset_manifest (
    manifest_id        UUID PRIMARY KEY,
    provider           TEXT        NOT NULL,
    universe           TEXT        NOT NULL,
    from_date          DATE        NOT NULL,
    to_date            DATE        NOT NULL,
    knowledge_cutoff   TIMESTAMPTZ NOT NULL,
    calendar_version   TEXT        NOT NULL REFERENCES tb_trading_calendar_version (version),
    fx_source          TEXT        NOT NULL,
    content_hash       CHAR(64)    NOT NULL,
    bar_revision_count INTEGER     NOT NULL,
    quality_exceptions JSONB       NOT NULL DEFAULT '[]'::jsonb,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE tb_dataset_manifest_item (
    manifest_id     UUID NOT NULL REFERENCES tb_dataset_manifest (manifest_id),
    symbol          TEXT NOT NULL,
    PRIMARY KEY (manifest_id, symbol)
);
CREATE TRIGGER tb_dataset_manifest_append_only BEFORE UPDATE OR DELETE ON tb_dataset_manifest
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

CREATE TABLE tb_strategy_version (
    strategy_version TEXT PRIMARY KEY,
    strategy_id      TEXT        NOT NULL,
    parameters       JSONB       NOT NULL,
    code_commit      TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE tb_risk_policy_version (
    policy_version  TEXT PRIMARY KEY,
    policy          JSONB       NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE tb_backtest_run (
    run_id              UUID PRIMARY KEY,
    manifest_id         UUID        NOT NULL REFERENCES tb_dataset_manifest (manifest_id),
    strategy_version    TEXT        NOT NULL REFERENCES tb_strategy_version (strategy_version),
    risk_policy_version TEXT        NOT NULL REFERENCES tb_risk_policy_version (policy_version),
    calendar_version    TEXT        NOT NULL,
    config              JSONB       NOT NULL,
    label               TEXT,
    event_hash          CHAR(64),
    status              TEXT        NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED')),
    error               TEXT,
    started_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at         TIMESTAMPTZ
);

CREATE TABLE tb_backtest_metric (
    run_id      UUID          NOT NULL REFERENCES tb_backtest_run (run_id),
    name        TEXT          NOT NULL,
    value       NUMERIC(30,6) NOT NULL,
    PRIMARY KEY (run_id, name)
);

CREATE TABLE tb_backtest_trade (
    run_id                   UUID          NOT NULL REFERENCES tb_backtest_run (run_id),
    seq                      INTEGER       NOT NULL,
    symbol                   TEXT          NOT NULL,
    entry_date               DATE          NOT NULL,
    entry_price              NUMERIC(20,6) NOT NULL,
    quantity                 BIGINT        NOT NULL CHECK (quantity > 0),
    exit_date                DATE          NOT NULL,
    exit_price               NUMERIC(20,6) NOT NULL,
    exit_reason              TEXT          NOT NULL,
    holding_sessions         INTEGER       NOT NULL,
    net_pnl                  NUMERIC(20,6) NOT NULL,
    costs                    NUMERIC(20,6) NOT NULL,
    signal_to_exit_sessions  INTEGER       NOT NULL,
    ambiguous_sequence       BOOLEAN       NOT NULL,
    PRIMARY KEY (run_id, seq)
);

CREATE TABLE tb_backtest_nav (
    run_id         UUID          NOT NULL REFERENCES tb_backtest_run (run_id),
    trade_date     DATE          NOT NULL,
    nav_usd        NUMERIC(20,6) NOT NULL,
    nav_krw        NUMERIC(20,0) NOT NULL,
    exposure       NUMERIC(10,6) NOT NULL,
    benchmark_usd  NUMERIC(20,6),
    PRIMARY KEY (run_id, trade_date)
);

CREATE TABLE tb_audit_event (
    audit_id     BIGSERIAL PRIMARY KEY,
    occurred_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    actor        TEXT        NOT NULL,
    action       TEXT        NOT NULL,
    target       TEXT,
    detail       JSONB       NOT NULL DEFAULT '{}'::jsonb
);
CREATE TRIGGER tb_audit_event_append_only BEFORE UPDATE OR DELETE ON tb_audit_event
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
