#!/usr/bin/env bash
# Build the GraalVM native-image smoke binary (smoke/grafir/ddb/smoke_main.clj)
# in a temporary directory, run it offline (`explain`), and run it against an
# ephemeral moto_server (`e2e`). Set DYNAMODB_ENDPOINT to use another server.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

if [[ -n "${GRAALVM_HOME:-}" && -x "${GRAALVM_HOME}/bin/native-image" ]]; then
  NATIVE_IMAGE="${GRAALVM_HOME}/bin/native-image"
else
  NATIVE_IMAGE=$(command -v native-image || true)
fi
if [[ -z "$NATIVE_IMAGE" ]]; then
  echo "native-image not found: set GRAALVM_HOME or run inside nix develop" >&2
  exit 1
fi

BUILD=$(mktemp -d)
MOTO_PID=""
cleanup() {
  if [[ -n "$MOTO_PID" ]]; then kill "$MOTO_PID" 2>/dev/null || true; fi
  rm -rf "$BUILD"
}
trap cleanup EXIT

now_ms() {
  python3 -c 'import time; print(time.time_ns() // 1_000_000)'
}

# 1. AOT-compile the entrypoint and every namespace it loads. Direct linking
#    removes var indirection, and no namespace may emit a reflection warning.
mkdir -p "$BUILD/classes"
CP=$(clojure -Spath -M:smoke)
t0=$(now_ms)
java -cp "$CP:$BUILD/classes" \
  -Dclojure.compile.path="$BUILD/classes" \
  -Dclojure.compiler.direct-linking=true \
  clojure.main -e "(binding [*warn-on-reflection* true] (compile 'grafir.ddb.smoke-main))" \
  2>&1 | tee "$BUILD/aot.log"
if grep -q "Reflection warning" "$BUILD/aot.log"; then
  echo "AOT compilation emitted reflection warnings (see above)" >&2
  exit 1
fi
echo "AOT compile: $(($(now_ms) - t0)) ms"

# 2. Build the native image. Every AOT-compiled Clojure package is initialized
#    at build time (Clojure namespaces load through static initializers), so the
#    list is derived from the compiled class tree. No reflection or resource
#    configuration is needed: all interop is type-hinted and nothing is loaded
#    from the classpath at run time. `--no-fallback` is omitted because GraalVM
#    25 always builds a standalone image and warns that the option is ignored.
BUILD_TIME_PACKAGES=$(python3 -c 'import os, sys; print(",".join(sorted(e.name for e in os.scandir(sys.argv[1]) if e.is_dir())))' "$BUILD/classes")
echo "initialize at build time: $BUILD_TIME_PACKAGES"
t0=$(now_ms)
"$NATIVE_IMAGE" \
  -cp "$CP:$BUILD/classes" \
  --initialize-at-build-time="$BUILD_TIME_PACKAGES" \
  -H:+ReportExceptionStackTraces \
  -o "$BUILD/grafir-ddb-smoke" \
  grafir.ddb.smoke_main
BUILD_MS=$(($(now_ms) - t0))
SIZE=$(wc -c <"$BUILD/grafir-ddb-smoke" | tr -d '[:space:]')
echo "native-image build: ${BUILD_MS} ms, binary $((SIZE / 1024 / 1024)) MiB (${SIZE} bytes)"

run_smoke() {
  local label=$1
  shift
  local out t0 elapsed
  t0=$(now_ms)
  out=$("$@")
  elapsed=$(($(now_ms) - t0))
  echo "$out"
  if ! grep -qx "NATIVE_SMOKE_OK" <<<"$out"; then
    echo "$label did not print NATIVE_SMOKE_OK" >&2
    exit 1
  fi
  echo "$label wall clock: ${elapsed} ms"
}

# 3. Offline explain (no network), native and JVM for comparison.
run_smoke "native explain" "$BUILD/grafir-ddb-smoke" explain
run_smoke "JVM explain" java -cp "$CP:$BUILD/classes" grafir.ddb.smoke_main explain

# 4. Live e2e against DYNAMODB_ENDPOINT or an ephemeral moto_server.
export AWS_REGION="${AWS_REGION:-ap-northeast-1}"
export AWS_ACCESS_KEY_ID="${AWS_ACCESS_KEY_ID:-testing}"
export AWS_SECRET_ACCESS_KEY="${AWS_SECRET_ACCESS_KEY:-testing}"
if [[ -z "${DYNAMODB_ENDPOINT:-}" ]]; then
  PORT=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1]); s.close()')
  moto_server -H 127.0.0.1 -p "$PORT" >"$BUILD/moto.log" 2>&1 &
  MOTO_PID=$!
  for _ in $(seq 1 50); do
    if curl -fsS "http://127.0.0.1:${PORT}/moto-api/" >/dev/null 2>&1; then
      break
    fi
    sleep 0.2
  done
  if ! curl -fsS "http://127.0.0.1:${PORT}/moto-api/" >/dev/null 2>&1; then
    echo "moto_server failed to start:" >&2
    cat "$BUILD/moto.log" >&2
    exit 1
  fi
  export DYNAMODB_ENDPOINT="http://127.0.0.1:${PORT}"
fi

run_smoke "native e2e" "$BUILD/grafir-ddb-smoke" e2e
run_smoke "JVM e2e" java -cp "$CP:$BUILD/classes" grafir.ddb.smoke_main e2e
