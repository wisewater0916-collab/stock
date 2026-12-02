# 서버 배포 (CD)

main에 머지된 커밋이 CI를 통과하면 GitHub Actions(`.github/workflows/cd.yml`)가 백엔드 이미지를 빌드해
GHCR(`ghcr.io/wisewater0916-collab/stock-backend:main`)에 올린다. 서버는 5분마다 그 이미지를 확인해서
커밋이 바뀌었으면 스스로 배포한다. **GitHub이 서버에 접속하지 않는다.** 그래서 서버 방화벽은 SSH를 내 IP로만 열어 둘 수 있다.

```
PR 머지 → ci (시험) 통과 → cd: 이미지 빌드 → GHCR에 :<커밋>, :main 게시
서버 (systemd 타이머, 5분마다 pull-deploy.sh)
  → :main 의 커밋 라벨이 마지막 배포와 다르면: 그 커밋의 compose 파일·스크립트를 받아 갱신
  → deploy.sh: 설정 검사 → 배포 전 DB 백업(pg_dump) → 새 이미지로 교체(Flyway 마이그레이션)
  → 헬스 체크 → 실패하면 직전 이미지로 자동 복귀 (DB는 자동 복원하지 않음), 그 커밋은 다시 시도하지 않음
```

- 서버는 빌드하지 않는다. 2 vCPU / 4GB에서 Maven·npm 빌드는 운영 중인 앱·DB와 메모리를 다툰다.
- 자동 배포는 `TRADING_MODE`가 `BACKTEST`/`PAPER`일 때만 한다. 그 밖의 값이면 deploy.sh가 멈춘다.
- 앱·DB 포트는 외부에 열지 않는다. 앱은 서버의 `127.0.0.1:${STOCK_HTTP_PORT}`(기본 8080)에만 열린다.
  접속은 SSH 터널 `ssh -L 8081:localhost:8081 root@<서버>` 후 `http://localhost:8081` (포트 8081일 때).
- 다른 서비스가 이미 도는 서버여도 된다: 준비 스크립트는 기존 Docker를 재시작하지 않고, 꺼진 ufw를 켜지 않는다. 8080이 이미 쓰이면 `STOCK_HTTP_PORT`를 바꾼다.
- 비밀 값은 서버 `/opt/stock/.env`에만 있다. GitHub에는 서버 접속 정보가 없다.

## 처음 한 번: 준비 (사람이 할 일)

### 1. Vultr 화면

- **Firewall 그룹**: SSH(22)는 내 IP로만 열어 둔 그대로 둔다. 8080·5432는 열지 않는다.
- **Automatic Backups**(유료, 서버 요금의 약 20%): 켜 두기를 권한다. 배포 전 백업은 같은 디스크에 있어 서버를 잃으면 함께 잃는다.
- 내 PC 키로 root 접속이 되는 것을 확인한 뒤 `/etc/ssh/sshd_config`에 `PasswordAuthentication no`를 넣고 `systemctl restart ssh`.

### 2. 서버 준비 (Ubuntu 24.04, root)

```bash
curl -fsSLO https://raw.githubusercontent.com/wisewater0916-collab/stock/main/infrastructure/deploy/server-setup.sh
sudo bash server-setup.sh
```

스왑 2GB, Docker·Compose, `deploy` 사용자, `/opt/stock`(배포 파일 포함), `/var/backups/trading`, 방화벽(ufw, SSH만),
자동 배포 타이머(`stock-pull-deploy.timer`), 일 1회 base backup cron을 만든다. 다시 실행해도 된다.

### 3. 서버 `.env` 작성 (`/opt/stock/.env`)

저장소에 올리지 않는 비밀 값은 이 파일에만 둔다. 소유자 `deploy`, 권한 600.

```bash
COMPOSE_FILE=docker-compose.yml:docker-compose.prod.yml
DB_PASSWORD=<openssl rand -base64 24>
GIT_COMMIT=dev                       # 배포 스크립트가 갱신한다
TRADING_MODE=PAPER
TRADING_SCHEDULER_ENABLED=true
TRADING_SECRET_KEY=<openssl rand -base64 32>   # 잃어버리면 TOTP 재등록. 서버 밖에도 안전하게 보관
TRADING_SETUP_TOKEN=<openssl rand -hex 16>     # 첫 운영자 등록 후 비워도 됨
COOKIE_SECURE=true
STOCK_HTTP_PORT=8081                 # 서버의 8080을 다른 서비스가 쓰고 있을 때. 비어 있으면 8080
EODHD_API_KEY=<EODHD API 토큰>        # 일봉 자동 수집 (D009). 비어 있으면 수집이 꺼진다
```

`.env`가 생기면 타이머가 다음 확인 때(5분 이내) 첫 배포를 한다. `COMPOSE_FILE` 줄 덕분에 서버에서 `cd /opt/stock && docker compose ps` 처럼 바로 쓸 수 있다.

### 4. GHCR 패키지를 Public으로 (한 번)

첫 이미지가 올라가면(Actions → **cd** 성공 후) GitHub 프로필 → **Packages** → `stock-backend` → **Package settings** →
**Change visibility** → Public. 저장소가 공개라 이미지도 공개해도 되고, 그러면 서버에 GitHub 토큰을 둘 필요가 없다.
(비공개로 두려면 서버에서 deploy 사용자로 `read:packages` 권한 토큰으로 `docker login ghcr.io` 해 둔다.)

첫 이미지는 이 변경이 main에 머지되면 자동으로 만들어진다. 바로 만들려면 Actions → **cd** → **Run workflow**.

### 5. 첫 배포 확인

```bash
sudo systemctl start stock-pull-deploy           # 5분 기다리지 않고 바로
journalctl -u stock-pull-deploy -n 100 --no-pager
curl -s localhost:8081/actuator/health           # {"status":"UP"}  (STOCK_HTTP_PORT)
cat /opt/stock/.deployed-commit
```

그다음 PC에서 `ssh -L 8081:localhost:8081 root@<서버>` 후 `http://localhost:8081`에서 첫 운영자를 등록한다 (`.env`의 `TRADING_SETUP_TOKEN` 필요).

## 운영

| 상황 | 방법 |
|---|---|
| 배포 | PR을 main에 머지. CI·이미지 게시 후 서버가 5분 안에 가져간다 |
| 지금 바로 배포 확인 | `sudo systemctl start stock-pull-deploy` |
| 로그 | `journalctl -u stock-pull-deploy -n 200` (배포), `cd /opt/stock && docker compose logs --tail=200 backend` (앱) |
| 자동 배포 잠시 멈춤 | `touch /opt/stock/.deploy-paused` (다시 켜기: 파일 삭제) |
| 실패한 커밋 다시 시도 | `sudo -u deploy FORCE=1 /opt/stock/infrastructure/deploy/pull-deploy.sh` |
| 이전 버전으로 | `docker image ls stock-backend`에서 커밋을 골라 `.deploy-paused`를 만든 뒤 `sudo -u deploy /opt/stock/infrastructure/deploy/deploy.sh <커밋>` (최근 5개 보관) |
| DB 되돌리기 | `infrastructure/deploy/restore-db.sh /var/backups/trading/predeploy/<파일>.dump [커밋]` (확인 입력 필요) |
| 배포 전 백업 | `/var/backups/trading/predeploy/` 최근 14개. 일 1회 base backup은 `/var/backups/trading/base/` |
| 배포 시각 | 개장 전 작업(개장 60~15분 전 주문 제출) 중 배포되면 그 작업이 끊길 수 있다. 머지는 한국 낮 시간에 |

배포가 실패하면 deploy.sh는 직전 이미지로 되돌리고, 그 커밋은 `.failed-commits`에 적혀 다시 시도하지 않는다.
다음 커밋이 머지되면 그 커밋으로 다시 배포를 시도한다. 새 버전이 이미 DB 마이그레이션을 적용했다면 옛 이미지는 대개 그대로 동작하지만
(Flyway는 미래 버전을 무시), 스키마가 호환되지 않으면 위 DB 되돌리기를 쓴다.

백업은 같은 서버 디스크에만 있다. 그때까지는 Vultr Automatic Backups가 대신하고, 오프사이트 복사(`BACKUP_REMOTE`, 예: Vultr Object Storage)는 다음 단계다.

## 일봉 데이터 (EODHD, D009)

### 키 넣기

1. [eodhd.com](https://eodhd.com/pricing)에서 **EOD Historical (All-World)** 개인 플랜 결제 (월 $19.99, 연 $199).
2. 대시보드의 API 토큰을 서버 `/opt/stock/.env`에 `EODHD_API_KEY=...`로 넣는다. 저장소·채팅에는 넣지 않는다.
3. 적용: `cd /opt/stock && docker compose up -d backend` (다음 배포 때도 적용된다). 로그에 `automatic daily bar ingestion ON (provider eodhd)`가 보이면 켜진 것.

키가 있으면 PAPER 마감 작업(뉴욕 마감 + 2시간, 한국 시각 아침 7~8시)이 첫 단계로 그 세션 일봉·분할·배당을 받는다.
아직 공개 전이면 `WAITING_DATA`로 5분마다 다시 시도한다.

### 무료 플랜으로 먼저 점검하기 (선택)

EODHD 무료 플랜은 **하루 20콜, 최근 1년, 일괄 API 없음**이다. 매일 자동 수집은 일괄 API를 쓰므로 무료 키로는 끄고,
종목별 API로 몇 종목만 받아 연동을 확인한다. 종목 하나에 3콜(분할·배당·일봉)이므로 하루에 최대 6종목.

1. 서버 `.env`에 `EODHD_API_KEY=<무료 토큰>`, `EODHD_AUTO_SYNC=false` 를 넣고 `docker compose up -d backend`.
   로그에 `automatic ingestion is OFF (EODHD_AUTO_SYNC=false)` 가 보이면 된다.
2. PC에서 SSH 터널을 연 상태로 (시작일은 1년 이내):
   ```bash
   source scripts/api.sh && API_BASE=http://localhost:8081 api_login
   api -H 'Content-Type: application/json' -d '{"symbols":["SPY","AAPL"],"from":"2026-11-01"}' /api/data/feed/backfill
   api /api/data/feed/backfill     # running=false, failed=0, barsInserted > 0 이면 성공
   ```
3. 값 확인: 서버에서
   `docker compose exec db psql -U trading -c "SELECT symbol, trade_date, close_price, volume, availability_basis FROM tb_daily_bar_revision WHERE provider='eodhd' ORDER BY trade_date DESC LIMIT 10;"`
   종가가 증권사 앱·차트의 **수정 전 종가**와 같으면 정상.
4. 유료 플랜으로 올린 뒤: `.env`의 `EODHD_API_KEY`를 유료 토큰으로 바꾸고(같은 계정이면 토큰이 같을 수 있다) `EODHD_AUTO_SYNC=true`
   (또는 줄 삭제) 후 `docker compose up -d backend`. 무료로 받은 데이터는 그대로 두면 된다: 같은 값은 새 revision을 만들지 않는다.

`/api/data/feed/sync`(수동 재수집)는 일괄 API를 쓰므로 무료 키로는 HTTP 403이 난다.

### 과거 데이터 백필 (한 번)

PC에서 SSH 터널을 연 상태로:

```bash
source scripts/api.sh && API_BASE=http://localhost:8081 api_login
# 유니버스 종목 전부 (유니버스를 먼저 적재해야 한다) + SPY, 2005-01-03부터 마지막 마감 세션까지
api -H 'Content-Type: application/json' -d '{"universe":"SP500","symbols":["SPY"]}' /api/data/feed/backfill
# 진행 확인
api /api/data/feed/backfill
```

`from`/`to`(YYYY-MM-DD)로 기간을 바꿀 수 있다. 종목 500개 기준 약 1,500콜, 수십 분. 중간에 멈춰도 다시 돌리면 받은 원본은 건너뛴다.

### 수동 재수집

자동 수집이 dead-letter가 됐거나 확인하고 싶을 때: `api -X POST '/api/data/feed/sync?session=2026-12-01'`
(아직 공개 전이면 409).

### 확인 포인트

- 분할 종목의 원가격이 맞는지 한 번 확인한다. 예: NVDA 2024-06-07 종가가 약 1208.88(분할 전 원가격)로 저장돼야 한다.
