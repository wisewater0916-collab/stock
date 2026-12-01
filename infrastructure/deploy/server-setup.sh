#!/usr/bin/env bash
# 서버 최초 준비 (Ubuntu 22.04/24.04 기준, root로 한 번 실행). docs/deploy.md 1단계.
#
#   sudo bash server-setup.sh "<GitHub Actions 배포용 공개키 한 줄>"
#
# 하는 일: 스왑 2GB, Docker 엔진·Compose 설치, 배포 사용자(deploy) 생성, /opt/stock·백업 폴더, 방화벽(SSH만 허용),
#          일 1회 base backup cron 등록. 앱 포트(8080)와 DB 포트는 외부에 열지 않는다.
set -euo pipefail
PUBKEY=${1:?usage: server-setup.sh "<ssh public key>"}
DEPLOY_USER=${DEPLOY_USER:-deploy}
APP_DIR=${APP_DIR:-/opt/stock}
BACKUP_ROOT=${BACKUP_ROOT:-/var/backups/trading}

. /etc/os-release
[[ "${ID:-}" == "ubuntu" ]] || echo "경고: Ubuntu가 아니다 ($PRETTY_NAME). Docker 설치 단계를 직접 확인할 것"

# 0) 스왑 2GB. Vultr 등 클라우드 이미지는 스왑이 없다. 4GB에서 DB 1GB + 앱 1.5GB + 배포 중 이미지 적재가
#    겹칠 때 OOM으로 DB가 죽지 않게 하는 안전판 (평소에는 거의 쓰지 않도록 swappiness 10)
if ! swapon --show | grep -q .; then
  fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
  grep -q '^/swapfile ' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
  echo 'vm.swappiness=10' > /etc/sysctl.d/99-stock-swap.conf && sysctl -q -p /etc/sysctl.d/99-stock-swap.conf
fi

# 1) Docker 공식 저장소에서 엔진 + compose 플러그인
if ! command -v docker >/dev/null; then
  apt-get update -q
  apt-get install -y -q ca-certificates curl
  install -m 0755 -d /etc/apt/keyrings
  curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
  chmod a+r /etc/apt/keyrings/docker.asc
  echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu ${VERSION_CODENAME} stable" \
    > /etc/apt/sources.list.d/docker.list
  apt-get update -q
  apt-get install -y -q docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
fi
apt-get install -y -q curl ufw
systemctl enable --now docker

# 컨테이너 로그가 디스크를 채우지 않도록
if [[ ! -f /etc/docker/daemon.json ]]; then
  cat > /etc/docker/daemon.json <<'JSON'
{ "log-driver": "json-file", "log-opts": { "max-size": "20m", "max-file": "5" } }
JSON
  systemctl restart docker
fi

# 2) 배포 사용자. docker 그룹은 사실상 root 권한이므로 이 키는 배포 전용으로만 쓴다
id "$DEPLOY_USER" >/dev/null 2>&1 || useradd --create-home --shell /bin/bash "$DEPLOY_USER"
usermod -aG docker "$DEPLOY_USER"
install -d -m 700 -o "$DEPLOY_USER" -g "$DEPLOY_USER" "/home/$DEPLOY_USER/.ssh"
AUTH="/home/$DEPLOY_USER/.ssh/authorized_keys"
touch "$AUTH"
grep -qxF "$PUBKEY" "$AUTH" || echo "$PUBKEY" >> "$AUTH"
chown "$DEPLOY_USER:$DEPLOY_USER" "$AUTH"; chmod 600 "$AUTH"

# 3) 폴더
install -d -o "$DEPLOY_USER" -g "$DEPLOY_USER" "$APP_DIR" "$BACKUP_ROOT" "$BACKUP_ROOT/predeploy"

# 4) 방화벽: SSH만. Vultr Ubuntu 이미지는 ufw가 이미 켜져 있고 22만 열려 있다 (그대로 유지). (Docker가 공개한 포트는 ufw를 우회하므로 compose에서 127.0.0.1에만 바인딩한다)
ufw allow OpenSSH
ufw --force enable

# 5) 일 1회 base backup (UTC 22:30 = 미국 장 마감 후)
CRON=/etc/cron.d/stock-base-backup
echo "30 22 * * * $DEPLOY_USER cd $APP_DIR && BACKUP_DIR=$BACKUP_ROOT/base ./infrastructure/backup/base-backup.sh >> $BACKUP_ROOT/base-backup.log 2>&1" > "$CRON"
chmod 644 "$CRON"

echo
echo "완료. 다음: $APP_DIR/.env 작성 (docs/deploy.md 2단계)"
echo "GitHub 시크릿 DEPLOY_KNOWN_HOSTS 값 (다른 PC에서 ssh-keyscan으로 얻은 값과 일치하는지 확인):"
ssh-keyscan -t ed25519 localhost 2>/dev/null | sed "s/^localhost/<서버 IP 또는 도메인>/"
