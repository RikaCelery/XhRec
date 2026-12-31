#!/bin/sh
set -eu

# XhRec 2 uses rooms.json (catalog v2) and optional per-platform JSON configs.
# Paths, listen port, TLS and directories are set via XHREC_* in docker-compose.yml.
#
# Local JVM memory budget (see README "Memory budget"):
#   XHREC_JAVA_OPTS  full replacement, word-split (e.g. "-Xms64m -Xmx256m -XX:+UseG1GC");
#                    set it to an empty string to run the JVM defaults with no budget.
#   XHREC_JAVA_XMS   default -Xms32m
#   XHREC_JAVA_XMX   default -Xmx160m
#   XHREC_JAVA_GC    default -XX:+UseSerialGC
#   XHREC_JAVA_CPU   default -XX:ActiveProcessorCount=2
#   XHREC_JAVA_WORKERS default -Dkotlinx.coroutines.scheduler.max.pool.size=8
# The small committed heap + single-threaded Serial GC cut idle RSS by ~30MiB and keep
# high-load G1 heap expansion in check. 160m keeps the application's 8-worker Default pool
# (needed for scalable room processing) without the non-deterministic heap OOM seen with
# 128m at 128 synthetic rooms. HTTP concurrency is bounded separately by ClientManager's
# shared OkHttp Dispatcher (XHREC_HTTP_MAX_REQUESTS, default 256 in-flight requests per
# transport), not by lowering coroutine workers. The <=200MiB target is for warm idle /
# typical 32-room load only; sustained 128-room stress measured ~224-281MiB and still needs
# Linux/cgroup and longer real-workload validation. Leave headroom for non-heap/native memory.
if [ "${XHREC_JAVA_OPTS+x}" = "x" ]; then
    # Deliberate word splitting: this is the operator's JVM argument list.
    # shellcheck disable=SC2086
    set -- ${XHREC_JAVA_OPTS} -jar xhrec.jar "$@"
else
    xms="${XHREC_JAVA_XMS:--Xms32m}"
    xmx="${XHREC_JAVA_XMX:--Xmx160m}"
    gc="${XHREC_JAVA_GC:--XX:+UseSerialGC}"
    cpu="${XHREC_JAVA_CPU:--XX:ActiveProcessorCount=2}"
    workers="${XHREC_JAVA_WORKERS:--Dkotlinx.coroutines.scheduler.max.pool.size=8}"
    # Deliberate word splitting of each JVM option variable.
    # shellcheck disable=SC2086
    set -- $xms $xmx $gc $cpu $workers -jar xhrec.jar "$@"
fi
exec java "$@"
