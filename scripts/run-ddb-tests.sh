#!/usr/bin/env bash
set -euo pipefail

if [[ -n "${DYNAMODB_ENDPOINT:-}" ]]; then
  exec clojure -M:test --focus-meta :integration
fi

PORT=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1]); s.close()')
MOTO_LOG=$(mktemp)
moto_server -H 127.0.0.1 -p "$PORT" >"$MOTO_LOG" 2>&1 &
MOTO_PID=$!
trap 'kill "$MOTO_PID" 2>/dev/null || true; rm -f "$MOTO_LOG"' EXIT

for _ in $(seq 1 50); do
  if curl -fsS "http://127.0.0.1:${PORT}/moto-api/" >/dev/null 2>&1; then
    break
  fi
  sleep 0.2
done

if ! curl -fsS "http://127.0.0.1:${PORT}/moto-api/" >/dev/null 2>&1; then
  echo "moto_server failed to start:" >&2
  cat "$MOTO_LOG" >&2
  exit 1
fi

DYNAMODB_ENDPOINT="http://127.0.0.1:${PORT}" \
AWS_REGION="ap-northeast-1" \
AWS_ACCESS_KEY_ID="testing" \
AWS_SECRET_ACCESS_KEY="testing" \
clojure -M:test --focus-meta :integration
