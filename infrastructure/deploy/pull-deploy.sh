#!/usr/bin/env bash
# 서버가 새 버전을 가져와 배포한다. systemd 타이머(stock-pull-deploy.timer)가 5분마다 deploy 사용자로 실행한다.
# 손으로 바로 돌리려면:  sudo systemctl start stock-pull-deploy   (로그: journalctl -u stock-pull-deploy -n 100)
#
# 1) ghcr.io/<owner>/stock-backend:main 을 pull (바뀐 게 없으면 manifest 확인만 한다)
# 2) 이미지 라벨(org.opencontainers.image.revision)의 커밋이 마지막 배포와 같으면 끝
# 3) 그 커밋의 compose 파일·스크립트를 GitHub에서 받아 갱신하고 deploy.sh <커밋> 실행
#    (백업 → 교체 → 헬스 체크 → 실패 시 직전 이미지로 복귀). 실패한 커밋은 다시 시도하지 않는다 (FORCE=1로 재시도)
# 멈추고 싶으면 APP_DIR에 .deploy-paused 파일을 만든다.
set -euo pipefail

# 이 파일은 실행 중에 새 버전으로 덮어써질 수 있다. bash가 함수 전체를 먼저 읽도록 본문을 함수에 둔다.
main() {
  local APP_DIR=${APP_DIR:-/opt/stock}
  local REPO=${REPO:-wisewater0916-collab/stock}
  local IMAGE=${REGISTRY_IMAGE:-ghcr.io/wisewater0916-collab/stock-backend}
  local CHANNEL=${CHANNEL:-main}
  cd "$APP_DIR"

  exec 9>"$APP_DIR/.pull-deploy.lock"
  flock -n 9 || { echo "다른 배포가 진행 중. 건너뜀"; return 0; }
  [[ -f .env ]] || { echo "$APP_DIR/.env 가 아직 없다. 건너뜀 (docs/deploy.md 3단계)"; return 0; }
  [[ -f .deploy-paused ]] && { echo "자동 배포 일시 중지 중 (.deploy-paused). 건너뜀"; return 0; }

  if ! docker pull -q "$IMAGE:$CHANNEL" >/dev/null; then
    echo "ERROR: $IMAGE:$CHANNEL 를 받지 못했다. GHCR 패키지가 Private이면 Public으로 바꾸거나 docker login ghcr.io 가 필요하다"
    return 1
  fi
  local sha
  sha=$(docker image inspect -f '{{ index .Config.Labels "org.opencontainers.image.revision" }}' "$IMAGE:$CHANNEL")
  [[ "$sha" =~ ^[0-9a-f]{40}([0-9a-f]{24})?$ ]] || { echo "ERROR: 이미지에 커밋 라벨이 없다: '$sha'"; return 1; }

  local current
  current=$(cat .deployed-commit 2>/dev/null || true)
  [[ "$sha" == "$current" ]] && return 0
  if grep -qxF "$sha" .failed-commits 2>/dev/null && [[ "${FORCE:-}" != 1 ]]; then
    echo "커밋 $sha 은 전에 배포에 실패했다. 건너뜀 (다시 하려면 FORCE=1)"
    return 0
  fi
  echo "새 버전 발견: ${current:-없음} → $sha"

  # 그 커밋 기준의 배포 파일 (compose, infrastructure/) 로 갱신. .env 와 데이터는 건드리지 않는다
  local tmp
  tmp=$(mktemp -d)
  trap 'rm -rf "$tmp"' RETURN
  curl -fsSL --retry 3 "https://codeload.github.com/$REPO/tar.gz/$sha" \
    | tar -xz -C "$tmp" --strip-components=1 --wildcards \
        '*/docker-compose.yml' '*/docker-compose.prod.yml' '*/.env.example' '*/infrastructure/*'
  cp -a "$tmp"/. "$APP_DIR"/

  docker tag "$IMAGE:$CHANNEL" "stock-backend:$sha"
  if ! "$APP_DIR/infrastructure/deploy/deploy.sh" "$sha"; then
    echo "$sha" >> .failed-commits
    echo "ERROR: $sha 배포 실패 (기록: $APP_DIR/.failed-commits)"
    return 1
  fi
}

main "$@"; exit $?
