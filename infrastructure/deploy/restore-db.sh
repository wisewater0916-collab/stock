#!/usr/bin/env bash
# 배포 전 백업(pg_dump -Fc)으로 DB를 되돌린다. 손으로만 실행한다.
#
#   infrastructure/deploy/restore-db.sh /var/backups/trading/predeploy/<파일>.dump [되돌릴 커밋 SHA]
#
# 백엔드를 멈추고 → 백업 무결성 확인 → trading DB를 지우고 다시 만든 뒤 복원 → (SHA가 있으면 그 이미지로) 백엔드를 다시 띄운다.
set -euo pipefail
FILE=${1:?usage: restore-db.sh <backup.dump> [commit-sha]}
SHA=${2:-}
APP_DIR=${APP_DIR:-/opt/stock}
cd "$APP_DIR"
export COMPOSE_FILE=docker-compose.yml:docker-compose.prod.yml

[[ -f "$FILE" ]] || { echo "백업 파일이 없다: $FILE"; exit 1; }
[[ -f "$FILE.sha256" ]] && sha256sum -c "$FILE.sha256"
read -r -p "trading DB를 $FILE 내용으로 덮어쓴다. 계속하려면 RESTORE 입력: " answer
[[ "$answer" == "RESTORE" ]] || { echo "취소"; exit 1; }

docker compose stop backend
docker compose exec -T db psql -U trading -d postgres -v ON_ERROR_STOP=1 \
  -c "DROP DATABASE IF EXISTS trading WITH (FORCE)" -c "CREATE DATABASE trading OWNER trading"
docker compose exec -T db pg_restore -U trading -d trading --no-owner --exit-on-error < "$FILE"
if [[ -n "$SHA" ]]; then
  docker tag "stock-backend:$SHA" stock-backend:current
  sed -i "s/^GIT_COMMIT=.*/GIT_COMMIT=$SHA/" .env
  echo "$SHA" > .deployed-commit
fi
docker compose up -d --no-build backend
echo "복원 완료. 상태: curl -s localhost:${STOCK_HTTP_PORT:-8080}/actuator/health  (.env 의 STOCK_HTTP_PORT)"
