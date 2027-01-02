#!/usr/bin/env bash
# Reproducible shared-transport network benchmark (t35/t37). Loopback only, no credentials.
#
# Compares logical HTTP client leases (driver key shapes) against one shared transport per profile:
#   direct:       N download clients (dl_...)
#   proxied:      N rooms x (xhlive_<id>_m3u8 + xhlive_<id>_seg)
#   impersonated: N rooms x (cb_<slug>_m3u8 + cb_<slug>_seg), one anonymous cookie jar
# Each run creates all leases, warms every logical client sequentially, sends all logical clients
# concurrently with a 200ms delayed response, evicts half the keys and verifies remaining clients
# still work. Fixed probe JVM flags mirror t37 (Xms64m/Xmx1024m/SerialGC/ActiveCPU2/pool8 + NMT);
# these are benchmark flags, NOT product defaults. Product defaults live in docker/entrypoint.sh.
#
# Usage: docker/network-benchmark.sh [--modes direct,proxied,impersonated] [--rooms 32,300,1000] [--delay 0.2]
# Raw output: /tmp/xhrec-network-benchmark/results/<mode>-<rooms>.txt
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
MODES="direct,proxied,impersonated"
ROOMS="32,300,1000"
DELAY=0.2
BUILD=1
while [ $# -gt 0 ]; do
  case "$1" in
    --modes) MODES="$2"; shift 2 ;;
    --rooms) ROOMS="$2"; shift 2 ;;
    --delay) DELAY="$2"; shift 2 ;;
    --jar) JAR="$2"; BUILD=0; shift 2 ;;
    -h|--help) sed -n '2,19p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done
if [ -n "${JAVA_HOME:-}" ]; then JAVA="$JAVA_HOME/bin/java"; else JAVA=$(command -v java); fi
[ -x "$JAVA" ] || { echo "java not found" >&2; exit 1; }
JAVA_BIN=$(dirname "$JAVA")
export PATH="$JAVA_BIN:$PATH"
if [ "$BUILD" = 1 ]; then
  (cd "$ROOT" && ./gradlew testClasses shadowJar --no-daemon --console=plain)
fi
JAR="${JAR:-$ROOT/build/libs/XhRec-all.jar}"
RESULTS="${XHREC_NETWORK_BENCH_RESULTS:-/tmp/xhrec-network-benchmark/results}"
mkdir -p "$RESULTS"
PORT=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')
python3 "$ROOT/docker/network-benchmark-server.py" --port "$PORT" >"$RESULTS/server.log" 2>&1 &
SERVER_PID=$!
trap 'kill "$SERVER_PID" 2>/dev/null || true' EXIT
for _ in $(seq 1 50); do
  if curl -sf "http://127.0.0.1:$PORT/health" >/dev/null 2>&1; then break; fi
  sleep 0.1
done
BASE="http://127.0.0.1:$PORT"
BENCH_OPTS="-Xms64m -Xmx1024m -XX:+UseSerialGC -XX:ActiveProcessorCount=2 -Dkotlinx.coroutines.scheduler.max.pool.size=8 -XX:NativeMemoryTracking=summary"
IFS=',' read -r -a MODE_LIST <<< "$MODES"
IFS=',' read -r -a ROOM_LIST <<< "$ROOMS"
for MODE in "${MODE_LIST[@]}"; do
  for N in "${ROOM_LIST[@]}"; do
    OUT="$RESULTS/$MODE-$N.txt"
    # shellcheck disable=SC2086
    "$JAVA" $BENCH_OPTS -cp "$ROOT/build/classes/kotlin/test:$JAR" \
      github.rikacelery.v3.benchmark.NetworkTransportBenchmarkKt "$MODE" "$N" "$BASE" "$DELAY" >"$OUT" 2>&1
    echo "=== $MODE rooms=$N ==="
    grep -E '^(BENCH_BEGIN|RSS |HEAP |NONHEAP |THREADS |FD |GC |TRANSPORTS |TRANSPORT )' "$OUT" || { cat "$OUT"; exit 1; }
  done
done
kill "$SERVER_PID" 2>/dev/null || true
wait "$SERVER_PID" 2>/dev/null || true
trap - EXIT
echo "raw outputs: $RESULTS"
