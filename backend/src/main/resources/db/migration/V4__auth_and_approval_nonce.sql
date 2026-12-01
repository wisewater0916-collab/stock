-- PR 4: 로그인(비밀번호 + TOTP)과 승인 nonce (설계서 14장, 17장).

-- 운영자 계정 (JPA 소유: 단순 CRUD). TOTP 비밀은 앱 키(AES-GCM)로 암호화해 저장한다.
CREATE TABLE tb_app_user (
    user_id              BIGSERIAL PRIMARY KEY,
    username             TEXT        NOT NULL UNIQUE,
    password_hash        TEXT        NOT NULL,
    totp_secret_enc      TEXT        NOT NULL,
    totp_enabled         BOOLEAN     NOT NULL DEFAULT FALSE,
    last_totp_step       BIGINT      NOT NULL DEFAULT 0,      -- 같은 코드 재사용 금지
    failed_attempts      INTEGER     NOT NULL DEFAULT 0,
    locked_until         TIMESTAMPTZ,
    sessions_valid_after TIMESTAMPTZ NOT NULL DEFAULT now(),  -- 이 시각 이전에 만든 세션은 모두 무효 (전체 세션 폐기)
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    version              BIGINT      NOT NULL DEFAULT 0
);

-- 승인 nonce (MyBatis 소유: 승인과 같은 트랜잭션에서 소비). 원문은 저장하지 않고 SHA-256만 둔다.
-- 사용자·계획 revision·내용 해시에 묶이고, 짧은 수명에 한 번만 쓸 수 있다.
CREATE TABLE tb_approval_nonce (
    nonce_hash    TEXT PRIMARY KEY,
    username      TEXT        NOT NULL,
    plan_id       UUID        NOT NULL REFERENCES tb_order_plan_revision (plan_id),
    content_hash  TEXT        NOT NULL,
    issued_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at    TIMESTAMPTZ NOT NULL,
    consumed_at   TIMESTAMPTZ
);
CREATE INDEX tb_approval_nonce_plan ON tb_approval_nonce (plan_id);
