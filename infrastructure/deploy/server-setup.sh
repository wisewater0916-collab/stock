#!/usr/bin/env bash
# 서버 최초 준비 (Ubuntu 22.04/24.04 기준, root로 한 번 실행). docs/deploy.md 1단계.
#
#   sudo bash server-setup.sh ["<deploy 사용자로 접속할 공개키 한 줄>"]
#
# 하는 일: 스왑 2GB, Docker 엔진·Compose 설치, 배포 사용자(deploy) 생성, /opt/stock·백업 폴더, 방화벽(SSH만 허용),
#          배포 파일 내려받기, 자동 배포 타이머(5분마다 새 이미지 확인), 일 1회 base backup cron.
#          앱 포트(8080)와 DB 포트는 외부에 열지 않는다. 다시 실행해도 된다.
#          다른 서비스가 이미 도는 서버에서도 쓸 수 있게: 이미 설치된 Docker는 재시작하지 않고, 꺼져 있는 ufw는 켜지 않는다.
set -euo pipefail
PUBKEY=${1:-}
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

# 1) Docker 공식 저장소에서 엔진 + compose 플러그인 (이미 있으면 건드리지 않는다)
fresh_docker=false
if ! command -v docker >/dev/null; then
  fresh_docker=true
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

# 컨테이너 로그가 디스크를 채우지 않도록. 새로 설치한 Docker에만 (기존 Docker 재시작은 돌고 있는 다른 컨테이너를 끊는다).
# stock 컨테이너는 docker-compose.yml 에서 따로 로그 크기를 제한한다
if $fresh_docker && [[ ! -f /etc/docker/daemon.json ]]; then
  cat > /etc/docker/daemon.json <<'JSON'
{ "log-driver": "json-file", "log-opts": { "max-size": "20m", "max-file": "5" } }
JSON
  systemctl restart docker
fi

# 2) 배포 사용자. docker 그룹은 사실상 root 권한이다
id "$DEPLOY_USER" >/dev/null 2>&1 || useradd --create-home --shell /bin/bash "$DEPLOY_USER"
usermod -aG docker "$DEPLOY_USER"
if [[ -n "$PUBKEY" ]]; then
  install -d -m 700 -o "$DEPLOY_USER" -g "$DEPLOY_USER" "/home/$DEPLOY_USER/.ssh"
  AUTH="/home/$DEPLOY_USER/.ssh/authorized_keys"
  touch "$AUTH"
  grep -qxF "$PUBKEY" "$AUTH" || echo "$PUBKEY" >> "$AUTH"
  chown "$DEPLOY_USER:$DEPLOY_USER" "$AUTH"; chmod 600 "$AUTH"
fi

# 3) 폴더
install -d -o "$DEPLOY_USER" -g "$DEPLOY_USER" "$APP_DIR" "$BACKUP_ROOT" "$BACKUP_ROOT/predeploy"

# 4) 방화벽: SSH만. Vultr Ubuntu 이미지는 ufw가 이미 켜져 있고 22만 열려 있다 (그대로 유지). (Docker가 공개한 포트는 ufw를 우회하므로 compose에서 127.0.0.1에만 바인딩한다)
# 이미 꺼져 있는 ufw를 켜면 같은 서버의 다른 서비스(예: tailscale) 접속이 막힐 수 있어 켜지 않고 알리기만 한다
if ufw status | grep -q "Status: active"; then
  ufw allow OpenSSH
else
  echo "참고: ufw가 꺼져 있다. 켜지 않았다 (Vultr 방화벽 그룹이 막아 주는지 확인)"
fi

# 5) 일 1회 base backup (UTC 22:30 = 미국 장 마감 후)
CRON=/etc/cron.d/stock-base-backup
echo "30 22 * * * $DEPLOY_USER cd $APP_DIR && BACKUP_DIR=$BACKUP_ROOT/base ./infrastructure/backup/base-backup.sh >> $BACKUP_ROOT/base-backup.log 2>&1" > "$CRON"
chmod 644 "$CRON"

# 6) 배포 파일 (compose, infrastructure/) 첫 내려받기. 이후에는 pull-deploy.sh가 배포할 커밋 기준으로 갱신한다
REPO=${REPO:-wisewater0916-collab/stock}
if [[ ! -f "$APP_DIR/infrastructure/deploy/pull-deploy.sh" ]]; then
  curl -fsSL "https://codeload.github.com/$REPO/tar.gz/main" \
    | sudo -u "$DEPLOY_USER" tar -xz -C "$APP_DIR" --strip-components=1 --wildcards \
        '*/docker-compose.yml' '*/docker-compose.prod.yml' '*/.env.example' '*/infrastructure/*'
fi

# 7) 자동 배포 타이머: 5분마다 GHCR의 stock-backend:main 을 확인해 커밋이 바뀌었으면 배포
cat > /etc/systemd/system/stock-pull-deploy.service <<UNIT
[Unit]
Description=Pull and deploy the latest stock-backend image
After=docker.service network-online.target
Wants=network-online.target

[Service]
Type=oneshot
User=$DEPLOY_USER
Environment=APP_DIR=$APP_DIR
ExecStart=$APP_DIR/infrastructure/deploy/pull-deploy.sh
TimeoutStartSec=20min
UNIT
cat > /etc/systemd/system/stock-pull-deploy.timer <<'UNIT'
[Unit]
Description=Check for a new stock-backend image every 5 minutes

[Timer]
OnBootSec=2min
OnUnitActiveSec=5min

[Install]
WantedBy=timers.target
UNIT
systemctl daemon-reload
systemctl enable --now stock-pull-deploy.timer

echo
echo "완료. 다음: $APP_DIR/.env 작성 (docs/deploy.md 3단계). .env가 생기면 타이머가 5분 안에 첫 배포를 한다"
echo "자동 배포 타이머: systemctl list-timers stock-pull-deploy.timer / 로그: journalctl -u stock-pull-deploy -n 100"
