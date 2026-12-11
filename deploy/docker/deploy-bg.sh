#!/usr/bin/env bash
# Blue/Green 컨테이너 배포. 사용: deploy-bg.sh <prod|dev> <image>
#
# 새 색을 띄워 직접 헬스체크 → nginx upstream 전환 → nginx 경유 헬스체크 → 옛 색 종료.
# 어느 단계에서 실패해도 트래픽은 옛 색에 남는다(전환 전 실패면 아예 안 넘어가고, 전환 후 실패면 upstream 원복).
# 롤백: deploy-bg.sh <env> "$(cat $STATE_DIR/<env>.previous)"
#
# nginx 쪽 전제: upstream 블록이 이 스크립트가 쓰는 파일을 include 한다.
#   upstream baseball_dev { include /etc/nginx/baseball/dev-upstream.conf; }   # 내용: server 127.0.0.1:9090;
#   location / { proxy_pass http://baseball_dev; ... }
set -euo pipefail

ENV_NAME=${1:?usage: deploy-bg.sh <prod|dev> <image>}
IMAGE=${2:?usage: deploy-bg.sh <prod|dev> <image>}

case "$ENV_NAME" in
  prod) PORTS=(8080 8081); APP_PORT=8080; HOST=numbers-baseball.com
        DEFAULT_ENV_FILE=/home/ubuntu/baseball.env;     DEFAULT_HEAP="-Xms256m -Xmx768m" ;;
  dev)  PORTS=(9090 9091); APP_PORT=9090; HOST=dev.numbers-baseball.com
        DEFAULT_ENV_FILE=/home/ubuntu/baseball-dev.env; DEFAULT_HEAP="-Xms128m -Xmx384m" ;;
  *) echo "unknown env: $ENV_NAME" >&2; exit 2 ;;
esac

# 아래 기본값은 EC2 기준. 로컬 검증 때만 환경 변수로 바꾼다.
ENV_FILE=${ENV_FILE:-$DEFAULT_ENV_FILE}
HEAP=${HEAP:-$DEFAULT_HEAP}
UPSTREAM_FILE=${UPSTREAM_FILE:-/etc/nginx/baseball/$ENV_NAME-upstream.conf}
NGINX_RELOAD=${NGINX_RELOAD:-"sudo nginx -t && sudo systemctl reload nginx"}
VERIFY_URL=${VERIFY_URL:-https://$HOST/actuator/health}
VERIFY_CURL_OPTS=${VERIFY_CURL_OPTS:-"-k --resolve $HOST:443:127.0.0.1"}
LOG_DIR=${LOG_DIR:-/home/ubuntu/logs}
STATE_DIR=${STATE_DIR:-/home/ubuntu/deploy}
LOCK_FILE=${LOCK_FILE:-/tmp/baseball-deploy.lock}
DRAIN_SECONDS=${DRAIN_SECONDS:-5}
RUN_USER=${RUN_USER:-$(id -u):$(id -g)}

log() { echo "$(date +%T) [$ENV_NAME] $*"; }
name() { echo "baseball-$ENV_NAME-$1"; }
healthy() { grep -q '"status":"UP"' <<< "$(curl -fsS --max-time 3 "$@" 2>/dev/null)"; }

# prod·dev 가 같은 호스트에서 동시에 배포되면 JVM 이 4개까지 뜬다. 호스트 단위로 한 번에 하나만.
exec 9>"$LOCK_FILE"
flock -w 600 9

if [[ -f "$UPSTREAM_FILE" ]]; then
  ACTIVE=$(grep -oE '[0-9]+;' "$UPSTREAM_FILE" | tr -d ';')
else
  ACTIVE=${PORTS[0]}   # 최초 전환: 기존 systemd 서비스가 첫 포트에서 돌고 있다
fi
IDLE=$([[ "$ACTIVE" == "${PORTS[0]}" ]] && echo "${PORTS[1]}" || echo "${PORTS[0]}")
log "active=$ACTIVE idle=$IDLE image=$IMAGE"

discard_new() { docker rm -f "$(name "$IDLE")" >/dev/null 2>&1 || true; }

restore_upstream() {
  if [[ -f "$UPSTREAM_FILE.bak" ]]; then cp "$UPSTREAM_FILE.bak" "$UPSTREAM_FILE"; else rm -f "$UPSTREAM_FILE"; fi
  eval "$NGINX_RELOAD" || log "경고: upstream 원복 후 nginx reload 실패 — 수동 확인 필요"
}

discard_new
# --user: 호스트 로그 디렉터리 소유자(ubuntu)로 쓰기 위해. root 로 돌리지 않는다.
docker run -d --name "$(name "$IDLE")" --restart unless-stopped \
  --user "$RUN_USER" \
  --env-file "$ENV_FILE" \
  -e SPRING_PROFILES_ACTIVE="$ENV_NAME" \
  -e JAVA_TOOL_OPTIONS="$HEAP" \
  -p "127.0.0.1:$IDLE:$APP_PORT" \
  -v "$LOG_DIR:/logs" \
  "$IMAGE" --logging.file.name="/logs/server-$ENV_NAME-$IDLE.log" >/dev/null \
  || { log "실패: 컨테이너 생성. 전환하지 않음"; discard_new; exit 1; }

ok=false
for _ in $(seq 1 60); do
  if healthy "http://127.0.0.1:$IDLE/actuator/health"; then ok=true; break; fi
  sleep 1
done
if [[ "$ok" != true ]]; then
  log "실패: 새 색($IDLE) 헬스체크 60초 초과. 전환하지 않음"
  docker logs --tail 30 "$(name "$IDLE")" 2>&1 || true
  discard_new
  exit 1
fi
log "새 색 UP"

if [[ -f "$UPSTREAM_FILE" ]]; then cp "$UPSTREAM_FILE" "$UPSTREAM_FILE.bak"; else rm -f "$UPSTREAM_FILE.bak"; fi
echo "server 127.0.0.1:$IDLE;" > "$UPSTREAM_FILE"
if ! eval "$NGINX_RELOAD"; then
  log "실패: nginx reload. upstream 원복"
  restore_upstream; discard_new; exit 1
fi

ok=false
for _ in 1 2 3 4 5; do
  # shellcheck disable=SC2086 # 옵션 문자열은 단어 분리가 의도
  if healthy $VERIFY_CURL_OPTS "$VERIFY_URL"; then ok=true; break; fi
  sleep 1
done
if [[ "$ok" != true ]]; then
  log "실패: nginx 경유 헬스체크. upstream 원복"
  restore_upstream; discard_new; exit 1
fi
log "전환 완료 → $IDLE"

# reload 전의 nginx 워커가 옛 포트로 보낸 요청이 끝날 시간. 옛 컨테이너는 graceful shutdown(Boot 3.4 기본) 후 내려간다.
sleep "$DRAIN_SECONDS"
mkdir -p "$STATE_DIR"
if docker inspect "$(name "$ACTIVE")" >/dev/null 2>&1; then
  docker inspect --format '{{.Config.Image}}' "$(name "$ACTIVE")" > "$STATE_DIR/$ENV_NAME.previous"
  docker stop -t 40 "$(name "$ACTIVE")" >/dev/null
  docker rm "$(name "$ACTIVE")" >/dev/null
  log "옛 색($ACTIVE) 종료"
else
  log "옛 색($ACTIVE)은 컨테이너가 아님(최초 전환). systemd 서비스는 수동으로 stop·disable"
fi
