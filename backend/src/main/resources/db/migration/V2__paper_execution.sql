-- 설계서 10장·10B·13장 PAPER 집행 범위: 계좌 권한 상태, 계획·승인, 위험 예약, Order Intent/Outbox,
-- 전송 시도, Broker Inbox, 주문 projection, 체결, 현금 원장, 포지션, 대사.

CREATE TABLE tb_account (
    account_id      TEXT PRIMARY KEY,
    environment     TEXT          NOT NULL CHECK (environment IN ('PAPER')),  -- LIVE는 별도 DB/배포 (3.1)
    base_currency   CHAR(3)       NOT NULL DEFAULT 'USD',
    initial_cash    NUMERIC(20,6) NOT NULL,
    control_state   TEXT          NOT NULL DEFAULT 'APP_CONTROL'
        CHECK (control_state IN ('APP_CONTROL', 'HANDOVER', 'MANUAL_CONTROL', 'RETURNING')),
    entry_halted    BOOLEAN       NOT NULL DEFAULT FALSE,
    halt_reason     TEXT,
    version         BIGINT        NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now()
);

CREATE TABLE tb_account_state_event (
    event_id        BIGSERIAL PRIMARY KEY,
    account_id      TEXT        NOT NULL REFERENCES tb_account (account_id),
    from_state      TEXT        NOT NULL,
    to_state        TEXT        NOT NULL,
    entry_halted    BOOLEAN     NOT NULL,
    reason          TEXT        NOT NULL,
    actor           TEXT        NOT NULL,
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TRIGGER tb_account_state_event_append_only BEFORE UPDATE OR DELETE ON tb_account_state_event
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

-- 계획 revision: 내용 hash로 봉인. 수정은 새 revision.
CREATE TABLE tb_order_plan_revision (
    plan_id          UUID PRIMARY KEY,
    account_id       TEXT        NOT NULL REFERENCES tb_account (account_id),
    target_session   DATE        NOT NULL,
    revision         INTEGER     NOT NULL,
    strategy_version TEXT        NOT NULL,
    policy_version   TEXT        NOT NULL,
    decision_as_of   TIMESTAMPTZ NOT NULL,
    content_hash     CHAR(64)    NOT NULL,
    content          TEXT        NOT NULL,  -- canonical JSON 원문 (해시 재계산용; JSONB는 키 순서를 바꾼다)
    status           TEXT        NOT NULL CHECK (status IN ('READY', 'APPROVED', 'REJECTED', 'EXPIRED', 'INVALIDATED', 'RESERVED')),
    expires_at       TIMESTAMPTZ NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (account_id, target_session, revision)
);

CREATE TABLE tb_order_plan_item (
    plan_id        UUID          NOT NULL REFERENCES tb_order_plan_revision (plan_id),
    item_no        INTEGER       NOT NULL,
    symbol         TEXT          NOT NULL,
    side           TEXT          NOT NULL CHECK (side IN ('BUY', 'SELL')),
    intent_role    TEXT          NOT NULL CHECK (intent_role IN ('ENTRY', 'STRATEGY_EXIT')),
    quantity       BIGINT        NOT NULL CHECK (quantity > 0),
    limit_price    NUMERIC(20,6),
    stop_price     NUMERIC(20,6),
    reserved_cash  NUMERIC(20,6) NOT NULL DEFAULT 0,
    reserved_risk  NUMERIC(20,6) NOT NULL DEFAULT 0,
    evidence       JSONB         NOT NULL,
    PRIMARY KEY (plan_id, item_no)
);

CREATE TABLE tb_approval (
    approval_id     UUID PRIMARY KEY,
    plan_id         UUID        NOT NULL UNIQUE REFERENCES tb_order_plan_revision (plan_id),
    approved_hash   CHAR(64)    NOT NULL,
    approver        TEXT        NOT NULL,
    approved_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TRIGGER tb_approval_append_only BEFORE UPDATE OR DELETE ON tb_approval
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

CREATE TABLE tb_risk_check (
    check_id        BIGSERIAL PRIMARY KEY,
    plan_id         UUID        NOT NULL,
    item_no         INTEGER     NOT NULL,
    passed          BOOLEAN     NOT NULL,
    reasons         JSONB       NOT NULL,
    inputs          JSONB       NOT NULL,
    policy_version  TEXT        NOT NULL,
    checked_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 업무 의도: 하나의 intent는 하나의 경제적 주문 효과
CREATE TABLE tb_order_intent (
    intent_id       UUID PRIMARY KEY,
    account_id      TEXT          NOT NULL REFERENCES tb_account (account_id),
    source_type     TEXT          NOT NULL,
    source_id       TEXT          NOT NULL,
    intent_role     TEXT          NOT NULL CHECK (intent_role IN ('ENTRY', 'STRATEGY_EXIT', 'PROTECTIVE_EXIT', 'FORCED_EXIT')),
    generation      INTEGER       NOT NULL DEFAULT 1,
    symbol          TEXT          NOT NULL,
    side            TEXT          NOT NULL CHECK (side IN ('BUY', 'SELL')),
    order_type      TEXT          NOT NULL CHECK (order_type IN ('LIMIT', 'STOP', 'MARKET')),
    quantity        BIGINT        NOT NULL CHECK (quantity > 0),
    limit_price     NUMERIC(20,6),
    stop_price      NUMERIC(20,6),
    time_in_force   TEXT          NOT NULL DEFAULT 'DAY',
    target_session  DATE          NOT NULL,
    protective_stop NUMERIC(20,6),
    client_order_id TEXT          NOT NULL UNIQUE,
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    UNIQUE (account_id, source_type, source_id, intent_role, generation)
);
CREATE TRIGGER tb_order_intent_append_only BEFORE UPDATE OR DELETE ON tb_order_intent
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

CREATE TABLE tb_risk_reservation (
    intent_id        UUID PRIMARY KEY REFERENCES tb_order_intent (intent_id),
    account_id       TEXT          NOT NULL,
    reserved_cash    NUMERIC(20,6) NOT NULL CHECK (reserved_cash >= 0),
    reserved_risk    NUMERIC(20,6) NOT NULL CHECK (reserved_risk >= 0),
    reserved_qty     BIGINT        NOT NULL CHECK (reserved_qty >= 0),
    initial_cash     NUMERIC(20,6) NOT NULL,
    initial_risk     NUMERIC(20,6) NOT NULL,
    symbol           TEXT          NOT NULL,
    target_session   DATE          NOT NULL,
    released         BOOLEAN       NOT NULL DEFAULT FALSE,
    updated_at       TIMESTAMPTZ   NOT NULL DEFAULT now()
);

CREATE TABLE tb_outbox (
    outbox_id       BIGSERIAL PRIMARY KEY,
    intent_id       UUID        NOT NULL UNIQUE REFERENCES tb_order_intent (intent_id),
    command         TEXT        NOT NULL CHECK (command IN ('SUBMIT')),
    status          TEXT        NOT NULL CHECK (status IN ('PENDING', 'CLAIMED', 'DONE', 'VOID_UNSENT')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 주문 aggregate (projection). 상태 전이는 OrderState 규칙으로만.
CREATE TABLE tb_order (
    intent_id          UUID PRIMARY KEY REFERENCES tb_order_intent (intent_id),
    account_id         TEXT          NOT NULL,
    state              TEXT          NOT NULL,
    broker_order_id    TEXT,
    requested_qty      BIGINT        NOT NULL,
    cumulative_filled  BIGINT        NOT NULL DEFAULT 0,
    avg_fill_price     NUMERIC(20,6),
    version            BIGINT        NOT NULL DEFAULT 0,
    updated_at         TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CHECK (cumulative_filled >= 0 AND cumulative_filled <= requested_qty),
    UNIQUE (account_id, broker_order_id)
);

-- 네트워크 시도: 외부 호출 전에 DISPATCHING을 커밋한다
CREATE TABLE tb_order_attempt (
    attempt_id      UUID PRIMARY KEY,
    intent_id       UUID        NOT NULL REFERENCES tb_order_intent (intent_id),
    gateway_instance TEXT       NOT NULL,
    request_hash    CHAR(64)    NOT NULL,
    status          TEXT        NOT NULL CHECK (status IN ('DISPATCHING', 'ACKNOWLEDGED', 'REJECTED', 'UNRESOLVED')),
    response        TEXT,
    started_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at     TIMESTAMPTZ
);

-- Broker Inbox: 모든 브로커 payload를 먼저 저장. 고유 event id로 중복 제거.
CREATE TABLE tb_broker_event (
    event_seq        BIGSERIAL PRIMARY KEY,
    account_id       TEXT        NOT NULL,
    broker_event_id  TEXT        NOT NULL,
    event_type       TEXT        NOT NULL,
    client_order_id  TEXT,
    broker_order_id  TEXT,
    payload          JSONB       NOT NULL,
    received_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed        BOOLEAN     NOT NULL DEFAULT FALSE,
    UNIQUE (account_id, broker_event_id)
);

CREATE TABLE tb_execution (
    account_id       TEXT          NOT NULL,
    execution_id     TEXT          NOT NULL,
    intent_id        UUID          REFERENCES tb_order_intent (intent_id),
    symbol           TEXT          NOT NULL,
    side             TEXT          NOT NULL,
    quantity         BIGINT        NOT NULL CHECK (quantity > 0),
    price            NUMERIC(20,6) NOT NULL CHECK (price > 0),
    commission       NUMERIC(20,6) NOT NULL,
    executed_at      TIMESTAMPTZ   NOT NULL,
    source           TEXT          NOT NULL CHECK (source IN ('APP', 'EXTERNAL')),
    PRIMARY KEY (account_id, execution_id)
);
CREATE TRIGGER tb_execution_append_only BEFORE UPDATE OR DELETE ON tb_execution
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

CREATE TABLE tb_cash_ledger (
    entry_id        BIGSERIAL PRIMARY KEY,
    account_id      TEXT          NOT NULL REFERENCES tb_account (account_id),
    entry_type      TEXT          NOT NULL CHECK (entry_type IN ('DEPOSIT', 'BUY', 'SELL', 'COMMISSION', 'FEE', 'ADJUSTMENT')),
    amount          NUMERIC(20,6) NOT NULL,
    currency        CHAR(3)       NOT NULL DEFAULT 'USD',
    reference       TEXT          NOT NULL,
    settle_date     DATE,
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    UNIQUE (account_id, entry_type, reference)
);
CREATE TRIGGER tb_cash_ledger_append_only BEFORE UPDATE OR DELETE ON tb_cash_ledger
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

CREATE TABLE tb_position (
    account_id      TEXT          NOT NULL REFERENCES tb_account (account_id),
    symbol          TEXT          NOT NULL,
    quantity        BIGINT        NOT NULL CHECK (quantity >= 0),
    avg_cost        NUMERIC(20,6) NOT NULL,
    stop_price      NUMERIC(20,6),
    opened_session  DATE,
    version         BIGINT        NOT NULL DEFAULT 0,
    PRIMARY KEY (account_id, symbol)
);

CREATE TABLE tb_reconciliation_run (
    run_id          UUID PRIMARY KEY,
    account_id      TEXT        NOT NULL,
    matched         BOOLEAN     NOT NULL,
    differences     JSONB       NOT NULL,
    resolved_orders INTEGER     NOT NULL,
    unresolved_left INTEGER     NOT NULL,
    ran_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 단일 Gateway lease (계좌별). 자동 failover 없음: 만료 전에는 다른 인스턴스가 가져갈 수 없다 (2A.2).
CREATE TABLE tb_execution_lease (
    account_id      TEXT PRIMARY KEY REFERENCES tb_account (account_id),
    holder          TEXT        NOT NULL,
    expires_at      TIMESTAMPTZ NOT NULL
);
