#!/usr/bin/env bash
# 명령줄에서 API를 쓰기 위한 로그인 도우미 (데이터 CSV 적재, 백테스트 등).
# 사용:
#   source scripts/api.sh
#   api_login                      # 사용자 이름·비밀번호·인증 앱 코드를 물어본다
#   api -F provider=csv -F file=@bars.csv /api/data/bars
#   api -H 'Content-Type: application/json' -d '{...}' /api/backtests
#   api_logout
# 세션 쿠키는 ~/.trading-api/cookies 에 둔다 (권한 600). 세션은 유휴 30분, 최대 12시간.
# 계획 승인과 정지 해제는 화면에서 한다 (TOTP 재인증 + 1회용 승인 키).

API_BASE="${API_BASE:-http://localhost:8080}"
API_DIR="${HOME}/.trading-api"
API_JAR="${API_DIR}/cookies"

_api_xsrf() {
  awk '$6 == "XSRF-TOKEN" { print $7 }' "$API_JAR" 2>/dev/null | tail -1
}

api() {
  local path="${*: -1}"
  local args=("${@:1:$#-1}")
  curl -sS -b "$API_JAR" -c "$API_JAR" -H "X-XSRF-TOKEN: $(_api_xsrf)" "${args[@]}" "${API_BASE}${path}"
  echo
}

api_login() {
  mkdir -p "$API_DIR" && chmod 700 "$API_DIR"
  rm -f "$API_JAR"; (umask 077; : > "$API_JAR")
  curl -sS -o /dev/null -b "$API_JAR" -c "$API_JAR" "${API_BASE}/api/auth/state"
  local user pass code
  read -r -p "사용자 이름: " user
  read -r -s -p "비밀번호: " pass; echo
  user="${user//\\/\\\\}"; user="${user//\"/\\\"}"
  pass="${pass//\\/\\\\}"; pass="${pass//\"/\\\"}"
  api -H 'Content-Type: application/json' \
    -d "{\"username\":\"${user}\",\"password\":\"${pass}\"}" /api/auth/login
  unset pass
  read -r -p "인증 앱 코드: " code
  api -H 'Content-Type: application/json' -d "{\"code\":\"${code}\"}" /api/auth/totp
}

api_logout() {
  api -X POST /api/auth/logout
  rm -f "$API_JAR"
}
