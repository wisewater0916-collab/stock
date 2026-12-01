# 서버 배포 (CD)

main에 머지된 커밋이 CI를 통과하면 GitHub Actions(`.github/workflows/cd.yml`)가 서버에 자동 배포한다.

```
PR 머지 → ci (시험) 통과 → cd: 이미지 빌드(Actions) → SSH로 이미지·compose 파일 전송
        → 서버 deploy.sh: 설정 검사 → 배포 전 DB 백업(pg_dump) → 새 이미지로 교체(Flyway 마이그레이션)
        → 헬스 체크 → 실패하면 직전 이미지로 자동 복귀 (DB는 자동 복원하지 않음)
```

- 서버는 빌드하지 않는다. 2 vCPU / 4GB에서 Maven·npm 빌드는 운영 중인 앱·DB와 메모리를 다툰다.
- 이미지 레지스트리를 쓰지 않는다 (`docker save | ssh | docker load`). 서버에 GitHub 토큰을 둘 필요가 없다.
- 자동 배포는 `TRADING_MODE`가 `BACKTEST`/`PAPER`일 때만 한다. 그 밖의 값이면 deploy.sh가 멈춘다.
- 앱(8080)·DB 포트는 외부에 열지 않는다. 접속은 SSH 터널 `ssh -L 8080:localhost:8080 deploy@<서버>` 후 `http://localhost:8080`.
- 저장소 변수 `DEPLOY_ENABLED=true`를 두기 전에는 cd 워크플로가 건너뛴다 (아래 준비가 끝난 뒤 켠다).

## 처음 한 번: 준비 (사람이 할 일)

### 1. 배포용 SSH 키 만들기 (내 PC)

```bash
ssh-keygen -t ed25519 -f ~/.ssh/stock_deploy -N "" -C "github-actions-deploy"
```

`stock_deploy`(개인키)는 GitHub 시크릿에만 넣고, `stock_deploy.pub`(공개키)는 서버에 등록한다.

### 2. 서버 준비 (Vultr, Ubuntu 24.04 LTS x64, root)

Vultr에서 확인할 것:
- **Firewall 그룹**: 쓰고 있다면 인바운드는 TCP 22만 둔다. GitHub Actions 러너 IP는 매번 바뀌므로 22를 내 IP로만 좁히면 자동 배포가 막힌다
  (좁히고 싶으면 비밀번호 로그인을 끄는 쪽으로 보호한다, 아래). 8080·5432는 열지 않는다.
- **Automatic Backups**(유료, 서버 요금의 약 20%): 켜 두기를 권한다. 아래 백업은 같은 디스크에 있어 서버를 잃으면 함께 잃는다.
  Vultr 백업이 그 사이 오프사이트 역할을 한다.
- Vultr 이미지는 root 비밀번호 로그인이 켜져 있다. 내 PC 키로 접속되는 것을 확인한 뒤
  `/etc/ssh/sshd_config`에 `PasswordAuthentication no`를 넣고 `systemctl restart ssh` 하기를 권한다.


```bash
curl -fsSLO https://raw.githubusercontent.com/wisewater0916-collab/stock/main/infrastructure/deploy/server-setup.sh
sudo bash server-setup.sh "$(cat stock_deploy.pub 의 내용)"
```

스왑 2GB, Docker·Compose 설치, `deploy` 사용자(공개키 등록), `/opt/stock`, `/var/backups/trading`, 방화벽(SSH만), 일 1회 base backup cron을 만든다.
마지막에 출력되는 호스트 키 줄을 3단계 `DEPLOY_KNOWN_HOSTS`에 쓴다.

### 3. 서버 `.env` 작성 (`/opt/stock/.env`, deploy 사용자로)

저장소에 올리지 않는 비밀 값은 이 파일에만 둔다. `chmod 600 /opt/stock/.env`.

```bash
COMPOSE_FILE=docker-compose.yml:docker-compose.prod.yml
DB_PASSWORD=<openssl rand -base64 24>
GIT_COMMIT=dev                       # 배포 스크립트가 갱신한다
TRADING_MODE=PAPER
TRADING_SCHEDULER_ENABLED=true
# 로그인 기능(PR 4) 머지 후 필수
TRADING_SECRET_KEY=<openssl rand -base64 32>   # 잃어버리면 TOTP 재등록. 서버 밖에도 안전하게 보관
TRADING_SETUP_TOKEN=<openssl rand -hex 16>     # 첫 운영자 등록 후 비워도 됨
COOKIE_SECURE=true
```

`COMPOSE_FILE` 줄 덕분에 서버에서 그냥 `docker compose ps`, `docker compose logs -f backend`를 쓰면 된다.

### 4. GitHub 설정 (Settings → Secrets and variables → Actions)

| 종류 | 이름 | 값 |
|---|---|---|
| Secret | `DEPLOY_HOST` | 서버 IP 또는 도메인 |
| Secret | `DEPLOY_USER` | `deploy` |
| Secret | `DEPLOY_SSH_KEY` | `~/.ssh/stock_deploy` 개인키 전체 |
| Secret | `DEPLOY_KNOWN_HOSTS` | `ssh-keyscan -t ed25519 <서버>` 결과 한 줄 (2단계 출력과 같은지 확인) |
| Secret (선택) | `DEPLOY_PORT` | SSH 포트가 22가 아니면 |
| Variable | `DEPLOY_ENABLED` | `true` (마지막에) |
| Variable (선택) | `DEPLOY_APP_DIR` | 기본 `/opt/stock` |

Settings → Environments → `production`에서 **Required reviewers**에 본인을 넣으면 배포마다 승인 버튼을 눌러야 진행된다 (권장: PAPER 운영 중 장 시간대 배포를 막고 싶을 때).

### 5. 첫 배포

Actions → **cd** → **Run workflow** (main). 성공하면 서버에서:

```bash
curl -s localhost:8080/actuator/health      # {"status":"UP"}
cat /opt/stock/.deployed-commit             # 배포된 커밋
```

## 운영

| 상황 | 방법 |
|---|---|
| 배포 | PR을 main에 머지 (CI 통과 시 자동) 또는 Actions → cd → Run workflow |
| 배포 시각 | 개장 전 작업(개장 60~15분 전 주문 제출) 중 배포하면 그 작업이 끊길 수 있다. 머지는 한국 낮 시간에 |
| 상태·로그 | `cd /opt/stock && docker compose ps && docker compose logs --tail=200 backend` |
| 이전 버전으로 | `docker image ls stock-backend`에서 커밋을 골라 `infrastructure/deploy/deploy.sh <커밋>` (최근 5개 보관) |
| DB 되돌리기 | `infrastructure/deploy/restore-db.sh /var/backups/trading/predeploy/<파일>.dump [커밋]` (확인 입력 필요) |
| 배포 전 백업 | `/var/backups/trading/predeploy/` 최근 14개 보관. 일 1회 base backup은 `/var/backups/trading/base/` |

배포가 실패하면 deploy.sh는 직전 이미지로 되돌리고 실패로 끝난다. 새 버전이 이미 DB 마이그레이션을 적용했다면
옛 이미지는 대개 그대로 동작하지만(Flyway는 미래 버전을 무시), 스키마가 호환되지 않으면 위 DB 되돌리기를 쓴다.

백업은 같은 서버 디스크에만 있다. 서버를 잃으면 백업도 잃는다. 그때까지는 Vultr Automatic Backups가 대신하고, 오프사이트 복사(`BACKUP_REMOTE`, 예: Vultr Object Storage)는 다음 단계다.
