#!/usr/bin/env bash
# 일 1회 base backup (설계서 16장 Backup/Replication). cron 예: 30 22 * * * /opt/stock/infrastructure/backup/base-backup.sh
# 백업과 WAL 아카이브는 다른 장애 도메인(오프사이트)으로 복사해야 한다. 복사 대상은 BACKUP_REMOTE로 지정한다.
set -euo pipefail
STAMP=$(date -u +%Y%m%dT%H%M%SZ)
DEST=${BACKUP_DIR:-/var/backups/trading}/$STAMP
mkdir -p "$DEST"
docker compose exec -T db pg_basebackup -U trading -D - -Ft -z -X fetch > "$DEST/base.tar.gz"
sha256sum "$DEST/base.tar.gz" > "$DEST/base.tar.gz.sha256"
if [[ -n "${BACKUP_REMOTE:-}" ]]; then
  rsync -a "$DEST" "$BACKUP_REMOTE/"
fi
echo "base backup written to $DEST"
