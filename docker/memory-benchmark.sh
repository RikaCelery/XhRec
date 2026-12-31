#!/usr/bin/env bash
# Reproducible local memory benchmark for XhRec (no network, no credentials, synthetic driver).
#
# Uses the real RecorderRuntime/Scheduler/Session/Writer/MseStore/Metric/HTTP server with an
# in-process fake platform. Every run stays under /tmp on loopback. The harness source lives at
# src/test/kotlin/github/rikacelery/v3/benchmark/MemoryLoadHarness.kt.
#
# Examples:
#   docker/memory-benchmark.sh --name idle --rooms 0 --seconds 12
#     -> idle/warm HTTP baseline using the container JVM defaults below
#   docker/memory-benchmark.sh --name typical32
#     -> 32 rooms x 512KiB every 2s, 32s, container defaults
#   docker/memory-benchmark.sh --name high128 --rooms 128 --segment-bytes 1048576 --seconds 32
#   docker/memory-benchmark.sh --name baseline-g1 --java-opts ""
#     -> compare against JVM defaults (G1, 4GiB max heap locally)
#   docker/memory-benchmark.sh --name baseline-jar --jar /path/to/old/XhRec-all.jar
#
# Compare peak RSS, GC.heap_info (used/committed new+tenured), jstat YGC/FGC totals, thread names
# and `[B`/MseStore counts from the raw outputs in $RESULTS/$NAME.*. CSV sampling is once per second
# via ps; `GC.class_histogram` runs only after the timeline and induces a Full GC, so its RSS is
# reported separately and never used as the steady-state peak.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
NAME="memory-$(date +%Y%m%d-%H%M%S)"
ROOMS=32
SEGMENT_BYTES=524288
POLL_MS=2000
SECONDS_RUN=32
# Keep in sync with docker/entrypoint.sh. 128m/pool8 was NOT stable at 128-room stress
# (non-deterministic heap OOM); 160m/pool8 was healthy repeatedly. Do not "fix" memory by
# lowering coroutine workers: network concurrency is bounded separately inside shared OkHttp
# Dispatchers (XHREC_HTTP_MAX_REQUESTS, default 256 in-flight calls per transport).
JAVA_OPTS_DEFAULT="-Xms32m -Xmx160m -XX:+UseSerialGC -XX:ActiveProcessorCount=2 -Dkotlinx.coroutines.scheduler.max.pool.size=8"
JAVA_OPTS="$JAVA_OPTS_DEFAULT"
JAR=""
BUILD=1
while [ $# -gt 0 ]; do
  case "$1" in
    --name) NAME="$2"; shift 2 ;;
    --rooms) ROOMS="$2"; shift 2 ;;
    --segment-bytes) SEGMENT_BYTES="$2"; shift 2 ;;
    --poll-ms) POLL_MS="$2"; shift 2 ;;
    --seconds) SECONDS_RUN="$2"; shift 2 ;;
    --java-opts) JAVA_OPTS="$2"; shift 2 ;;
    --jar) JAR="$2"; BUILD=0; shift 2 ;;
    -h|--help) sed -n '2,23p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

if [ -n "${JAVA_HOME:-}" ]; then
  JAVA="$JAVA_HOME/bin/java"; JCMD="$JAVA_HOME/bin/jcmd"; JSTAT="$JAVA_HOME/bin/jstat"
else
  JAVA=$(command -v java); JCMD=$(command -v jcmd); JSTAT=$(command -v jstat)
fi
[ -x "$JAVA" ] && [ -x "$JCMD" ] && [ -x "$JSTAT" ] || { echo "java/jcmd/jstat not found (set JAVA_HOME)" >&2; exit 1; }

if [ "$BUILD" = 1 ]; then
  (cd "$ROOT" && ./gradlew testClasses shadowJar --no-daemon --console=plain)
fi
JAR="${JAR:-$ROOT/build/libs/XhRec-all.jar}"
[ -f "$JAR" ] || { echo "missing jar: $JAR" >&2; exit 1; }

RESULTS="${XHREC_BENCH_RESULTS:-/tmp/xhrec-memory-benchmark/results}"
WORK="${XHREC_BENCH_WORK:-/tmp/xhrec-memory-benchmark/work}/$NAME"
mkdir -p "$RESULTS"
rm -rf "$WORK"
mkdir -p "$WORK/out" "$WORK/tmp" "$WORK/config"

PORT=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()' 2>/dev/null || \
  "$JAVA" -version 2>&1 >/dev/null; true)
[ -n "$PORT" ] || { echo "python3 needed to allocate a random loopback port" >&2; exit 1; }

cd "$WORK"
# shellcheck disable=SC2086
env -i HOME="${HOME:-/tmp}" PATH="/usr/bin:/bin:/usr/sbin:/sbin" T31_PORT="$PORT" \
  "$JAVA" $JAVA_OPTS -cp "$ROOT/build/classes/kotlin/test:$JAR" \
  github.rikacelery.v3.benchmark.MemoryLoadHarnessKt "$WORK" "$ROOMS" "$SEGMENT_BYTES" "$POLL_MS" 0 \
  >"$WORK/stdout.log" 2>&1 &
PID=$!
echo "$PID" > "$RESULTS/$NAME.pid"
echo "$PORT" > "$RESULTS/$NAME.port"
trap 'kill "$PID" 2>/dev/null || true' EXIT

READY=0
for _ in $(seq 1 150); do
  if curl -sf "http://127.0.0.1:$PORT/metrics" >/dev/null 2>&1; then READY=1; break; fi
  if ! kill -0 "$PID" 2>/dev/null; then echo "harness exited early:" >&2; cat "$WORK/stdout.log" >&2; exit 1; fi
  sleep 0.2
done
[ "$READY" = 1 ] || { echo "harness HTTP did not become ready" >&2; cat "$WORK/stdout.log" >&2; exit 1; }

CSV="$RESULTS/$NAME.rss.csv"
echo "elapsed_s,rss_kb,vsz_kb,cpu_percent" > "$CSV"
for T in $(seq 0 "$SECONDS_RUN"); do
  ps -o rss=,vsz=,%cpu= -p "$PID" | awk -v t="$T" '{print t","$1","$2","$3}' >> "$CSV" || true
  sleep 1
done
"$JCMD" "$PID" GC.heap_info > "$RESULTS/$NAME.heap_info.txt"
"$JSTAT" -gc "$PID" > "$RESULTS/$NAME.jstat.txt"
"$JCMD" "$PID" Thread.print > "$RESULTS/$NAME.threads.txt"
"$JCMD" "$PID" GC.class_histogram > "$RESULTS/$NAME.histogram.txt"
ps -o rss= -p "$PID" > "$RESULTS/$NAME.rss_post_hist_kb.txt" || true
curl -sf "http://127.0.0.1:$PORT/status" > "$RESULTS/$NAME.status.json" || true
curl -sf "http://127.0.0.1:$PORT/metrics" > "$RESULTS/$NAME.metrics.txt" || true
curl -sf "http://127.0.0.1:$PORT/graceful-stop" >/dev/null || true
wait "$PID" || true
trap - EXIT
cp "$WORK/stdout.log" "$RESULTS/$NAME.stdout.log"

PEAK=$(awk -F, 'NR>1 && $2>m {m=$2} END {print m+0}' "$CSV")
MIB=$(awk -v k="$PEAK" 'BEGIN {printf "%.1f", k/1024}')
THREADS=$(grep -c '^"' "$RESULTS/$NAME.threads.txt" || true)
JSTAT_LAST=$(tail -1 "$RESULTS/$NAME.jstat.txt")
{
  echo "name=$NAME rooms=$ROOMS segment_bytes=$SEGMENT_BYTES poll_ms=$POLL_MS seconds=$SECONDS_RUN"
  echo "java_opts=$JAVA_OPTS"
  echo "jar=$JAR"
  echo "peak_rss_kb=$PEAK peak_rss_mib=$MIB threads=$THREADS"
  echo "jstat_last=$JSTAT_LAST"
  echo "rss_post_hist_kb=$(cat "$RESULTS/$NAME.rss_post_hist_kb.txt" 2>/dev/null || true)"
  echo "--- heap_info ---"; cat "$RESULTS/$NAME.heap_info.txt"
  echo "--- [B / MseStore histogram ---"; grep -F -e '[B ' -e 'MseStore' "$RESULTS/$NAME.histogram.txt" || true
} | tee "$RESULTS/$NAME.summary.txt"
echo "raw outputs: $RESULTS/$NAME.*"
