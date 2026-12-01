#!/usr/bin/env bash
# 서버에서 실행하는 배포 스크립트 (pull-deploy.sh가 호출한다. 손으로 실행해도 된다).
#
#   infrastructure/deploy/deploy.sh <커밋 SHA>
#
# 전제: 이미지 stock-backend:<SHA> 가 이미 docker load 되어 있고, APP_DIR(기본 /opt/stock)에 .env 가 있다.
# 순서: 설정 검사 → 배포 전 DB 백업(pg_dump) → 이미지 교체(Flyway 마이그레이션은 앱 기동 시 실행) → 헬스 체크
#       → 실패하면 직전 이미지로 되돌린다. DB는 자동으로 되돌리지 않는다 (백업 파일 경로를 출력한다).
set -euo pipefail

SHA=${1:?usage: deploy.sh <commit-sha>}
APP_DIR=${APP_DIR:-/opt/stock}
BACKUP_DIR=${BACKUP_DIR:-/var/backups/trading}/predeploy
KEEP_BACKUPS=${KEEP_BACKUPS:-14}
KEEP_IMAGES=${KEEP_IMAGES:-5}
HEALTH_TIMEOUT=${HEALTH_TIMEOUT:-180}
IMAGE=stock-backend

cd "$APP_DIR"
export COMPOSE_FILE=docker-compose.yml:docker-compose.prod.yml
log() { echo "[deploy $(date -u +%H:%M:%SZ)] $*"; }

# 1) 설정 검사 -------------------------------------------------------------
[[ -f .env ]] || { log "ERROR: $APP_DIR/.env 가 없다 (.env.example 참고)"; exit 1; }
mode=$(grep -E '^TRADING_MODE=' .env | tail -1 | cut -d= -f2- | tr -d '"'"'"' ' || true)
case "${mode:-BACKTEST}" in
  BACKTEST|PAPER) ;;
  *) log "ERROR: TRADING_MODE=$mode. 자동 배포는 BACKTEST/PAPER에서만 한다 (LIVE는 설계서 20장 별도 절차)"; exit 1 ;;
esac
# 호스트 포트는 .env 의 STOCK_HTTP_PORT (docker-compose.yml과 같은 기본값 8080)
port=$(grep -E '^STOCK_HTTP_PORT=' .env | tail -1 | cut -d= -f2- | tr -d '"'"'"' ' || true)
HEALTH_URL=${HEALTH_URL:-http://127.0.0.1:${port:-8080}/actuator/health}
docker image inspect "$IMAGE:$SHA" >/dev/null || { log "ERROR: 이미지 $IMAGE:$SHA 가 없다"; exit 1; }
# .env 에 필수 값(DB_PASSWORD, TRADING_SECRET_KEY 등)이 빠졌으면 여기서 멈춘다
BACKEND_TAG=$SHA docker compose config -q

# 직전에 성공한 배포 (실패 시 되돌릴 대상)
prev_sha=$(cat .deployed-commit 2>/dev/null || true)
log "배포: ${prev_sha:-없음} → $SHA (mode=${mode:-BACKTEST})"

# 2) 배포 전 DB 백업 -------------------------------------------------------
backup_file=""
if [[ -n "$(docker compose ps -q --status running db 2>/dev/null)" ]]; then
  mkdir -p "$BACKUP_DIR"
  backup_file="$BACKUP_DIR/$(date -u +%Y%m%dT%H%M%SZ)_before_${SHA:0:12}.dump"
  log "DB 백업: $backup_file"
  docker compose exec -T db pg_dump -U trading -d trading -Fc > "$backup_file.partial"
  mv "$backup_file.partial" "$backup_file"
  sha256sum "$backup_file" > "$backup_file.sha256"
  ls -1t "$BACKUP_DIR"/*.dump 2>/dev/null | tail -n +$((KEEP_BACKUPS + 1)) | while read -r old; do
    rm -f "$old" "$old.sha256"
  done
else
  log "DB 컨테이너가 아직 없다 (첫 배포). 백업 생략"
fi

# 3) 이미지 교체 -----------------------------------------------------------
set_commit() {
  if grep -qE '^GIT_COMMIT=' .env; then sed -i "s/^GIT_COMMIT=.*/GIT_COMMIT=$1/" .env; else echo "GIT_COMMIT=$1" >> .env; fi
}
switch_to() {
  docker tag "$IMAGE:$1" "$IMAGE:current"
  set_commit "$1"
  docker compose up -d --no-build --remove-orphans
}

wait_healthy() {
  local deadline=$((SECONDS + HEALTH_TIMEOUT))
  while (( SECONDS < deadline )); do
    if curl -fsS --max-time 5 "$HEALTH_URL" 2>/dev/null | grep -q '"status":"UP"'; then return 0; fi
    sleep 5
  done
  return 1
}

log "교체 후 헬스 체크 (최대 ${HEALTH_TIMEOUT}s): $HEALTH_URL"
if switch_to "$SHA" && wait_healthy; then
  echo "$SHA" > .deployed-commit
  log "성공: $SHA"
else
  log "ERROR: 기동 또는 헬스 체크 실패. 최근 로그:"
  docker compose logs --tail=80 backend || true
  if [[ -n "$prev_sha" ]] && docker image inspect "$IMAGE:$prev_sha" >/dev/null 2>&1; then
    log "직전 이미지 $prev_sha 로 되돌린다"
    switch_to "$prev_sha" && wait_healthy && log "되돌림 완료 ($prev_sha 가동 중)" || log "ERROR: 되돌린 이미지도 헬스 체크 실패"
  fi
  if [[ -n "$backup_file" ]]; then
    log "새 버전이 DB 마이그레이션을 이미 적용했을 수 있다. 필요하면 백업으로 복원: infrastructure/deploy/restore-db.sh $backup_file"
  fi
  exit 1
fi

# 4) 오래된 이미지 정리 (current와 최근 KEEP_IMAGES개 유지) --------------------
docker image ls "$IMAGE" --format '{{.Tag}}' | grep -vE '^(current|<none>)$' \
  | while read -r tag; do echo "$(docker image inspect -f '{{.Created}}' "$IMAGE:$tag") $tag"; done \
  | sort -r | tail -n +$((KEEP_IMAGES + 1)) | awk '{print $2}' \
  | while read -r tag; do [[ "$tag" == "$SHA" || "$tag" == "$prev_sha" ]] || docker image rm "$IMAGE:$tag" >/dev/null || true; done
docker image prune -f >/dev/null || true
