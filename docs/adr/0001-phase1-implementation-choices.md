# ADR 0001: 1단계 구현 세부 결정

상태: 제안 (PR 리뷰에서 확정)

설계서 v0.11이 정하지 않았거나 Phase 0 결과를 기다리는 항목을 구현하면서 정한 임시 기준이다.
바꾸려면 이 문서를 갱신하고 관련 시험을 함께 고친다.

| # | 항목 | 결정 | 이유 / 후속 |
|---|---|---|---|
| 1 | Java 버전 | Java 21 (설계서는 17, 21 LTS 검토) | 서버에서 Docker로 실행하므로 런타임 제약이 없고 record·패턴 매칭을 쓴다 |
| 2 | DB 접근 | MyBatis XML 매퍼 (설계서 "MyBatis 유지"). SQL은 `resources/mapper/**/*.xml`, 인터페이스 메서드 이름 = statement id. 단순 CRUD는 JPA 병행(#26) | 시점 SQL을 그대로 드러내기 위해. 메서드↔XML id 1:1과 애너테이션 SQL 금지는 시험으로 강제. 시험 코드의 확인 조회도 `TestQueryMapper` + `src/test/resources/mapper/test/*.xml`로 같은 방식을 쓴다 (`classpath*:`로 main·test 매퍼를 모두 읽음) |
| 3 | 데이터 제공처 | 제공처 중립 CSV 적재 | D009(제공처)는 Phase 0 확정. 어댑터는 제공처 결정 후 추가 |
| 4 | 종목 식별 | `symbol` 문자열 | 티커 변경 이력(TB_SYMBOL_HISTORY)은 제공처 확정 후 instrument_id로 전환 |
| 5 | 환율 | 고정 환율 설정값(기본 1,400) | `tb_fx_rate` 스키마만 준비. 일별 환율 적재는 후속. USD 성과는 영향 없음, KRW 환산만 근사 |
| 6 | 레짐 지수 | SPY 종가 > 200일선을 S&P 500 프록시로 사용 | 지수 원자료 확보 시 교체 가능(파라미터) |
| 7 | 실적 발표 제한 | `EntryFilter` 인터페이스만 제공, 데이터 없음 | 실적 일정 데이터 확보 전에는 백테스트에 반영되지 않는다. 결과 해석 시 주의 |
| 8 | STR001 지정가 | 범위 상단(전일 종가 +0.3%)을 지정가로 사용 | 범위는 승인 계획에 기록. 사이징은 상단(최악 진입가) 기준 |
| 9 | 손절가 | 최악 진입가 − 2 × ATR(14), 계획 시점에 고정 | 설계서 8.1 "진입가 − 2×ATR"에서 진입가를 최악 진입가로 해석(보수적) |
| 10 | STR001 한도 | open risk 1.5%, 최대 3종목, 일일 신규 위험 1.5% | 8A.3 sleeve 값을 독립 정책으로 고정 |
| 11 | 체결 모델 | BASE: 시가 ≤ 지정가면 시가 체결, 아니면 저가가 1틱 통과 시 지정가. 참여율 상한 = 20일 평균 거래량 × 1% | CONSERVATIVE는 항상 지정가 체결 + 참여율 절반 |
| 12 | 같은 봉 손절 | 진입 당일 저가 ≤ 손절가면 손절로 처리, `ambiguousFills`로 집계 | 8A.1 보수적 경로 |
| 13 | E2 청산 | 청산 신호 후 stop을 직전 종가 × (1 − 0.3%)로 끌어올리고 매 세션 재조정 | 9.6A. Phase 0에서 계층 확정 전까지 E1·E2를 모두 돌려 비교 |
| 14 | 결제 | 매도 대금 T+1 이후 사용, 매수는 체결일 즉시 차감 | 보수적. 증권사 재사용 규칙은 Phase 0 확인 |
| 15 | 비용 | 수수료 0.25%, SEC 수수료 0.00278%, 시가·손절 슬리피지 0.05% | 증권사 확정 후 실제 체결로 보정 |
| 16 | 벤치마크 | SPY 첫 세션 시가 매수, 조정 종가로 평가(배당 재투자 근사) | 동일 현금흐름 비교. 노출 맞춤 벤치마크는 후속 |
| 17 | 낙폭 −12% HALTED | 한 번 걸리면 백테스트 끝까지 신규 진입 정지 | 설계서 "사람 검토 전 해제 금지"를 백테스트에서 보수적으로 반영 |
| 18 | API 인증 | 미구현. 127.0.0.1 바인딩으로만 노출 | 17장 비밀번호+TOTP는 승인 화면과 함께 PAPER 단계에서 구현 |

## PAPER 집행 (PR 2)

| # | 항목 | 결정 | 이유 / 후속 |
|---|---|---|---|
| 19 | DB 접근 (집행) | MyBatis 매퍼 `ExecutionMapper` + `mapper/execution/ExecutionMapper.xml` (#2와 통일). 세션 캐시는 `local-cache-scope: statement` | 행 잠금(FOR UPDATE) 뒤 재조회가 캐시된 이전 결과를 받지 않게. `JdbcTemplate`/`JdbcClient` 사용은 ArchUnit으로 금지 |
| 20 | PaperBroker | 프로세스 메모리 모의 브로커, client_order_id 멱등, 장애 주입(응답 유실·연결 거부·중복 전달). 세션 S가 끝나고 S 일봉이 적재되면 `PaperSessionRunner`가 그 일봉으로 체결·만료시킨다 | 재시작 시 브로커 상태가 사라져 다음 대사가 불일치로 신규 진입을 막는다. 장기 PAPER 운영 전 영속화 또는 증권사 모의계좌로 교체 |
| 21 | 전략 청산 주문 | 계좌별 `exit_tier`. E1(기본): 다음 세션 시가 MARKET 매도. E2: 매도 주문 없이 보호 stop을 직전 종가 × (1 − 0.3%)로 끌어올리고, 이후 세션마다 승인 없이 다시 올린다(내리지 않음) | 청산 계층(D025)은 Phase 0에서 확정. 백테스트 E1/E2와 같은 규칙 |
| 22 | 계획 내용 저장 | canonical JSON을 TEXT로 저장 | JSONB는 키 순서를 바꿔 해시 재계산이 깨진다 |
| 23 | 예약 시 수량 | 승인 수량보다 리스크 허용량이 작으면 그 항목을 실행하지 않음 (수량 축소 없음) | 10.2 "더 작은 수량도 새 revision" |
| 24 | Gateway 단일성 | 계좌별 lease(5분). 만료 전 다른 인스턴스는 인수 불가 | 자동 failover 금지(2A.2). 수동 takeover 절차는 후속 |
| 25 | PAPER 손실 한도 | 장 마감 NAV를 `tb_nav_daily`에 한 번 기록(추가 전용)하고, 기록 전체를 백테스트와 같은 `LossGuard`에 다시 넣어 단계를 정한다. 전일 손실 → 다음 세션 하루 진입 정지, 낙폭 −12% → 사람이 풀 때까지 정지, HALF_RISK·5일 손실 → 위험률 0.5배 | 종가가 없는 보유 종목은 마지막 종가(없으면 평균단가)로 평가하고 `unpriced_symbols`에 남긴다 |

## DB 접근 분담 (2026-12-01 사용자 결정: JPA 병행)

| # | 항목 | 결정 | 이유 / 후속 |
|---|---|---|---|
| 26 | JPA·MyBatis 분담 | **MyBatis**: 시점 데이터(marketdata), 백테스트, 주문 집행(execution, executiongateway). **JPA(Spring Data)**: 사용자·인증·설정·화면용 단순 CRUD 테이블 | 테이블마다 소유 방식은 하나. 같은 행을 둘이 함께 쓰면 영속성 컨텍스트가 FOR UPDATE 뒤 옛 값을 줄 수 있어서. 스키마는 Flyway만 바꾸고 JPA는 `ddl-auto: validate`. 핵심 패키지의 JPA 의존은 ArchUnit으로 금지 |

## PAPER 일일 운영 (PR 3)

| # | 항목 | 결정 | 이유 / 후속 |
|---|---|---|---|
| 27 | 보호 주문 | 개장 전에 보유 포지션마다 그 세션의 DAY STOP 매도를 하나 낸다. 한 포지션에 살아 있는 매도는 항상 하나 (E1 청산 매도가 있으면 보호를 내지 않음). 이전 세션 매도가 끝났다고 확인되지 않으면 겹쳐 내지 않는다 | 9.8 "DAY 보호는 PAPER에서 검증", 9.4 중첩 매도 금지. **한계:** 진입 체결 당일 남은 시간은 보호가 없다(다음 세션부터). 브로커 보호 기능은 Phase 0(F1–F5)에서 확인 |
| 28 | 보호 coverage | 제출 후 브로커 접수가 확인된 이번 세션 매도 잔량 ≥ 보유량이어야 PROTECTED. 아니면 `PROTECTION_DEGRADED`로 신규 진입 정지 + SEV-1 로그, 다음 갱신에서 덮이면 자동 해제 | 9.7. 경보 채널(텔레그램)은 후속 |
| 29 | 진입 정지 사유 | 사유를 `tb_account_halt`에 여러 개 동시에 둔다. 각 사유는 건 쪽이 푼다: 대사(UNRESOLVED_ORDER, RECONCILIATION_MISMATCH), 손실 한도(PRIOR_DAY_LOSS), 보호(PROTECTION_DEGRADED), 운영(PRE_OPEN_MISSED). EXTERNAL_ORDER·DRAWDOWN_HALT는 사람만 푼다 | 한 사유가 풀리며 다른 사유까지 지우는 일을 막는다. 사람 해제 API는 인증과 함께 PR 4 |
| 30 | 운영 시각 | 마감 + 데이터 지연(2시간) 후 마감 작업, 승인 마감 = 개장 90분 전, 개장 전 작업 = 개장 60분 전 ~ 15분 전. 이 창을 놓치면 늦게 제출하지 않고 SKIPPED_LATE (보유가 있으면 PRE_OPEN_MISSED 정지) | 3장 일과(21:00/22:00 KST)를 뉴욕 캘린더 기준으로 옮김. 16.1 늦은 catch-up 금지 |
| 31 | 스케줄러 | Quartz JDBC JobStore에 driver 하나(5분 주기, 동시 실행 금지, misfire는 다음 주기). 작업은 `tb_job_run`의 run_key(작업·계좌·세션)로 한 번만 성공, 단계는 `tb_job_step`에 기록. 실패는 5회까지 재시도 후 dead-letter, 데이터 미적재(WAITING_DATA)는 횟수에 세지 않음 | 4장 Quartz, 16.1. 기본 꺼짐(`TRADING_SCHEDULER_ENABLED=true`로 켬) |
| 32 | 운영 계좌 | PAPER 프로세스당 계좌 하나(`PAPER_ACCOUNT_ID`, 없으면 시작 시 7,142.857143 USD로 생성) | PaperBroker가 계좌 하나만 흉내 낸다 |
| 33 | 승인 API | `/api/paper/plans/{id}/approve`는 화면에 보인 content hash를 같이 받아야 한다 | PR 4에서 로그인과 승인 nonce 뒤로 옮김 (#36) |

## 로그인과 운영 화면 (PR 4)

| # | 항목 | 결정 | 이유 / 후속 |
|---|---|---|---|
| 34 | 인증 방식 | 운영자 1명, 비밀번호(BCrypt 12, 12자 이상) + TOTP(RFC 6238, SHA1·6자리·30초, ±1 구간) 2단계. 5회 실패 시 15분 잠금, 원격 주소별 15분 20회 제한, 이미 쓴 TOTP 구간 재사용 금지. 사용자 테이블은 JPA(#26 단순 CRUD) | 17장. 네트워크 노출은 그대로 127.0.0.1 + SSH 터널(또는 TLS 역방향 프록시) |
| 35 | TOTP 비밀 보관 | AES-256-GCM으로 암호화해 DB에 저장, 키는 `TRADING_SECRET_KEY`(base64 32바이트, DB 밖). 최초 등록은 `TRADING_SETUP_TOKEN`을 아는 사람만, TOTP가 켜진 사용자가 생기면 닫힘 | 키 분실 시 TOTP 재등록 필요. 키 교체 절차는 운영 runbook에서 |
| 36 | 승인 nonce | 승인 전에 TOTP 재인증으로 nonce 발급(32바이트 난수, SHA-256만 저장, 5분, 1회용, 사용자·계획 revision·내용 해시에 묶임). 승인 트랜잭션 안에서 조건부 UPDATE로 소비. 승인자는 세션 사용자 | 14장. 정지 해제·전체 세션 폐기도 TOTP 재확인 |
| 37 | 세션 | 서버 세션(쿠키 `TRADING_SESSION`, HttpOnly·Secure·SameSite=Strict), 로그인 완료 시 세션 ID 교체, 유휴 30분·절대 12시간, 사용자별 `sessions_valid_after` 이전 세션 무효. CSRF는 XSRF-TOKEN 쿠키 → X-XSRF-TOKEN 헤더 | 단일 인스턴스라 세션 저장소를 따로 두지 않는다 |
| 38 | 화면 | Vue 3 + TypeScript + Vite, 해시 라우팅, 상태 관리 라이브러리 없음, NAV 차트 Lightweight Charts. 빌드 결과를 백엔드 static으로 같은 출처 제공, CSP `default-src 'self'` | 화면에서 풀 수 있는 정지는 EXTERNAL_ORDER·DRAWDOWN_HALT·PRE_OPEN_MISSED만 (나머지는 원인 해소 시 자동) |

## 일봉 자동 수집 (D009 EODHD, 2026-12-01 사용자 결정)

| # | 항목 | 결정 | 이유 / 후속 |
|---|---|---|---|
| 39 | 제공처 | EODHD EOD Historical (월 $19.99, 연납 $199). 키는 서버 `.env`의 `EODHD_API_KEY`, 제공처 이름 `eodhd`(`DATA_PROVIDER` 기본값) | 예산 안에서 30년+ 이력·상장폐지 종목·원가격 OHLC·분할/배당·하루치 일괄 API를 모두 충족. Tiingo Power($30)는 예산 초과·상장폐지 지원 불명확, Massive 무료는 2년 이력뿐 |
| 40 | 저장 형태 | OHLC는 EODHD 원가격 그대로. EODHD volume은 분할 반영값이라 **알려진 분할 비율로 나눠 원 거래량**으로 저장. 배당은 `unadjustedValue`(분할 미반영 원 금액) 우선. 조정 계열은 기존대로 `AdjustedSeries`가 시점에 알려진 기업행위로 만든다 | 원가격 + 기업행위 revision 모델(5.1) 유지. adjusted_close는 미래 배당이 섞이므로 쓰지 않는다 |
| 41 | 운영 수집 | PAPER 마감 작업의 첫 단계 `market-data`: 그날 분할·배당(거래소 전체) → 그 세션 일봉(그 세션 편입 종목 + SPY + 보유 종목, 일괄 API 1회) → 직전 5세션 재확인. 필수 종목이 빠지거나 받은 비율 < 90%면 WAITING_DATA로 기다린다(재시도 횟수에 세지 않음). available_at = 최초 수신 시각(FIRST_SEEN) | EODHD는 마감 후 약 15분 안에 갱신하고 마감 작업은 마감 + 2시간에 돈다. 요청 비용은 하루 약 600×6 콜 (한도 10만) |
| 42 | 정정 | EODHD는 정정 시 덮어쓰고 이력을 주지 않는다. 매일 직전 5세션을 다시 받아 값이 바뀐 봉만 새 revision(FIRST_SEEN)으로 쌓는다. 받은 원본은 모두 `tb_raw_payload`에 해시로 보관 | 5.1 revision 원칙. 6세션 이상 지난 정정은 백필을 다시 돌려야 잡힌다 |
| 43 | 백필 | `POST /api/data/feed/backfill` (유니버스에 한 번이라도 속했던 종목 전부 + 지정 종목, 기본 2005-01-03부터). 종목마다 분할·배당 이력 → 기간 일봉을 받아 RESEARCH_BACKFILL(마감 + 2시간, ASSUMED_LAG)로 적재. 분할·배당은 배당락일(첫 거래일) 개장에 알려졌다고 본다. 백그라운드 스레드 하나, 다시 돌려도 같은 원본은 건너뛴다 | 실제 발표는 더 이르므로 미래 정보가 섞이지 않는 보수적 가정. 진행 상황은 메모리(`GET /api/data/feed/backfill`), 결과는 감사 로그 |
| 44 | 기업행위 중복 | 같은 (종목, 기준일, 유형)의 최신 revision과 값이 같으면 새 revision을 만들지 않는다 (CSV 적재 포함) | 매일 같은 분할·배당을 다시 받으므로 |
| 45 | 티커 표기 | 내부는 점 표기(BRK.B), EODHD는 BRK-B.US | |

**알려진 한계 (후속):**
- **시점별 S&P 500 구성(유니버스)은 EODHD EOD 플랜에 없다.** 유니버스가 비어 있으면 SPY만 수집되고 계획에 후보가 나오지 않는다. 구성 이력 출처를 정해 `tb_universe_membership`에 넣어야 한다 (현재 구성만 쓰면 생존 편향).
- 분할이 계획(전날 저녁)과 체결(다음 날 개장) 사이에 일어나면 원가격 지정가가 분할 전 기준이다. 예정 분할 확인(개장 전 점검)은 후속.
- EODHD는 이름이 바뀐 종목의 이력을 새 티커로 옮긴다. 예전 티커는 빈 결과가 나올 수 있다 (백필 실패 목록에 남음).
