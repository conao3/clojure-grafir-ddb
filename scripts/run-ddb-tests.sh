#!/usr/bin/env bash
set -euo pipefail

if [[ -n "${DYNAMODB_ENDPOINT:-}" ]]; then
  if [[ "${GRAFIR_DDB_ALLOW_REMOTE_TESTS:-}" != "1" ]]; then
    if ! python3 - "$DYNAMODB_ENDPOINT" <<'CHECK_PY'
import ipaddress, sys, urllib.parse
host = (urllib.parse.urlparse(sys.argv[1]).hostname or "").lower()
if host == "localhost":
    sys.exit(0)
try:
    sys.exit(0 if ipaddress.ip_address(host).is_loopback else 1)
except ValueError:
    sys.exit(1)
CHECK_PY
    then
      echo "Refusing to run destructive integration tests against non-loopback DYNAMODB_ENDPOINT=${DYNAMODB_ENDPOINT} without GRAFIR_DDB_ALLOW_REMOTE_TESTS=1" >&2
      exit 1
    fi
  fi
  exec clojure -M:test --focus-meta :integration
fi

MOTO_LOG=$(mktemp)
MOTO_PID=""
cleanup() {
  if [[ -n "$MOTO_PID" ]]; then
    kill "$MOTO_PID" 2>/dev/null || true
  fi
  rm -f "$MOTO_LOG"
}
trap cleanup EXIT

STARTED=0
PORT=""
for _attempt in 1 2 3; do
  PORT=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1]); s.close()')
  : >"$MOTO_LOG"
  moto_server -H 127.0.0.1 -p "$PORT" >"$MOTO_LOG" 2>&1 &
  MOTO_PID=$!

  for _ in $(seq 1 50); do
    if ! kill -0 "$MOTO_PID" 2>/dev/null; then
      break
    fi
    if curl -fsS "http://127.0.0.1:${PORT}/moto-api/" >/dev/null 2>&1; then
      STARTED=1
      break 2
    fi
    sleep 0.2
  done

  kill "$MOTO_PID" 2>/dev/null || true
  wait "$MOTO_PID" 2>/dev/null || true
  MOTO_PID=""
done

if [[ "$STARTED" -ne 1 ]]; then
  echo "moto_server failed to start:" >&2
  cat "$MOTO_LOG" >&2
  exit 1
fi

DYNAMODB_ENDPOINT="http://127.0.0.1:${PORT}" \
AWS_REGION="ap-northeast-1" \
AWS_ACCESS_KEY_ID="testing" \
AWS_SECRET_ACCESS_KEY="testing" \
clojure -M:test --focus-meta :integration
