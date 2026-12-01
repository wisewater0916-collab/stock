# AI 미국주식 자동매매 시스템

설계 기준: `ai_stock_trading_design_v0.11_claude` (사용자 PC `D:\temp\stock`).
확정 결정: D002 일봉(장 마감 후 하루 한 번 판단), D005 AI는 veto 전용, D029 PAPER 가상 자본 1,000만원.

> 이 저장소에는 **실계좌 주문 경로가 없다.** 증권사 키·실전 endpoint는 어떤 설정에도 존재하지 않으며,
> LIVE 전환은 설계서 20장의 별도 배포 절차와 Gate 승인 이후에만 다룬다.

## 현재 구현 범위

설계서 18장 기준 Phase 1(기반 + 시점 데이터)과 Phase 2(백테스트 + 전략)의 핵심을 먼저 만들었다.
그 위에 PAPER 집행 경로(Phase 3 핵심)와 17A 첫 필수 장애 시험, 일일 운영(보호 주문 갱신·손실 한도·스케줄러), 로그인(비밀번호+TOTP)과 운영 화면(Vue)을 올렸다.

| 영역 | 내용 | 설계서 |
|---|---|---|
| 공통 | `TradingClock`(재생/시스템 시계), BigDecimal 금액 규칙, SHA-256 hash chain | 1.2, 13.1 |
| 캘린더 | NYSE 규칙 기반 휴장·조기폐장·서머타임, 임시 휴장 목록 | 5장, 16장 |
| 시점 데이터 | 일봉 revision(`available_at`), 기업행위 revision, 시점별 유니버스, 품질 검증, `MarketView` 시점 봉인 | 5.1, 5.3, 8.3 |
| 지표 | SMA, Wilder RSI/ATR, 평균 거래대금·거래량 (순수 함수) | 6장 |
| 전략 | STR001 Trend Pullback, 진입 필터(veto·실적 제한) 인터페이스 | 8.1, 7.2 |
| 리스크 | 9.1 사이징, 9.2 한도(STR001 sleeve 1.5%/3종목), 9.3 사전 검증, 손실 한도·낙폭 단계 | 9장, 8A.3 |
| 백테스트 | 장전 DAY 지정가 체결 모델(BASE/CONSERVATIVE), 같은 봉 손절 보수 처리, E1/E2 청산 계층, T+1 결제, SPY 벤치마크, 11.3 지표, 결정론 이벤트 해시 | 8A.1, 9.6A, 11장 |
| 저장 | Flyway 스키마, revision·원본·감사 테이블 추가 전용 트리거, CSV 적재, manifest 생성·재현 검증, 백테스트 결과 저장 | 13장 |
| PAPER 집행 | 계좌 권한 상태(APP/HANDOVER/MANUAL/RETURNING), 계획 revision·canonical 해시·승인, 리스크 재검증 + 예약 + Order Intent + Outbox 단일 트랜잭션, 단일 Execution Gateway(계좌 lease, 전송 전 DISPATCHING 커밋, 불명확하면 UNRESOLVED·재전송 금지), PaperBroker(장애 주입), Broker Inbox 중복 제거, 현금 원장·포지션, 대사 | 2A, 10, 10B |
| PAPER 일일 운영 | 마감 작업(세션 체결 → 동기화 → 대사 → NAV·손실 한도 → 다음 세션 계획), 개장 전 작업(승인 계획 예약 → 보호 STOP 갱신 → 제출 → coverage), E1/E2 청산 계층, 정지 사유 여러 개 관리, Quartz JDBC 스케줄러와 작업 단계 기록 | 3장, 9.2, 9.7, 9.8, 16장 |
| 로그인·화면 | 비밀번호 + TOTP 2단계 로그인(5회 실패 15분 잠금, 코드 재사용 금지), 세션 고정 방지·유휴 30분·절대 12시간·전체 세션 폐기, CSRF, 승인 nonce(TOTP 재인증, 5분·1회용, 사용자·계획·해시에 묶임), 감사 기록. Vue 화면: 대시보드(NAV 차트·정지 해제), 계획 승인, 주문 | 14장, 17장 |
| 운영 | Docker Compose(2 vCPU/4GB 메모리 상한), WAL 아카이브, base backup 스크립트, GitHub Actions CI | 4장, 16장 |

## 구조

```
backend/src/main/java/com/trading/
├── common/       Clock, Money, Hashing, MyBatis 타입 핸들러
├── marketdata/   DailyBar, CorporateAction, NyseCalendar, PitDataset(MarketView), BarValidator
│   └── persistence/  CSV 적재, manifest 서비스, 매퍼 인터페이스
├── analysis/     Indicators
├── strategy/     TradingStrategy, EntryFilter, str001/
├── risk/         RiskPolicy, RiskEngine, LossGuard, CostModel
├── backtest/     BacktestEngine, PerformanceCalculator
│   └── persistence/  BacktestService, 매퍼 인터페이스
├── execution/    계좌·계획·승인·Inbox·대사 (persistence/ExecutionMapper)
├── executiongateway/  단일 Execution Gateway, PaperBroker, PaperSessionRunner
├── operations/   일일 운영 작업(DailyOperationsService), 작업 실행 기록, Quartz 배선
└── api/          REST (데이터 적재, manifest, 백테스트)

backend/src/main/resources/mapper/   MyBatis SQL (XML). namespace = 매퍼 인터페이스, statement id = 메서드 이름
```

ArchUnit 시험으로 경계를 강제한다: `strategy`/`risk`/`analysis`는 Spring·DB·웹에 의존하지 않고,
결정 로직은 `Instant.now()`를 직접 호출하지 않는다 (재현성).

## 실행

```bash
cp .env.example .env
# .env 에서 DB_PASSWORD 변경, 그리고
#   TRADING_SECRET_KEY=$(openssl rand -base64 32)   ← TOTP 비밀 암호화 키. 잃어버리면 TOTP 재등록, 백업 필수
#   TRADING_SETUP_TOKEN=$(openssl rand -hex 16)     ← 최초 운영자 등록에만 사용
docker compose up -d --build
```

서버는 호스트의 `127.0.0.1:8080`에만 열린다. 내 PC에서 `ssh -L 8080:localhost:8080 <서버>`로 터널을 연 뒤
브라우저에서 `http://localhost:8080`을 연다.

1. 처음 열면 **운영자 계정 만들기** 화면이 나온다. 설정 토큰(`TRADING_SETUP_TOKEN`), 사용자 이름, 비밀번호(12자 이상)를 넣고
   인증 앱(Google Authenticator, 1Password 등)으로 QR을 찍은 뒤 6자리 코드를 넣으면 끝난다. 이후 설정 화면은 닫힌다.
2. 이후에는 비밀번호 → 인증 앱 코드 순서로 로그인한다. 5번 틀리면 15분 잠긴다.
3. 모든 API는 로그인 세션이 필요하다. 명령줄에서는 `scripts/api.sh`를 쓴다 (아래).

### 데이터 적재 (제공처 중립 CSV)

데이터 제공처는 Phase 0에서 확정한다(D009). 그 전까지는 아래 CSV로 적재한다. 원본은 해시와 함께 불변 저장되고, 값이 바뀐 행만 새 revision이 된다.

| 파일 | 헤더 |
|---|---|
| 일봉 | `symbol,date,open,high,low,close,volume[,published_at]` (원가격) |
| 기업행위 | `symbol,ex_date,type,value,published_at` (`type` = `SPLIT`/`CASH_DIVIDEND`) |
| 유니버스 | `universe,symbol,added_on,removed_on,published_at` |

`published_at`이 없는 과거 일봉은 `RESEARCH_BACKFILL` 모드에서 "장 마감 + 2시간"을 `available_at`으로 쓰고 `ASSUMED_LAG`로 표시한다.

```bash
source scripts/api.sh
api_login                                   # 사용자 이름·비밀번호·인증 앱 코드

api -F provider=csv -F file=@universe.csv /api/data/universe
api -F provider=csv -F file=@bars.csv /api/data/bars
api -F provider=csv -F file=@actions.csv /api/data/corporate-actions

# manifest: 유니버스 + 레짐 지수(SPY)를 기간·knowledge cutoff로 고정
api -H 'Content-Type: application/json' \
  -d '{"provider":"csv","universe":"SP500","from":"2015-01-02","to":"2024-12-31","extraSymbols":["SPY"]}' /api/data/manifests

# 백테스트 (exitTier: E1_NEXT_OPEN | E2_STOP_RATCHET, fillModel: BASE | CONSERVATIVE, costMultiplier: 비용 스트레스)
api -H 'Content-Type: application/json' \
  -d '{"manifestId":"<id>","start":"2016-01-04","end":"2024-12-31","exitTier":"E1_NEXT_OPEN","fillModel":"BASE"}' /api/backtests
api /api/backtests/<runId>
api_logout
```

### PAPER 일일 운영

```bash
# .env 에 TRADING_MODE=PAPER, TRADING_SCHEDULER_ENABLED=true 를 넣고 다시 띄운다
docker compose up -d --build
```

매일 할 일은 일봉 CSV 적재(마감 2시간 뒤부터, `scripts/api.sh`)와 화면에서 계획 승인뿐이다. 나머지는 스케줄러가 뉴욕 캘린더에 맞춰 돈다.

- **대시보드**: 계좌 상태, 현금, NAV 차트(최근 30세션), 보유, 최근 작업, 정지 사유. `EXTERNAL_ORDER`·`DRAWDOWN_HALT`·`PRE_OPEN_MISSED`는
  원인을 확인한 뒤 인증 앱 코드로 해제한다. 나머지 정지는 원인이 풀리면 자동으로 해제된다.
- **주문 계획 승인**: 항목·근거·내용 해시를 확인하고 인증 앱 코드를 넣어 승인한다. 화면은 코드로 5분짜리 1회용 승인 키를 받아
  화면에 보인 해시와 함께 보낸다. 승인자는 로그인한 사용자로 기록된다.
- **주문**: PAPER 브로커 주문 상태.
- **모든 세션 종료**: 기기 분실·의심 접속 시 대시보드 아래 버튼 (인증 앱 코드 필요).

승인 마감은 개장 90분 전, 제출은 개장 60분 전부터 15분 전까지다. 그 창을 놓치면 그날은 제출하지 않는다.

### 화면 개발

```bash
cd frontend && npm ci && npm run dev    # http://localhost:5173, /api는 8080으로 전달
```

운영 이미지는 `npm run build` 결과를 백엔드 static 리소스로 넣어 같은 출처에서 제공한다 (CSP `default-src 'self'`).

## 시험

```bash
cd backend
mvn test                                                     # 단위·상태·결정론·아키텍처 시험
TEST_DB_URL=jdbc:postgresql://localhost:5432/trading_test mvn test   # + PostgreSQL 통합 시험
```

주요 시험: 시점 데이터(늦은 정정·미공개 분할·유니버스 편출), 사이징 속성 시험(5,000개 무작위 입력에서 한도 초과 0건),
백테스트 결정론(같은 입력 → 같은 이벤트 해시), 시험 종료 후 공개된 정정이 결과를 바꾸지 않음, 같은 봉 손절, 지정가 1틱 통과 규칙,
추가 전용 테이블 UPDATE/DELETE 거부, manifest 재현 검증.

## 구현 중 정한 사항 (설계서에 없는 세부)

`docs/adr/0001-phase1-implementation-choices.md` 참고.
