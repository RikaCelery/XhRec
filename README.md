# XhREC

[简体中文](README_zh-CN.md)

XhRec is a Kotlin/JVM live-stream recorder built on the 2.x platform framework: per-room access
policy and accounts, pluggable platform adapters, ordered recording, post-processing, a WebUI, and
Prometheus metrics. The repository ships two components: **XhRec**, the recorder, and
**[XhCut](#xhcut--the-cutter)**, a remote rough-cut tool for the recordings it produces.

> **XhRec 2.x is not a drop-in upgrade of a 1.x install.** Room configuration moved from
> `list.conf` to the versioned `rooms.json` catalog; `users.txt` became per-platform account entries;
> `xhrec.json` was split between `rooms.json`, per-platform config files and, for paid-show
> accounting, `payments.json`. None of the 1.x files are imported automatically. See
> [Migration from 1.x](#migration-from-1x).

## Quick Start

Requirements: OpenJDK/Temurin 17 and the Gradle wrapper (`./gradlew`). **Use OpenJDK/Temurin 17 or the official Docker image**; Oracle JRE and other strict JCE runtimes may reject the shaded BouncyCastle provider used for Chaturbate browser impersonation with `SecurityException` (add rooms fails with `JCE cannot authenticate the provider BC`). XhCut's optional container additionally
needs ffmpeg on the recording host.

```shell
./gradlew build
java -jar build/libs/XhRec-all.jar
```

Open `https://localhost:8090` for the dashboard. With no configuration file the recorder starts with
an empty room catalog and per-platform defaults. A desktop browser will warn about the self-signed
certificate generated in `xhrec.keystore` on first start.

Useful development commands:

```shell
./gradlew test          # recorder tests (mock-only, no live platform calls)
./gradlew check         # checks for all JVM modules, including XhCut
./gradlew build         # build + tests + executable jars
./gradlew shadowJar     # build/libs/XhRec-all.jar and cutter/build/libs/cutter-all.jar
```

The ManyVids proxy is a separate Go service with its own tests and container; see
[ManyVids RTC adapter](#manyvids-rtc-adapter).

## XhCut — the cutter

XhCut is a remote rough-cut tool for the recordings XhRec produces. `./gradlew build` builds both
components, and every release attaches `XhCut-all.jar` next to `XhRec-all.jar`.

It is built for six-hour originals on a slow link: file access and **every ffmpeg computation happen
on the recording host**, and the browser only pulls the low-bitrate preview, so the source never has
to be copied to the machine you edit from.

- Timeline with auxiliary lanes: parses XhRec's `.event` sidecar and maps platform events
  (toys / gifts / level-ups …) onto media time
- Lossless cuts: always `-c copy`, with `-ss` aligned to a keyframe first
- On-demand HLS preview that follows the scrubber; an export queue and `.llc` JSON5 project files
- Level and spectrogram images for finding material: the audio is normalized, so a quietly recorded
  show is not a flat line, and the spectrogram uses a log frequency axis
- Media library: Shift range selection, deleting material you do not want, a cache size cap, and an
  optional "delete the source after export"

```shell
java -jar cutter/build/libs/cutter-all.jar -m /media/nas/out -o /media/nas/cuts -c /mnt/xhcut_cache
# a release ships the same jar as XhCut-all.jar; then open http://<host>:8092/
```

The three locations are required, and the CLI says so instead of falling back to a path inside its
own image; the container supplies them as `XHCUT_MEDIA` / `XHCUT_OUT` / `XHCUT_CACHE`. Deployment,
keyboard shortcuts and the design notes behind the timeline are in [`cutter/README.md`](cutter/README.md).

## CLI Options

Every option can also be set through an `XHREC_`-prefixed environment variable. A CLI flag wins over
its environment variable, which wins over the built-in default unless stated otherwise.

| Option | Environment variable | Description | Default |
|---|---|---|---|
| `-f`, `--file` | `XHREC_FILE` | Room catalog path (`rooms.json`, RoomCatalog v2) | `rooms.json` |
| `-o`, `--output` | `XHREC_OUTPUT` | Recording output directory | `out` |
| `-t`, `--tmp` | `XHREC_TMP` | Temporary download directory | `tmp` |
| `-p`, `--port` | `XHREC_PORT` | HTTP/HTTPS port | `8090` |
| `-s`, `--tls` | `XHREC_TLS` | Enable HTTPS with the self-signed keystore | `true` |
| `-post` | `XHREC_POST` | Post-processor configuration | `postprocessor.json` |
| `--dailyTokens` | `XHREC_DAILYTOKENS` | Global rolling 24h token budget for XHamsterLive paid shows (`0` = unlimited) | `0` |

`--dailyTokens` has no short form. For the budget the precedence is **flag > environment > value
persisted in `payments.json` > `0`**; an explicit flag or environment value overrides and is written
back. The value must be a non-negative base-10 integer; a negative or malformed value aborts startup
instead of silently becoming unlimited or zero. `0` means unlimited.

`XHREC_API_TOKEN` is optional and is not a CLI option. When non-empty it protects the HTTP API and
WebUI (see [API Reference](#api-reference)).

Other environment variables belong to individual components rather than CLI flags:
`XHREC_XHLIVE_CONFIG`, `XHREC_CB_CONFIG`, `XHREC_MANYVIDS_CONFIG`, `XHREC_MANYVIDS_PROXY_URL`,
`XHREC_MANYVIDS_PROXY_TOKEN` (see [Configuration](#configuration)).

```shell
java -jar build/libs/XhRec-all.jar -p 12340 -f rooms.json -post postprocessor.json -t /tmp/xhrec -o /out
```

There is no `-u` / `--users` option and no `XHREC_USERS` variable in 2.x. Accounts live in the
per-platform configuration files (`xhamsterlive.json`, `chaturbate.json`); see
[Migration from 1.x](#migration-from-1x).

The Docker Compose setup (see [`docker/docker-compose.yml`](docker/docker-compose.yml)) sets
`XHREC_OUTPUT`, `XHREC_TMP`, `XHREC_FILE`, `XHREC_POST`, the three platform config variables and an
optional `XHREC_API_TOKEN` / `XHREC_DAILYTOKENS` and the JVM memory-budget variables described
below. The entry point adds bounded JVM defaults before `exec java ... -jar xhrec.jar "$@"`; there
is no symlink setup and no `xhrec.json`.

## Docker and deployment

`docker/Dockerfile` builds the runtime image in two stages. The builder runs `./gradlew shadowJar`
and the runtime stage copies `/app/build/libs/*-all.jar` to `/app/xhrec.jar`; the entry point
defaults to `-Xms32m -Xmx160m -XX:+UseSerialGC -XX:ActiveProcessorCount=2
-Dkotlinx.coroutines.scheduler.max.pool.size=8`, then `exec java ... -jar xhrec.jar "$@"`. The
runtime image includes ffmpeg and tzdata and exposes port `8090`.

The simplest deployment is the provided Compose file. Its relative volumes (`./config`,
`./recordings`, `./tmp`) resolve relative to the **Compose file's directory** (`docker/`), so run:

```shell
cd docker
docker compose up -d --build
```

The equivalent command from the repository root is
`docker compose -f docker/docker-compose.yml up -d --build`; in both cases the host directories are
`docker/config`, `docker/recordings` and `docker/tmp`. Before starting, create them and put your
`rooms.json`, optional `payments.json`, optional per-platform JSON files (`xhamsterlive.json`,
`chaturbate.json`, `manyvids.json`) and optional `postprocessor.json` in `docker/config`:

```shell
mkdir -p docker/config docker/recordings docker/tmp
# copy or create docker/config/rooms.json, docker/config/xhamsterlive.json, ...
docker compose -f docker/docker-compose.yml up -d --build
```

The Compose file mounts:

- `docker/config` → `/app/config` — `XHREC_FILE=/app/config/rooms.json`,
  `XHREC_POST=/app/config/postprocessor.json`, optional `XHREC_XHLIVE_CONFIG`,
  `XHREC_CB_CONFIG`, `XHREC_MANYVIDS_CONFIG`. **Back up this directory**, especially
  `payments.json` (paid-show obligations and 24h spend) together with `rooms.json` and the platform
  JSON files. Deleting or corrupting `payments.json` is not a reset; the ledger fails closed and a
  deleted ledger loses duplicate-purchase protection. Restore a known-good backup or use the
  audited payment endpoints.
- `docker/recordings` → `/app/recordings` — `XHREC_OUTPUT=/app/recordings` (finished recordings).
- `docker/tmp` → `/app/tmp` — `XHREC_TMP=/app/tmp` (in-progress downloads; retain until finalized).

Optional Compose environment settings (uncomment in `docker/docker-compose.yml` or set in a local
override): `XHREC_API_TOKEN` protects the API/WebUI (prefer a Docker secret or managed environment
value); `XHREC_DAILYTOKENS` sets the global rolling 24h paid-show budget (`0` = unlimited);
`XHREC_TLS` and `XHREC_PORT` override the defaults (`true`, `8090`) and the port must match the
published port. The dashboard is then at `https://localhost:8090` (self-signed certificate).

### Memory budget and shared HTTP transports

The container entry point starts the JVM with an explicit budget instead of the JVM's locally
observed 4GiB default max heap / G1 expansion. Each part can be overridden in the Compose
environment or a local override:

| Variable | Default | Meaning |
|---|---|---|
| `XHREC_JAVA_XMS` | `-Xms32m` | initial committed heap |
| `XHREC_JAVA_XMX` | `-Xmx160m` | max heap; raise for many high-bitrate rooms |
| `XHREC_JAVA_GC` | `-XX:+UseSerialGC` | single-threaded GC keeps GC native/thread overhead low |
| `XHREC_JAVA_CPU` | `-XX:ActiveProcessorCount=2` | limits JVM GC/compiler parallelism and detected CPUs |
| `XHREC_JAVA_WORKERS` | `-Dkotlinx.coroutines.scheduler.max.pool.size=8` | keeps 8 `Dispatchers.Default` workers for scalable room processing (IO has its own pool) |
| `XHREC_JAVA_OPTS` | unset | complete replacement for the JVM flags (word-split); empty string = raw JVM defaults |
| `XHREC_HTTP_MAX_REQUESTS` | `256` | `maxRequests` and `maxRequestsPerHost` of every shared OkHttp Dispatcher; invalid/non-positive values fall back to 256 |

`docker/docker-compose.yml` sets `mem_limit: 384m` to leave native/Metaspace/code/thread headroom.
The limit is a container safety cap, not a promise that RSS stays below it for every workload.
Raise `XHREC_JAVA_XMX` (and the memory limit) for a high-bitrate or large-room deployment, or use
`XHREC_JAVA_OPTS="-Xms64m -Xmx256m -XX:+UseG1GC"` if Serial GC pauses are unacceptable on your
hardware. `java -jar build/libs/XhRec-all.jar` outside Docker does not read these variables; pass
the same flags explicitly there.

**Why 160m and workers=8.** The t33/t35 repeated tests found `128m` + 8 Default workers could OOM
non-deterministically at the 128-room synthetic stress load, while `128m` + 4 workers shifted the
pressure to lower application concurrency and higher GC pauses. That is not a scalable fix for
hundreds/thousands of rooms. The default keeps all 8 application workers and uses `160m` heap
headroom; network concurrency is bounded separately at the HTTP transport layer (below), not by
throttling coroutine workers. Do not describe the old `128m/pool8` default as stable.

Measured locally on macOS arm64 / Temurin 17 (synthetic in-process recorder driver, loopback only,
no credentials; `ps` KiB/1024=MiB). Full RecorderRuntime/Scheduler/Session/Writer/MseStore/Metric
are used; recording bytes still complete when preview frames are skipped.

| Scenario | t31 baseline (JVM defaults, G1) | Final default (`160m/pool8` + MseStore + shared HTTP) |
|---|---|---|
| Actual jar, empty catalog, warm `/metrics` (12s) | 160.7MiB RSS, committed heap ~68MiB, 36 threads | **131.0MiB** peak, committed heap ~31MiB, 22 threads, GC total 29ms |
| 1 active synthetic room, 512KiB/2s, 12s | not separately measured (warm floor above) | **120.8MiB** peak, 21 threads, 9/9 success, GC total 29ms |
| 32 active rooms, 512KiB/2s, 32s | 317.8MiB peak, committed heap 334MiB, 50 threads | **151.8MiB** peak, 26 threads, 608/608 success, GC total 90ms (t33 additional 147–156MiB) |
| 128 active rooms, 1MiB/2s (t35 final 3 rounds: 40s, 40s, 60s) | 872.7MiB peak, committed heap 2.50GiB, 103 threads | **215.4 / 262.8 / 274.2MiB** peak, 26 threads each, success 2944/2944/4224, OOM/ERROR 0, GC total 635/549/742ms |
| 128 active rooms, same load (t33 independent candidate-A 3 rounds) | — | 224.23 / 256.78 / 280.69MiB, all healthy, GC total 389.1/672.4/317.2ms, max pause 31.0–51.3ms |

The **≤200MiB target is defined for warm idle and the typical 32-room workload only**. Across the
six healthy `160m/pool8` high-load rounds above, 128 rooms × 1MiB/2s measured **~215–281MiB**
(mean ~252MiB); it is **not** a ≤200MiB workload and no arbitrary/high-load ≤200MiB claim is made.
The remaining gap is committed heap plus fixed JVM native/Metaspace/code/thread overhead, not
retained Mse preview media. A healthy repeated ≤200MiB high-load profile has not been demonstrated
on this JVM/native stack; making that a hard requirement needs a separate effort (for example
non-blocking NIO or virtual-thread transport, further in-flight byte/request-budget work) plus Linux
cgroup and longer real-workload soak testing. Lower-heap probes (`128m/pool4`, `96m`, `80m`) were
either non-scalable concurrency caps or had OOM/GC regressions and are not the default. `160m`
G1 was healthy but used ~269–277MiB RSS plus more threads; `192m` reached ~304MiB in an exploratory
run, so neither is the default.

`MseStore` (`/mse/live`) remains a side-channel preview, never a recording dependency. It retains
only one latest media segment for rooms with an active SSE subscriber (zero viewers = zero retained
media bytes), bounds room/init metadata (64 rooms, 1MiB init per room/8MiB total) on both start and
data paths, clears media on the last unsubscribe and all state on StreamEnd, and gives each slow
viewer a 4-frame queue: newer media is skipped when full, init is preserved, and a new init resets
the queued generation. Recording bytes, Writer queues and final files are unaffected. Final
histograms: typical32 `[B`=4.42MB, `RoomState`=32, no `SegmentEntry`; high128 `[B`=5.05MB,
`RoomState`=64, no `SegmentEntry` (t31 baseline high128 `[B`=132.88MiB with 128 retained segments).

**HTTP client ownership (t37 structural fix).** `ClientManager` now separates a caller **key lease**
from the underlying **shared transport**. The transport profile is `(direct/proxied/impersonated,
http1, expectSuccess, role/pool policy, proxy, impersonated TLS profile + cookieJarKey)`. Keys in
the same profile share one Ktor `HttpClient` and its OkHttp engine/Dispatcher/ConnectionPool.
Anonymous Chat room keys share the same anonymous jar; different account `cookieJarKey`s are always
different transports and cookie jars are never merged. Seed/login cookies persist in their own jar
across individual key evictions, but never cross jars.

- Real driver keys are classified correctly: `cb_<slug>_m3u8`, `xhlive_<id>_m3u8`,
  `cb_m3u8_<slug>`, `xhlive_m3u8_<id>` are playlist; `xhlive_master_<id>`/`master_*` are master;
  `cb_<slug>_seg`, `xhlive_<id>_seg`, `dl_*` are download; `preconfig_*` is preconfig; `px_*` is
  proxy. Playlist/master/preconfig use a short pool (`maxIdle=4`, keep-alive 30s), pings and
  connection telemetry; download/other keep the longer pool (`maxIdle=16`, 5min) without per-request
  listener overhead. Probe/master resolver clients are also evicted in `finally` when resolution ends.
- Every shared transport gets its own bounded OkHttp `Dispatcher`: `maxRequests=256` and
  `maxRequestsPerHost=256` by default, overridable with `XHREC_HTTP_MAX_REQUESTS`. Queueing is
  inside OkHttp's asynchronous dispatcher; callers are not blocked on a semaphore. This limits
  in-flight network calls/threads without reducing room/coroutine parallelism. It is network-side
  backpressure: under a burst above the limit, requests queue and latency rises.
- `removeClient(key)` releases only that key's leases. A transport stays alive while any key still
  leases it, so evicting room A cannot close room B's client/Dispatcher/Pool. Only the last lease
  closes the transport once; a later key then gets a fresh transport. `ClientManager.close()` clears
  all leases/cookies and closes each live transport once. `newSingleShotClient` for paid writes is
  deliberately independent and never shared/cached. A forced eviction with siblings remaining does
  not `evictAll()` the shared pool; stale sockets are discarded by OkHttp on failed calls.

**Shared transport benchmark** (`docker/network-benchmark.sh`, loopback HTTP, no TLS/credentials;
benchmark JVM flags `Xms64m/Xmx1024m/SerialGC/ActiveCPU2/pool8/NMT` are for comparison with t37,
not product defaults). Each logical driver key is warmed sequentially, then **all logical clients
are sent concurrently** with 200ms delayed responses; half the keys are evicted and the remaining
clients are requested again. All runs reported 100% warm, burst and after-eviction success.

| Mode / logical clients | t37 per-key client baseline (RSS, threads, TCP) | t35 shared transport (peak RSS, threads, TCP) |
|---|---|---|
| Direct, 32 clients | 128.56MiB, 46, 32 | 130.38MiB, 57, 16 (small-N noise; concurrent burst keeps more threads live) |
| Direct, 300 clients | 171.56MiB, 315, 300 | 169.05MiB, 285, 16 |
| Direct, 1000 clients | 295.81MiB, 1015, 1000 | **190.63MiB**, 299, 16 |
| Proxied XHLive, 32 rooms / 64 clients | 143.34MiB, 78, 64 | **135.31MiB**, 85, 20 |
| Proxied XHLive, 300 rooms / 600 clients | 228.08MiB, 615, 300 | **211.36MiB**, 539, 20 |
| Proxied XHLive, 1000 rooms / 2000 clients | 448.08MiB, 2015, 2000 | **250.75MiB**, 555, 20 |
| Impersonated Chat, 32 rooms / 64 clients | 148.17MiB, 78, 64 | 147.89MiB, 86, 20 |
| Impersonated Chat, 300 rooms / 600 clients | 291.86MiB, 615, 300 | **221.36MiB**, 540, 20 |
| Impersonated Chat, 1000 rooms / 2000 clients | 662.41MiB, 2016, 2000 | **261.89MiB**, 561, 20 |

At 1000 rooms the final run keeps only 1–2 live transports and ~16–20 open sockets (FD total 25–29)
instead of one client/thread/pooled socket per key; RSS falls by ~35% direct, ~44% proxied and ~61%
for the worst-case impersonated path, and peer threads fall from ~1000/2015/2016 to 299/555/561.
Threads in this table are sampled during the concurrent burst; OkHttp's up-to-256 in-flight
executor threads per saturated transport remain visible for its idle keep-alive period. At 32
concurrent rooms the thread/RSS gain is small or slightly noisy because all 64 calls are in flight;
the large structural gain is at hundreds/thousands of logical clients and in bounded idle pools.
These are loopback plain-HTTP numbers; real TLS/impersonator native buffers, CDN latency/failures
and Linux cgroup accounting still need target-host validation. Only network logical-client scale
was measured to 1000 rooms; full RecorderRuntime was measured to 128 active rooms.

### Reproducible local memory benchmarks

`docker/memory-benchmark.sh` builds the jar, compiles the in-process synthetic harness from
`src/test/kotlin/github/rikacelery/v3/benchmark/MemoryLoadHarness.kt`, runs it on loopback only,
samples RSS once per second, and saves `heap_info`, `jstat`, thread dump, class histogram,
per-room `/status` and `/metrics` plus a summary under `/tmp/xhrec-memory-benchmark/results/`.
It uses no real platforms, sockets to external hosts, or credentials.

```shell
docker/memory-benchmark.sh --name idle --rooms 0 --seconds 12
docker/memory-benchmark.sh --name one-room --rooms 1 --segment-bytes 524288 --seconds 12
docker/memory-benchmark.sh --name typical32
docker/memory-benchmark.sh --name high128 --rooms 128 --segment-bytes 1048576 --seconds 40
docker/memory-benchmark.sh --name high128-long --rooms 128 --segment-bytes 1048576 --seconds 60
docker/memory-benchmark.sh --name baseline-g1 --java-opts ""   # JVM defaults for comparison
```

`GC.class_histogram` runs after the timeline and forces a Full GC, so its post-histogram RSS is
reported separately and never treated as the steady-state peak. The measurement records both
before/after heap used/committed and GC counts; histogram `[B` total plus `MseStore$RoomState`/
`SegmentEntry` counts prove the preview retention fix.

`docker/network-benchmark.sh` builds test classes/shadowJar and starts
`docker/network-benchmark-server.py` on loopback only. It runs one fresh JVM per mode/room count,
records peak RSS via 50ms `ps` sampling, heap/non-heap, thread count, open FD/TCP via `lsof`, GC
count/time, NMT summary, live transports/leases, and warm/burst/after-evict success:

```shell
docker/network-benchmark.sh --modes direct,proxied,impersonated --rooms 32,300,1000 --delay 0.2
# raw results: /tmp/xhrec-network-benchmark/results/<mode>-<rooms>.txt
```

Run **one** XhRec container for a given config directory/account; do not scale/replicate it with the
same account or shared config. No 1.x files are imported automatically. The ManyVids proxy is not a
service in this Compose file: deploy it separately with
`docker compose -f tools/manyvids-proxy/docker-compose.yml up -d --build` (it has its own token,
network, image and volumes) and uncomment `XHREC_MANYVIDS_PROXY_URL` / `XHREC_MANYVIDS_PROXY_TOKEN`
in the XhRec Compose environment if the two containers share a Docker network; see
[ManyVids RTC adapter](#manyvids-rtc-adapter).

Without Compose, build and run directly from the repository root:

```shell
docker build -f docker/Dockerfile -t xhrec:local .
docker run -d --name xhrec -p 8090:8090 \
  -e XHREC_FILE=/app/config/rooms.json \
  -e XHREC_POST=/app/config/postprocessor.json \
  -e XHREC_XHLIVE_CONFIG=/app/config/xhamsterlive.json \
  -e XHREC_CB_CONFIG=/app/config/chaturbate.json \
  -e XHREC_MANYVIDS_CONFIG=/app/config/manyvids.json \
  -e XHREC_OUTPUT=/app/recordings -e XHREC_TMP=/app/tmp \
  -v "$PWD/docker/config:/app/config" \
  -v "$PWD/docker/recordings:/app/recordings" \
  -v "$PWD/docker/tmp:/app/tmp" \
  -e XHREC_API_TOKEN='change-me' \
  -e XHREC_DAILYTOKENS=500 \
  xhrec:local
```

## Configuration

### Files at a glance

| File | Purpose |
|---|---|
| `rooms.json` (or `-f`) | Versioned room catalog: rooms, settings, armed state, log level, masking, host overrides |
| `payments.json` | XHamsterLive payment ledger + rolling 24h budget; created next to `rooms.json` when needed |
| `xhamsterlive.json` | XHamsterLive hosts/keys and `accounts[]`; `XHREC_XHLIVE_CONFIG` overrides the path |
| `chaturbate.json` | Chaturbate hosts and `accounts[]`; `XHREC_CB_CONFIG` overrides the path |
| `manyvids.json` | ManyVids hosts, proxy URL/token and HTTP settings; `XHREC_MANYVIDS_CONFIG` overrides the path |
| `postprocessor.json` | Ordered post-processing pipeline (`-post` to use another path) |

All of these except `payments.json` are plain files chosen by path; the application reads them at
startup. `rooms.json` and `payments.json` are written atomically by the application. Do not edit them
while the recorder is running. Per-platform files are optional: a missing file uses that platform's
defaults.

### rooms.json — RoomCatalog v2

The catalog is a JSON object with these top-level fields:

| Field | Meaning |
|---|---|
| `version` | Must be `2` |
| `nextId` | Next room id to allocate; must be greater than every room id |
| `rooms` | Array of room objects; ids and `(platform, nativeId)` pairs must be unique |
| `mask` | Optional boolean: log masking enabled (written when changed in the WebUI) |
| `logLevel` | Optional string: persisted root log level (`TRACE`…`OFF`) |
| `hosts` | Optional map `platform -> adapter hosts JSON`; runtime host overrides from `/config/hosts` |

A room has `id`, `channel` (`key.platform`, `key.nativeId`, `displayName`), `settings`, and `armed`.
Example:

```json
{
  "version": 2,
  "nextId": 3,
  "rooms": [
    {
      "id": 1,
      "channel": {
        "key": { "platform": "xhamsterlive", "nativeId": "42" },
        "displayName": "Alice"
      },
      "settings": {
        "quality": "highest",
        "timeLimit": 0,
        "sizeLimitBytes": 0,
        "requirements": {
          "allowedCuts": ["COMPLETE_UNIT"],
          "requireResume": false,
          "allowedOutputs": ["INDEPENDENT"]
        },
        "accounts": [{ "platform": "xhamsterlive", "id": "main" }],
        "accessPolicy": {
          "recordPublic": true,
          "recordFreeSpy": true,
          "autoPayTicket": false,
          "autoPayGroup": false,
          "autoPaySpy": false,
          "maxTicketRate": 80,
          "maxGroupRate": 20
        },
        "sourceOptions": {}
      },
      "armed": true
    },
    {
      "id": 2,
      "channel": {
        "key": { "platform": "manyvids", "nativeId": "alice" },
        "displayName": "Alice MV"
      },
      "settings": {
        "quality": "highest",
        "timeLimit": 0,
        "sizeLimitBytes": 0,
        "requirements": {
          "allowedCuts": ["RECONNECT"],
          "requireResume": false,
          "allowedOutputs": ["RAW_ARCHIVE"]
        },
        "accounts": [],
        "accessPolicy": { "recordPublic": true },
        "sourceOptions": {}
      },
      "armed": false
    }
  ],
  "mask": true,
  "logLevel": "INFO",
  "hosts": {}
}
```

`RoomSettings` fields:

| Field | Default | Notes |
|---|---|---|
| `quality` | `"highest"` | Quality preference passed to the adapter (`highest`, `160p`, `240p`, `360p`, `480p`, `540p`, `720p`, `720p60`, `960p`, `1080p`, `1080p60`, `2560p60`). Exact variants win; otherwise the nearest platform variant is used. |
| `timeLimit` | `0` | Milliseconds; `0` = unlimited. `/limit` takes seconds and stores the millisecond value |
| `sizeLimitBytes` | `0` | Bytes; `0` = unlimited. `/add` and `/sizelimit` accept strings such as `500M` |
| `requirements.allowedCuts` | `["COMPLETE_UNIT"]` | `COMPLETE_UNIT` for HLS/XHamsterLive/Chaturbate recordings; continuous sources such as ManyVids need `["RECONNECT"]` |
| `requirements.allowedOutputs` | `["INDEPENDENT"]` | `RAW_ARCHIVE` is required for ManyVids RTC (`INDEPENDENT` otherwise) |
| `requirements.requireResume` | `false` | Require verified resume positioning |
| `accounts` | `[]` | Selected account refs `{ "platform", "id" }`; ids must exist in that platform's JSON config. Empty inherits the platform default account(s), or performs no account-based/paid actions when there is no default. The WebUI Room Settings account checkboxes or `GET /accounts?id=<id>&accounts=<comma-separated ids>` update this selection |
| `accessPolicy` | `{}` | Adapter-specific object; unknown keys or wrong JSON types are rejected when a room is added/changed |
| `sourceOptions` | `{}` | Adapter-specific source options; only XHamsterLive accepts `pkey` (non-empty string) |

The canonical way to change room settings is `POST /api/v2/settings?id=<id>` (or `/settings`) with a
complete `RoomSettings` JSON object; `/add`, `/filter`, `/quality`, `/limit`, `/sizelimit`,
`/ratecap`, `/accounts` and the WebUI are convenience entry points. The old `list.conf` line syntax does not exist
in 2.x.

#### Access policy per platform

| Platform | Allowed `accessPolicy` keys (defaults) |
|---|---|
| `xhamsterlive` | `recordPublic` (`true`), `recordFreeSpy` (`true`), `autoPayTicket` (`false`), `autoPayGroup` (`false`), `autoPaySpy` (`false`), `maxTicketRate` (`0`), `maxGroupRate` (`0`). Booleans must be JSON booleans; the two caps must be non-negative JSON integers fitting Long |
| `chaturbate` | `recordPublic` (`true`), `recordPrivate` (`false`), `recordGroup` (`false`) |
| `manyvids` | `recordPublic` (`true`) |

See [XHamsterLive paid shows](#xhamsterlive-paid-shows) for the paid switches, prices, caps and
budgets. There is no `maxSpyRate` and no per-account budget.

### xhamsterlive.json

```json
{
  "streamAuthKey": "optional overrides the built-in stream key",
  "decryptKeys": { "optionalKeyId": "optionalBase64Key" },
  "accounts": [
    {
      "id": "main",
      "userId": 123456,
      "username": "viewer",
      "cookie": "replace-with-the-account-cookie",
      "coins": 0,
      "default": true
    }
  ]
}
```

- Top-level host overrides: `platformHosts`, `webSocketHosts`, `hlsMasterHost`, `hlsHosts`,
  `webHost`, `previewHost`, `thumbHost`. They are optional; defaults live in
  `XHamsterLiveHosts`.
- `streamAuthKey` and `decryptKeys` override the built-in stream/decryption keys. Treat them as
  secrets.
- `accounts[].id` is the id referenced by `RoomSettings.accounts`; `userId`, `username`, `cookie`
  belong to that account. `cookie` is a credential and must never be committed or pasted into logs.
- `accounts[].default: true` marks an account used when a room leaves `RoomSettings.accounts` empty.
  Multiple accounts may be marked default. If no flag is set and exactly one account is configured,
  that sole account is the default; multiple unflagged accounts are never auto-selected.
- `coins` is only a **display snapshot** (used by `/users`); **payments never use it**. The runtime
  refreshes it from `initial.client.user.tokens` with each account cookie at startup, every five
  minutes, and on `/users` (with a short per-account cache). Updates atomically rewrite only
  `accounts[].coins` in this file, preserving other fields, cookies, and POSIX permissions. Payment
  decisions continue to read the live token balance independently.
- Path: `xhamsterlive.json` by default, or `XHREC_XHLIVE_CONFIG=/path/to/xhamsterlive.json`.
  A missing file means no accounts and built-in hosts/keys.
- The WebUI/API host override (`POST /config/hosts?platform=xhamsterlive`) is persisted in
  `rooms.json.hosts`, not in this file, and takes effect at runtime.

### chaturbate.json

```json
{
  "accounts": [
    { "id": "cb-main", "username": "viewer", "cookie": "replace-with-the-account-cookie" }
  ],
  "bulkUpdate": true,
  "bulkCacheTtlMs": 20000,
  "rateLimitCooldownMs": 180000
}
```

Optional top-level fields: `platformHosts` (default `["chaturbate.com","en.chaturbate.com"]`),
`thumbHost`, `accounts[]` (`id`, `username`, `cookie`, optional `default`), `bulkUpdate`, `bulkCacheTtlMs`,
`rateLimitCooldownMs`, `affiliateWm`. Path: `chaturbate.json` or `XHREC_CB_CONFIG`.
Chaturbate's policy has only the three boolean keys listed above; its accounts are needed for
private/group recording. `accounts[].default: true` marks an account used when a room has no
explicit `RoomSettings.accounts` selection; the sole configured account is the implicit default.
There are no automatic paid purchases for Chaturbate in 2.x.

### manyvids.json

```json
{
  "platformHosts": ["www.manyvids.com"],
  "proxyBaseUrl": "http://manyvids-proxy:8091",
  "apiToken": "same-token-as-daemon",
  "connectTimeoutSeconds": 5,
  "requestTimeoutSeconds": 30,
  "cacheTtlMs": 10000,
  "streamBufferBytes": 65536
}
```

Path: `manyvids.json` or `XHREC_MANYVIDS_CONFIG`. `proxyBaseUrl` can be overridden with
`XHREC_MANYVIDS_PROXY_URL` (default `http://127.0.0.1:8091`); `apiToken` with
`XHREC_MANYVIDS_PROXY_TOKEN`. Timeouts are bounded (`connectTimeoutSeconds` 1–120,
`requestTimeoutSeconds` 1–300, `cacheTtlMs >= 0`, `streamBufferBytes` 1024–4194304). The daemon
itself is not part of XhRec; see [ManyVids RTC adapter](#manyvids-rtc-adapter).

### payments.json

`payments.json` is created next to `rooms.json` (`configPath` sibling) and is owned by the
payment ledger. It stores `version`, `dailyTokenCap`, `charges[]`, `operations[]`,
`accountBalances`, and per-channel episode state (`episodes`). It is a local conservative record,
not a platform bill. Every reservation, send, state change, minute charge and administrative action
is written synchronously with a temporary file + atomic rename. See
[XHamsterLive paid shows](#xhamsterlive-paid-shows) for its safety rules, recovery and backup advice.

## XHamsterLive paid shows

XHamsterLive is the only adapter with automatic paid actions in 2.x. Automatic paid actions
(`autoPayTicket`, `autoPayGroup`, `autoPaySpy`) are **off by default** and can spend real tokens;
`recordPublic` and `recordFreeSpy` default to `true` as shown in the switch table. Use real accounts
and payments only deliberately; automated tests are mock-only and must never call the real platform
or a real payment endpoint.

### Show types, switches and prices

The platform reports a one-time ticket show and a per-minute group show with the same
`groupShow` status. The cam payload's `cam.show.details.groupShow.type` distinguishes
`ticket` from `perMinute`; a missing or unknown type is treated as **ticket** behaviour (never as
free). The show kind is read at runtime and is not stored in room settings.

Private-show variants `p2p` and `p2pVoice` are reported as live private shows in the WebUI and
as open P2P intervals in the schedule history. These variants do not allow spy access and are
intentionally not recordable: the access planner waits with `p2p_show_unsupported` without
contacting the platform, using an account, or starting a paid action. A return to public/private
HLS resumes normally.

| Switch | Default | What it permits |
|---|---|---|
| `recordPublic` | `true` | Public shows |
| `recordFreeSpy` | `true` | Private shows where a selected account has the free-spy benefit; also allows reuse of an existing private token without paying when `autoPaySpy` is off |
| `autoPayTicket` | `false` | One-time ticket group shows (`type=ticket`, or type missing/unknown) |
| `autoPayGroup` | `false` | Per-minute group shows (`type=perMinute`) only. Not enabled by bare legacy `autopay` |
| `autoPaySpy` | `false` | Paid private shows (billed per minute) and use of existing/free private benefits even if `recordFreeSpy` is off |

`autoPayGroup` is a separate switch from Chaturbate's `recordGroup`. On the legacy `/filter` route
the XHamsterLive switch is **`autogroup`**; `kind=group` always means Chaturbate `recordGroup`.

| Action | Cost field (fallback) | Billing |
|---|---|---|
| Ticket group show | `user.user.ticketRate` → `cam.show.details.rates.ticketRate` | One-time, per episode |
| Per-minute group show | `user.user.groupRate` → `cam.show.details.rates.groupRate` | Per minute: first minute at join, then one unit for every recorded minute |
| Paid private show | `user.user.spyRate` | Per minute: first minute at join/existing paid token, then one unit for every recorded minute |

A price must be a positive integer (a numeric integer string is also accepted); a missing, zero,
negative, fractional or unparsable price means **no payment** — the room waits with
`price_unavailable` rather than being treated as free. Missing/unknown group type never becomes a
per-minute purchase: it follows `autoPayTicket` and `maxTicketRate`.

Room caps (`maxTicketRate`, `maxGroupRate`, non-negative Long, `0` = unlimited) bound a single room:

- A price above its cap is not bought or joined. The room goes to **Armed** with a reason containing
  the price and the cap (`rate_above_cap`) and is re-evaluated only when settings, show/episode
  observation, or activation changes — there is no timed retry loop. Raising the cap through
  `/ratecap` or `/settings` makes the next evaluation eligible.
- Lowering `maxGroupRate` below the currently charged per-minute rate **stops the running
  per-minute group recording immediately** (otherwise the platform keeps billing).
- An already purchased one-time ticket is **not** stopped by lowering `maxTicketRate` or by the
  budget running out; it records to completion. Turning `autoPayTicket` off does stop that room.
- Closing `autoPayGroup` stops a running per-minute group show even if `autoPayTicket` is still on.
  Closing `autoPaySpy` stops a private show that is being paid-metered; a free/unmetered existing
  token reuse is unaffected.
- There is **no** `maxSpyRate`; private shows are bounded by live balance, the global budget and the
  `autoPaySpy` switch.

### Accounts, free shows and existing tokens

- Only accounts in both `RoomSettings.accounts` and `xhamsterlive.json` are eligible. The pool is
  empty when no account is selected/configured. Eligible accounts are processed in the order of the
  `accounts[]` JSON array in `xhamsterlive.json`, filtered to the ids selected in
  `RoomSettings.accounts`. `RoomSettings.accounts` is a set and defines no order; accounts are not
  sorted by id. The first account in that config-array order that passes the relevant checks is
  used; if it is unavailable or does not qualify (for example its `available` is insufficient),
  later eligible accounts are still tried.
- Existing authorization wins: the recorder reads the cam payload with each eligible account's
  cookie. If any account already carries a model token, it is reused without a new purchase.
- If the free-spy privilege is granted, private shows are watched free and are **not** metered.
  `autoPaySpy` on its own still allows existing tokens/free benefits (and free joining) even when
  `recordFreeSpy` is off.
- When no token exists, free candidates are tried before paid. A free join is sent **once** per
  episode/account. If the join returns 2xx without a token, `joinFree` returns
  `Waiting("free_token_waiting")` (the current attempt parks Armed with `free_token_waiting`); on
  later slow rechecks, `plan` sees the pending free attempt and returns
  `Wait("free_join_pending", retry=true)`, which only re-reads the cam payload. It never repeats
  the PUT. If the free attempt is still unresolved
  (`IN_FLIGHT` / accepted-pending-token / unknown), **even disappearance of the free verdict does
  not trigger a paid purchase in the same episode**. Only a closed denial followed by loss of the
  verdict, or an observable new-episode boundary, may replan a paid path (and still needs
  `autoPaySpy`, budget, available balance and caps).
- A paid private show with an existing token and no free privilege is conservatively treated as
  paid-metered when `autoPaySpy` is on (even if the token came from an earlier outside purchase);
  a positive `spyRate` and budget are required. Without `spyRate` the room refuses to record rather
  than recording paid content for free. With `autoPaySpy` off and `recordFreeSpy` on, an existing
  token is reused free and not metered.
- For each paid account choice the recorder reads the **live** balance as
  `initial.client.user.tokens` using that account's cookie. `available = live tokens − Σ unsettled
  amounts` (see below); the account is eligible only when `available >= price`. The `coins` field in
  `xhamsterlive.json` is never used for this decision. Accounts are tried in `xhamsterlive.json`
  `accounts[]` order; the first account in that order whose `available >= price` and other checks
  pass is the payer. The first insufficient account does not block later eligible accounts.
- While a free or paid spy session is actively recording, the recorder keeps it alive with
  `PUT api/front/show/models/{modelId}/viewers/{userId}/show`, sending the first heartbeat within
  seconds of the recording becoming active and then about every 10 seconds (matching the web
  client). The request uses the
  same account cookie and CSRF values as the active private grant. Heartbeats stop when that
  private recording ends, is revoked, or changes to another show. This is a keep-alive, not a
  purchase, and is independent of the one-shot paid request guard.

### What happens on a paid attempt

1. The planner is read-only. For a purchase it produces a quote with action, episode, account,
   price, unit and settings/observation versions. Before any purchase the recorder checks the
   same-episode purchase history (see below), policy, caps, budget and available balance.
2. Under an account lock it reconciles previously unsettled amounts against a fresh balance, then
   reserves the amount (an outstanding claim and an account `unsettledAmount`) and persists a
   `pending` operation **before** sending.
3. The paid platform call is sent **once**: `POST api/front/show/models/{modelId}/groupShows/{userId}`
   or `PUT api/front/show/models/{modelId}/viewers/{userId}/spy?source=proposePrivate`, with the
   payer's cookie and CSRF values fetched with that account. The paid transport disables generic
   retry, host failover and redirect replay. A 2xx is never sent again.
4. After a 2xx the recorder only polls the cam payload for the token. A missing/delayed token stays
   `waiting`/`obtained`; `waiting` and `obtained` convert the reserved amount into a recorded
   charge — the first minute for per-minute actions, the full one-time ticket amount for `TICKET`
   (`claimAmount=0`, no duplicate charge if already recorded) — and keep `unsettledAmount`. Only
   `unknown` keeps both the outstanding claim and the unsettled amount. The missing token is never
   a reason to send the paid request again. A first minute is charged for a per-minute show;
   further minutes are charged while it is actually recording.
5. A clear 4xx rejection (other than credential/rate-limit cases below) releases that attempt's
   claim and unsettled amount, records a `denied` attempt and allows replanning with the next
   eligible account, or one bounded slow retry for the same account and episode/action. 401/403 are
   credential failures and are not retried with the same account; 408/429 release the reservation and
   may be retried slowly.
6. A timeout, disconnect, 5xx, exception or cancellation after the request may have been sent
   produces `unknown`: the claim and unsettled amount remain, only read-only checks are allowed,
   and the paid request is never resent. A failure proven to happen before sending releases the
   reservation.

### Same-episode purchase ban, restarts and new episodes

- Every operation belongs to a `durableLocalEpisodeRef`. Within the **currently open or
  unconfirmed episode**, once a paid/possibly-paid record exists for a channel + action — state
  `pending`, `unknown`, `waiting`, `obtained`, `needs_review`, `cleared`, or `written_off` — **no new
  purchase is made for that same episode/action**. This remains true even after clear, write-off or
  reconcile, after settings changes or re-activation, and after a restart while the episode is
  still open/unconfirmed. Only `denied` explicit-rejection records are exempt (normal 4xx
  replanning rules).
- A late token for a cleared/written-off/other existing obligation is adopted as a reuse of the
  old obligation: no new purchase and no second first-minute charge. The per-minute meter continues
  from the old record where applicable.
- The ban is lifted only by an **observable new-episode boundary**: offline/ended followed by live,
  or a change of access kind / paid show kind. A process restart, occurrence reset, clear,
  write-off, reconcile, token arrival or manual re-activation is **not** a new episode.
- On restart, blocking is evaluated only for the current open/unconfirmed episode, using the
  persisted per-channel episode generation and last trusted observation. Records belonging to an
  episode already observed as offline/ended are retained for audit, and their old charges still
  count in the 24h spend window, but they **do not block a new episode**. Old unsettled amounts also
  still reduce account `available` until a real balance drop reconciles them or a controlled
  reconcile settles them — that is an account-balance hold, not a same-episode purchase block.
- If the previous episode cannot be confirmed ended (for example, after restart the channel is
  still LIVE with the same access kind, no token and no offline/ended evidence), it is an
  unconfirmed open episode: no purchase; `needs_review`/waiting with read-only checks only. An
  existing token or free benefit can still be reused. Starting a new episode creates a new episode
  ref, business key and operation; it never reuses the old first minute or old obligation.
- Restart recovery of an unfinished `pending` row is conservative: if it was never marked sent it
  becomes `denied` with `payment_not_sent` and its claim/unsettled amount are released; if it was
  marked sent it becomes `unknown` (`recovered_pending_after_send`) and retains claim/unsettled.

### Global 24h budget

- `dailyTokenCap` is a single **global rolling 24h** token budget across all paid shows, rooms,
  accounts and actions (`ticket`, `group`, `private`). `0` = unlimited. It is not an account-level
  or per-room periodic budget. Per-account balance holds are separate.
- The budget check and reservation happen atomically in the ledger lock. The budget is checked
  against the recorded charges in the trailing 24h window plus outstanding reservation claims.
  `spent24h` is the sum of recorded charges in the window; `kinds` splits it into `ticket`, `group`,
  `private`.
- A ticket is charged once. Per-minute group and paid private shows charge the first minute when
  joined or when an existing paid token is adopted, then one unit per `spendMeterInterval` (default
  1 minute) while actually recording. Every charge is checked first: `cap == 0` or
  `rate <= cap − used`; if it does not fit, **no over-cap charge is written** and the per-minute
  recording stops immediately in Armed with `daily_budget_spent`. A first minute that does not fit
  refuses the join/recording without a charge.
- An already purchased ticket is not stopped when the budget later runs out or the cap is lowered.
  When the window slides, the room can be evaluated again; a resumed per-minute episode that
  already recorded its first minute does not pay the first minute again.
- Source: `--dailyTokens` > `XHREC_DAILYTOKENS` > `dailyTokenCap` in `payments.json` > `0`.
  `POST /spend/cap` changes the persisted value at runtime; negative or malformed values are
  rejected (HTTP 400). `/spend` and `/dashboard.spend` expose `spent24h`, `cap`, `kinds`, plus
  `reserved` (outstanding claims) and `unsettled` (account holds).

### Account holds (unsettled) and balance safety

Each operation starts with an `unsettledAmount` equal to its amount; each per-minute meter charge
adds another expected debit for the same account. A fresh balance read first reconciles older
holds using the drop relative to the previously observed balance (oldest first; a rising balance
never releases holds), then computes:

`available(account) = max(0, live tokens − Σ unsettledAmount for that account)`

- `denied` / proven-unsent attempts release both the budget claim and the account hold.
- `obtained` and `waiting` do **not** release the hold when the result arrives; it stays until a
  later live balance drop proves the debit is reflected. `unknown` keeps both claim and hold.
- Per-minute meter charges add expected debits to the hold. Stopping a recording does not release
  unreflected meter charges by itself.
- The only ways an unsettled hold is released or reduced are: a later live `tokens` reading whose
  drop reconciles older holds; the audited `POST /payments/reconcile` API after verifying the
  platform balance; `clear` on an allowed state (a never-sent `pending` releases its hold;
  `unknown`/`needs_review` releases the hold but keeps the budget charge); and a
  proven-unsent/`denied` attempt, which releases its own hold. `write-off` itself does **not**
  release the hold. A successful read-only `check` or token adoption does **not** release a hold:
  it may turn the operation into `obtained` and add/keep the first-minute charge, while
  `unsettledAmount` stays. Until released, a second room using the same account is refused/waiting
  with `insufficient_available`; it never sends another paid attempt. A hold may therefore stay on
  an account if the platform's `initial.client.user.tokens` never reflects a debit; use the
  audited reconcile procedure deliberately (see below).

### Operation states, clear, write-off and reconcile

`payments.json` operations use states `pending`, `waiting`, `obtained`, `denied`, `unknown`,
`needs_review`, `cleared`, `written_off`. Each operation has a local `operationId` (also shown in the
WebUI payment panel and `/api/v2/status` payment view), its episode ref, action, account id, amount,
unit, timestamps and audit fields. `PaymentStateChanged` events carry room/platform/episode/action/
account/amount/unit/state/reason/operationId; `PaymentReconciled` records a reconcile audit. None of
these contain the account cookie, CSRF value, model token, signed URL or raw platform response.

Three audited administrative POST endpoints exist at both `/payments/...` and `/api/v2/payments/...`
(form-urlencoded or query parameters; `reason` is required and non-blank; `operator` defaults to
`api`; failures return JSON `{"error": ...}`):

| Endpoint | Allowed states and effect |
|---|---|
| `POST /payments/clear` (`operationId`, `reason`, optional `operator`) | Only `pending` with `sentAt == null` (proven never sent), `unknown`, or `needs_review`. `pending` releases its budget claim and account hold; `unknown`/`needs_review` retain the budget charge and release the account hold. Any `waiting`, `obtained`, `written_off`, `denied`, `cleared` or already-sent `pending` → 409; unknown id → 404; invalid fields → 400 |
| `POST /payments/write-off` (`operationId`, `reason`, optional `operator`) | Only `waiting` or `obtained` (2xx accepted but stuck) → `written_off`. The budget charge is retained and the account hold is **not** released automatically; use reconcile after verifying the balance if the hold must change. Other states → 409 |
| `POST /payments/reconcile` (`operationId`, `reason`, optional `operator`, optional `remainingUnsettled`) | Only operations with `unsettledAmount > 0` in `waiting`, `obtained`, `unknown`, `needs_review` or `written_off`. Sets the operation's account hold to `remainingUnsettled` (non-negative Long, default `0`; must not exceed the current hold, else 400). It does **not** change budget charges/spend, the obligation state or the same-episode purchase ban |

- **Clear, write-off and reconcile never unlock a new purchase in the same episode.** `cleared` and
  `written_off` still occupy the episode+action business key; a late token is reused under the old
  obligation with no new purchase and no repeat first-minute charge. Only an observable new-episode
  boundary lifts the ban. The WebUI shows Clear only for allowed states, prompts for a reason and
  asks for confirmation; Write off and Reconcile require extra confirmation (and the latter asks for
  `remainingUnsettled`).
- `clear` on an `unknown`/`needs_review` operation whose charge is not yet in `charges` adds that
  charge before marking it cleared, so budget spend is not silently refunded. Write-off likewise
  keeps charges. Reconcile is the only operation that changes a hold; it changes local
  `available` only — it is never a refund and must only be used after checking the platform
  balance. Misusing it can make the local available balance too high and overspend.
- `/api/v2/status` and `/dashboard` include a payment view with `state`, `action`, `amount`, `unit`,
  `cap`, `spent`, `reasonCode`, `needsReview`, `operationId`, `unsettledAmount`, `clearAllowed`,
  `writeOffAllowed`, `reconcileAllowed`. Reason codes include `rate_above_cap`, `payment_disabled`,
  `price_unavailable`, `insufficient_balance`, `insufficient_available`, `daily_budget_spent`,
  `free_join_pending`, `free_token_waiting`, `paid_token_waiting`, `payment_unknown`,
  `payment_denied`, `same_episode_purchase_blocked` and `needs_review`.
- `/diagnose` (without `actor`) includes a payments summary (`healthy`, `spent24h`, `cap`,
  `reserved`, `unsettled`, `operations`, `needsReview`).

### payments.json recovery and backups

- Keep `payments.json` with `rooms.json` in the same persistent config directory and back it up.
  It is the only record of outstanding obligations and spend. Deleting it resets local knowledge and
  can allow duplicate purchases; the platform is not consulted for a full transaction history.
- If the file is corrupt, unparseable or has an unsupported version/negative value, the ledger is
  **fail-closed**: `healthy=false`, no new paid actions are allowed and `needs_review` is reported.
  It does not silently reset spend or continue charging. Public shows and already confirmed free
  access can still record. Do not hand-edit the file; restore a known-good backup or use the
  audited endpoints.
- One process only: **do not run two XhRec instances with the same account**, and do not share a
  config directory between instances. There is no cross-process/cross-instance deduplication. A
  single instance manages all its rooms, accounts and budgets in-process.
- The local ledger is a conservative policy guard, not a platform bill or a guarantee of exactly-once
  remote billing. The platform does not expose idempotency keys for the paid calls; the recorder
  prevents duplicate local sends as specified above, and unknown outcomes require review.
- Unsettled holds, old charges and old operations persist across restarts. Old episodes that were
  observed offline/ended do not block new episodes, but their charges still count toward the 24h
  spend until they leave the window, and their unsettled amounts still reduce live `available`
  until reconciled by a balance drop or audited reconcile.

### Example: enable guarded paid shows

1. Add an account to `xhamsterlive.json` (`id: "main"`, live cookie) and select it in the room's
   `accounts`.
2. Choose switches, for example via `/api/v2/add` or `/settings`:
   `autoPayTicket=true`, `autoPayGroup=true`, `autoPaySpy=false`, `maxTicketRate=80`,
   `maxGroupRate=20`.
3. Set a global budget: `--dailyTokens 500`, `XHREC_DAILYTOKENS=500`, or
   `curl -k -X POST -d 'cap=500' https://localhost:8090/spend/cap`.
4. Inspect spending and payment state:

```shell
curl -sk https://localhost:8090/spend
curl -sk https://localhost:8090/dashboard | jq '{spend, payment: [.sessions[] | select(.payment != null) | {roomId, state, error, payment}]}'
```

Do not use real accounts or payment endpoints for automated testing. Automated tests in this
repository use mocked platform responses and temporary ledgers only.

## DRM and encrypted HLS

HLS recording deliberately does **not** implement DRM, a CDM, licence acquisition, AES decryption or
key fetching. The adapter classifies playlists and rejects protected or unsupported content with a
permanent driver error, so the scheduler does not retry a protected room forever:

- Playlist keys are tracked per key format; once protected content is actually covered by a key it
  is rejected even if a later `METHOD=NONE` or clear segment appears. DRM takes precedence over
  AES-128; unknown non-`NONE` methods fail closed; protected `EXT-X-SESSION-KEY` declarations are
  rejected; a trailing protected key that covers nothing is ignored until it covers a segment or
  `EXT-X-MAP`.
- AES-128 is reported separately from DRM and is also unsupported. A rejected playlist/window
  produces no new media requests or files; already sealed valid files remain.
- For fMP4, the init segment is checked for protected sample entries (`encv`/`enca`). Only bytes
  already fetched through the normal downloader are inspected (so init transport failures keep
  their normal retry/expiry handling, and encrypted content is rejected only after confirmation).
  Encrypted/unavailable content is never written; no init or media bytes from a rejected batch are
  written.
- This applies only to the HLS paths of XHamsterLive and Chaturbate. ManyVids is a separate RTC
  continuous-source path (`completeUnits=false`, `RAW_ARCHIVE`); it does not use playlist/key or
  init-box detection and is not subject to `HlsEncryptionGuard`.

## ManyVids RTC adapter

ManyVids uses an independently deployed **manyvids-proxy** daemon (Go + Agora Server SDK + ffmpeg).
XhRec does not start or bundle it and never adds it as a sidecar inside its own image. XhRec holds
only the daemon base URL and an optional Bearer token. See
[`tools/manyvids-proxy/README.md`](tools/manyvids-proxy/README.md) for the daemon's build, CLI,
Docker image and limits.

- Build/run the daemon separately (host or its own container), setting a long random
  `MANYVIDS_PROXY_TOKEN` and a private-network listener. The daemon defaults to `0.0.0.0:8091`
  with an empty token; an empty token permits all `/v1/*` requests. Always set the token and do not
  expose port 8091 to the public internet. The provided proxy compose requires the token and binds
  host `127.0.0.1:8091` for local use.
- Configure XhRec through `manyvids.json` (`proxyBaseUrl`, `apiToken`, timeouts) or
  `XHREC_MANYVIDS_PROXY_URL` / `XHREC_MANYVIDS_PROXY_TOKEN`. For separate containers, put both
  containers on the same Docker network and use `http://manyvids-proxy:8091`; do not use the
  `127.0.0.1` host binding from inside another container.
- ManyVids rooms are continuous sources: set `requirements.allowedCuts=["RECONNECT"]` and
  `requirements.allowedOutputs=["RAW_ARCHIVE"]` (for example with `POST /api/v2/settings`), otherwise
  the default HLS requirements reject the source. Only public guest rooms are supported; private or
  paid rooms are not passed to the proxy. The daemon produces MPEG-TS (H.264 + AAC), written raw as
  `.ts` by the Writer.
- Independent compose: `docker compose -f tools/manyvids-proxy/docker-compose.yml up -d --build`
  after exporting `MANYVIDS_PROXY_TOKEN`. The main `docker/docker-compose.yml` does not include the
  proxy service; uncomment `XHREC_MANYVIDS_PROXY_URL` / `XHREC_MANYVIDS_PROXY_TOKEN` there when
  XhRec is attached to the same network.
- Do not publish `/v1/stream` publicly; set the Bearer token even on a private network.

## WebUI & Browser Extension

### Dashboard

`https://localhost:8090` serves the built-in WebUI: manage rooms, view live status, recording
sessions and payment status, control recordings and limits, import favorites, inspect metrics and
toggle log masking. The room list can be filtered by platform, live status (`roomStatus`), record
state (`sessionStatus`), and listening/armed state (`listening`); the filters combine, show a
visible/total count, can be cleared, and persist in browser `localStorage`. The dashboard is served
from the bundled `vue.html`; there is no separate frontend build step.

For XHamsterLive rooms the settings dialog shows five recording switches — **Public shows**,
**Free spy**, **Paid ticket**, **Paid autogroup** (per-minute group), **Paid private** — plus
`Max ticket rate`, `Max group minute rate`, and the payment status panel when a payment operation
exists. The toolbar coins button opens the global 24h budget dialog (`spend24h`, `cap`, split by
kind) and saves through `POST /spend/cap`. Chaturbate rooms keep **Public shows**, **Private shows**
and **Group shows** (`recordPrivate`/`recordGroup`); ManyVids shows **Public shows** only.

The payment panel displays state, reason, operation id and unsettled amount. **Clear unresolved
payment** appears only for allowed states (`pending` never sent, `unknown`, `needs_review`);
**Write off accepted payment** appears for accepted-but-stuck `waiting`/`obtained`;
**Reconcile unsettled amount** appears when a hold can be adjusted after checking the platform
balance. All ask for a reason; write-off and reconcile require additional confirmation. None of
these buttons unlock a new purchase in the current episode — only a new observable episode or
reuse of an old obligation token is possible.

### Import favorites

The heart button imports models favorited by configured accounts:

1. choose the platform (`xhamsterlive` or `chaturbate`; the account dropdown is filled from that
   platform's configured `accounts[]` in its JSON file — there is no `users.txt`);
2. **Fetch Favorites** resolves favorited models to room names; models already in `rooms.json` are
   marked `existing`;
3. select what to import and click **Import Selected**.

Imported rooms are **not armed**; they are written to `rooms.json` with `armed=false` and must be
activated from the room list. The API equivalents are listed under
[Tools and history](#tools-history-and-preview).

### UserScript

[install](https://greasyfork.org/zh-CN/scripts/582444-xhrec-control-panel)
![user script](image-1.png)

## API Reference

All endpoints return JSON unless noted. Query parameters are passed in the URL; administrative
payment endpoints accept `application/x-www-form-urlencoded` and also read query parameters.

**Authentication:** when `XHREC_API_TOKEN` is non-empty, every request except `GET /` and
`GET /favicon.ico` must carry `Authorization: Bearer <token>` or `?token=<token>`; otherwise the
server returns `401`. `apiToken` is not read from `xhrec.json`, `rooms.json` or a platform config;
it is only the environment variable.

**Root vs `/api/v2`:** room-control and payment routes are mounted both at the root (legacy
aliases) and under `/api/v2` (canonical for new clients). Tools, history, diagnostics and the
dashboard are root routes. Differences between the two room-control forms are noted below.

### Room management

Both `/add` and `/api/v2/add` accept:

`name`, `platform` (required for `/api/v2/add`; legacy `/add` defaults to `xhamsterlive`), `quality`
(default `highest`), `active` (`true|false`, default `false`), `limit` (seconds, `0` = unlimited),
`size` (bytes or strings such as `500M`/`2G`), `pkey`, `autopayTicket` (boolean),
`autoPaySpy` (boolean), `autoPayGroup` (boolean), `maxTicketRate` and `maxGroupRate` (non-negative
integers, `0` = unlimited). `/api/v2/add` returns the numeric room id; legacy `/add` returns
`Room added: <name>` when `platform` is omitted, otherwise the id. Invalid flags/numbers return 400.

| Endpoint (also under `/api/v2/`) | Parameters | Description |
|---|---|---|
| `/add` | see above | Add a room and its settings |
| `/remove` | `id` | Remove a room and stop its polling/session |
| `/activate` | `id` | Arm auto-recording |
| `/deactivate` | `id` | Disarm auto-recording |
| `/restart` | `id` | Legacy: restart the room; `/api/v2/restart` refreshes the room and observation |
| `/break` | `id` | Legacy: signal a cut (`NewInit`); `/api/v2/break` is a user stop signal |
| `/quality` | `id`, `q` | Set quality preference (legacy defaults to `highest` if `q` is omitted; `/api/v2` requires `q`) |
| `/limit` | `id`, `seconds` (legacy) / `v` (also accepted) | Time limit in seconds; `0` = unlimited |
| `/sizelimit` | `id`, `size` or `v` | Size limit; `0` = unlimited |
| `/accounts` | `id`, `accounts` | Replace the room's selected account ids (comma-separated; empty clears). Stored as `{platform,id}` refs for the room's platform |
| `/settings` | `id` query/query-string + JSON body | Replace all `RoomSettings` (canonical full-settings entry point) |

`POST /api/v2/settings?id=<id>` example (send `Content-Type: application/json`):

```json
{
  "quality": "highest",
  "timeLimit": 0,
  "sizeLimitBytes": 0,
  "requirements": {
    "allowedCuts": ["COMPLETE_UNIT"],
    "requireResume": false,
    "allowedOutputs": ["INDEPENDENT"]
  },
  "accounts": [{ "platform": "xhamsterlive", "id": "main" }],
  "accessPolicy": {
    "recordPublic": true,
    "recordFreeSpy": true,
    "autoPayTicket": true,
    "autoPayGroup": false,
    "autoPaySpy": false,
    "maxTicketRate": 80,
    "maxGroupRate": 20
  },
  "sourceOptions": {}
}
```

### Room switches and price caps

| Endpoint (also under `/api/v2/`) | Parameters | Description |
|---|---|---|
| `/filter` | `id`, `kind`, `v=true|false` | Toggle one policy flag. `kind`: `public` (`recordPublic`), `freespy` (`recordFreeSpy`), `private` (`recordPrivate`, Chaturbate), `group` (`recordGroup`, Chaturbate only), `ticket` (`autoPayTicket`), `paidspy` (`autoPaySpy`), **`autogroup`** (`autoPayGroup`, XHamsterLive). `group` is never reinterpreted for XHamsterLive |
| `/ratecap` (GET) | `id`, `kind=ticket|group`, `v` (non-negative Long) | Set `maxTicketRate` (`kind=ticket`) or `maxGroupRate` (`kind=group`, tokens per minute). `0` = no cap. Responds `OK` or 400 text on bad parameters |

### Global budget and payment administration

These routes are available at both the root and `/api/v2` (e.g. `/spend` and `/api/v2/spend`).

| Endpoint | Method / parameters | Description |
|---|---|---|
| `/spend` | GET | `{spent24h, cap, kinds:{ticket,group,private}, reserved, unsettled}` for the rolling 24h ledger |
| `/spend/cap` | POST `cap` (form or query, non-negative Long; `0` = unlimited) | Set and persist `dailyTokenCap` in `payments.json`; returns the updated spend JSON. Invalid/negative → 400; fail-closed ledger → 409 |
| `/payments/clear` | POST `operationId`, `reason` (non-blank), optional `operator` (default `api`) | Clear only `pending` never sent, `unknown`, or `needs_review`; see rules above. Returns JSON `{cleared, operationId, state:"cleared", clearedAt, clearedBy, reason, budgetChargeRetained}`; 400/404/409 JSON errors |
| `/payments/write-off` | POST `operationId`, `reason`, optional `operator` | Only `waiting`/`obtained` → `written_off`; charge retained, account hold not auto-released. Returns `{writtenOff, operationId, state, writtenOffAt, writtenOffBy, reason, unsettledAmountRetained}` |
| `/payments/reconcile` | POST `operationId`, `reason`, optional `operator`, optional `remainingUnsettled` | Adjust a hold for allowed states after verifying the platform balance. `remainingUnsettled` non-negative Long, default `0`, must not exceed current `unsettledAmount`. Returns `{reconciled, operationId, state, remainingUnsettled, reconciledAt, operator, reason, unsettledAmount}` |

None of the three administrative actions changes the same-episode purchase ban; see
[Same-episode purchase ban](#same-episode-purchase-ban-restarts-and-new-episodes). A cleared or
written-off record still occupies the episode+action key.

### Status and monitoring

| Endpoint | Description |
|---|---|
| `/` | Built-in WebUI (only GET `/` and `/favicon.ico` bypass API token auth) |
| `/api/v2/list` | Raw `Room[]` catalog entries |
| `/api/v2/status` | `RoomSession[]` with `roomId`, `state`, `status`, `quality`, `precision`, `error`, `accessKind`, optional `payment` |
| `/list` | Legacy array rows (status, armed/listening, recording, name, id, quality, limit seconds) |
| `/status` | Legacy per-room transfer/status map including `id`, `name`, `platform`, counters and running downloads |
| `/dashboard` | Consolidated `{rooms, sessions, statuses, spend, listv2, metrics}`; `spend` is the same shape as `/spend` |
| `/platforms` | Sorted registered platform ids (`chaturbate`, `manyvids`, `xhamsterlive` depending on modules) |
| `/metrics` | Prometheus text metrics |
| `/graceful-stop` | Drain recordings/post-processing and stop the server (does not disarm rooms first) |
| `/stop-server` | Disarm rooms, finish in-flight work and exit |
| `/diagnose` | Diagnostics index or actor summary; see below |
| `/debug/stream` | Live NDJSON tap; see below |
| `/log/level` | GET returns `{level, levels}`; POST form `level=TRACE|DEBUG|INFO|WARN|ERROR|OFF` changes and persists it in `rooms.json` |
| `/mask/status`, `/mask/toggle` | Read/toggle log masking; persisted as `rooms.json.mask` |
| `/cdn/clear-cooldown` | `platform` (default `xhamsterlive`), `host` clears a CDN cooldown for that host |
| `/config/hosts` | GET with `platform`; POST form host keys for that adapter; persists `rooms.json.hosts` and applies live |
| `/ml/status`, `/ml/train` | Prediction model status / retrain trigger |
| `/model/schedule`, `/model/schedule/all`, `/model/schedule/grid` | Schedule prediction views (room selection by `id`/`name`, optional `platform`) |
| `/preview/latest`, `/preview/sprite`, `/preview/index` | Preview image/sprite/index for a room (`id` or `name`, optional `platform`) |
| `/mse/live` | Live in-progress MP4 preview stream for a room (`id`) |

`RoomSession.state` is one of `Disabled`, `Armed`, `Preparing`, `Recording`, `Stopping`,
`Failed`; `status` is `LIVE`, `OFFLINE`, `ENDED` or `UNKNOWN`. `error` carries a safe diagnostic
text. `payment` (when present) is the view described under
[Operation states](#operation-states-clear-write-off-and-reconcile).

### Tools, history and preview

| Endpoint | Parameters | Description |
|---|---|---|
| `/users` | `platform` (default `xhamsterlive`) | Configured accounts exposed by that adapter: config account `id`, `userId`, `username`, `coins` (refreshed display snapshot, persisted to `xhamsterlive.json`), and `default` flag; cookies never returned |
| `/favorites/candidates` | `platform` (default `xhamsterlive`), `users` (comma-separated ids) | Favorited models resolved to names; `existing` marks rooms already in `rooms.json` |
| `/favorites/import` | POST form `ids`, optional `platform` | Import picked models as unarmed rooms |
| `/ml/*`, `/model/schedule*`, `/preview/*` | see above | Prediction, schedule and preview data |

Preview sampling: the background sampler checks armed, publicly-live rooms once per minute and stores one platform snapshot per five-minute slot; `/preview/index` keeps the latest 24 samples (two hours) for sprite scrubbing and files older than 24 hours are removed from disk. Samples keep their native format (WebP/PNG/JPEG; WebP is decoded with the Java ImageIO WebP plugin, and only the sprite atlas is encoded as JPEG). For XHammerLive rooms, the cam API provides an avatar (`avatarUrlThumb` first, then `previewUrl*` fallbacks), cached on demand for 24 hours and exposed as `avatar`/`avatarAt` in `/preview/index`; Chaturbate's offline fallback tries its room image endpoint `/ri/<slug>.jpg` (shown only when it returns a usable image, otherwise the placeholder remains). `avatar=1` makes `/preview/latest` prefer the native avatar/offline image, while `avatar=0` forbids fallback and returns only a sample or live snapshot (the WebUI uses this mode for live/recording rooms). With image preview enabled, the WebUI uses `avatar=1` and shows offline images only for offline rooms.

There is no `list.conf`/`users.txt`/`xhrec.json` API or file reader in 2.x. Host overrides use
`/config/hosts` and are stored in `rooms.json`; log level and masking are also stored in
`rooms.json`.

### Diagnostics & debug stream

`/diagnose` (no `actor`) returns the live component index (`components[].name/sections`), the debug
tap state (`monitor.watched`, `monitor.dropped`) and a payments summary (`payments.healthy`,
`spent24h`, `cap`, `reserved`, `unsettled`, `operations`, `needsReview`).
`GET /diagnose?actor=<name>&section=summary` returns that component's live summary (identity,
liveness, mailbox depth/capacity); unknown actors return 404. `WriterComponent` additionally exposes
`section=entries` with open files and byte counts. There are no old per-room preconfig/hint state
machines or resume-mark diagnostic fields to query here; use `/api/v2/status`, `RoomSession.error`
and `RoomSession.payment` instead.

`/debug/stream?types=request,data,event` is an NDJSON tap (`types` is a comma-separated subset of
`request`, `data`, `event`; default `request,data`). It first emits a `hello` line, then events and
periodic `heartbeat` lines while connected; only armed while a client is attached and drops oldest
lines for slow clients rather than stalling the recorder. Example:

```shell
curl -skN "https://localhost:8090/debug/stream?types=request" | jq -c 'select(.kind=="request" and .ms > 100)'
curl -skN "https://localhost:8090/debug/stream?types=request,data" | jq -c '.'
```

## Post Processing

Defined in `postprocessor.json` (path overridable with `-post` / `XHREC_POST`). Processors run in
order after a recording file is finalized. If the file is absent or has no `default` processors,
XhRec falls back to a single `move` processor into the output directory. Supported `type` values:

| Type | Required / optional fields | Description |
|---|---|---|
| `fix_stamp` | `output` | Fix MP4 timestamps |
| `move` | `output`; optional `date_pattern` (default `yyyy-MM-dd-HHmmss`) | Move/rename output using template variables |
| `slice` | `output`, `duration` (whole seconds, numeric or numeric string) | Split into segments |
| `shell` | `cmd` (array); optional `noreturn` (default `true`), `remove_input` (default `false`), `date_pattern` | Run a command; `noreturn: true` does not wait for its exit |

Template variables available in `move` destinations and `shell` arguments: `{{ROOM_NAME}}`,
`{{ROOM_ID}}`, `{{RECORD_START}}`, `{{RECORD_END}}`, `{{RECORD_DURATION}}` (seconds),
`{{RECORD_DURATION_STR}}`, `{{RECORD_QUALITY}}`, `{{INPUT_ABS}}`, `{{INPUT_DIR}}`, `{{INPUT_NAME}}`,
`{{INPUT_NAME_NOEXT}}`, `{{TOTAL_FRAMES}}`, `{{TOTAL_FRAMES_GUESS}}`.

### Startup recovery

Before starting writers, XhRec scans the root of `XHREC_TMP` for leftover recordings from a previous
run: finalized files with a duration suffix and interrupted `-init` files. Interrupted files at least
as large as the minimum output size are sealed using their last-modified time as the end time and
renamed with a duration suffix. Every candidate (oldest first) is queued at startup into the normal
post-processing pipeline asynchronously, so it follows the configured processors exactly like a
newly closed recording.

Room id/start time/duration are parsed from v1/v2 recording names; the room name and quality are
enriched from the current room catalog when available. Hidden files, empty/too-small files,
unrecognized names, sidecars and `.fixed` outputs are ignored. Because the original temp file stays
until post-processing succeeds, a failed processor is retried on the next restart. Built-in
`fix_stamp` and `slice` overwrite existing outputs on retry, and `move` overwrites its destination;
custom `shell` processors should likewise tolerate replay. Files already moved out of the temp
directory are not scanned.

Example:

```json
{
  "default": [
    { "type": "fix_stamp", "output": "out" },
    {
      "type": "move",
      "output": "out/[{{ROOM_ID}}]{{ROOM_NAME}}@{{RECORD_START}}-{{RECORD_END}} {{RECORD_DURATION_STR}}",
      "date_pattern": "yyyy-MM-dd HH:mm:ss"
    },
    { "type": "slice", "output": "out", "duration": 70 },
    {
      "type": "shell",
      "noreturn": true,
      "remove_input": false,
      "date_pattern": "yyyy-MM-dd_HH-mm-ss",
      "cmd": [
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-stats",
        "-i", "{{INPUT_ABS}}",
        "-vf", "thumbnail={{TOTAL_FRAMES_GUESS}}/400,scale=200:-1,tile=20x20",
        "-vframes", "1", "{{INPUT_DIR}}/{{INPUT_NAME_NOEXT}}.thumb.png", "-y"
      ]
    }
  ]
}
```

Note that `slice.duration` is seconds in the 2.x parser (for example `70`), not the old `1m10s`
syntax.

## Logging & Monitoring

Logs are written to `logs/xhrec.log` with daily rolling archives (`logs/xhrec.yyyy-MM-dd.log`) and
to the console. The root level applies immediately and is persisted in `rooms.json` (`logLevel`).

### Log Masking

Sensitive information is masked in log output by default; the `mask` field in `rooms.json` records
the display setting. **Production should keep masking ON.** With mask ON, complete `Cookie:`
headers (every `name=value` pair, any cookie name/count; raw values without `=` fail closed to the
line/field boundary), quoted `cookie=...` forms, `Set-Cookie`, quoted or plain `Authorization`/
`Proxy-Authorization`, `aclAuth`/`pkey`, token/modelToken/csrfToken/csrfTimestamp/session ids,
hyphenated auth headers (`X-Api-Key`, `X-Auth-Token`, `X-CSRF-Token`, `X-Session-Token`,
`X-Access-Token`) and AWS/Google/CDN signature families (`X-Amz-*`, `X-Goog-*`, `Key-Pair-Id`,
`Policy`, `Credential`, `Signature`, `Security-Token`) become `***`. JSON/object forms with optional
quoted keys (`{"token":"...","next":"kept"}`) replace only the value; closing quotes, following keys
and `nextField=...` fields survive. Dynamic strings (model names, usernames, room ids) are
registered at startup and replaced with stable hashes; room ids use the same hash as the room's
model name, so `roomId=` and URLs containing a model id remain correlatable without displaying the
identity. A bare number elsewhere is left untouched. Throwable stacks and HTTP wire/TRACE messages
use the same enabled switch but are stricter while ON: complete URLs collapse to `<url>` and
registered model/account names and room ids are masked, while the exception class and stack frames
remain.

**`mask=false` deliberately disables redaction and preserves the original text** for ordinary
messages, throwable stacks, Actor/Writer error logs and ClientManager TRACE/wire output. That mode
can expose cookies, tokens, CSRF values, signed URLs and registered identities and is intended only
for controlled local debugging; do not run it on an untrusted or shared log sink. Toggle display
masking at runtime with the WebUI eye icon or:

```shell
curl -k https://localhost:8090/mask/status
curl -k https://localhost:8090/mask/toggle
```

### Log level

```shell
curl -sk https://localhost:8090/log/level
# {"level":"INFO","levels":["TRACE","DEBUG","INFO","WARN","ERROR","OFF"]}
curl -sk -X POST -d "level=TRACE" https://localhost:8090/log/level
# TRACE
```

Invalid levels return HTTP 400. The setting is persisted to `rooms.json` and survives restart; the
noisy third-party loggers pinned in `logback.xml` keep their own levels.

Log statements use stable `key=value` fields (for example `roomId=… platform=… scope=scheduler
state=Armed->Preparing reason=… attempt=…`); `roomId`/model names still pass through the normal
production mask converter. Levels have the following operational meaning:

- **ERROR** — needs human action or risks data loss/correctness: file open/write/close/move
  failure, lost postprocessor `FileReady`, unhandled actor exception, startup/ledger failure.
- **WARN** — degraded but limited/expected-to-self-heal failure: an operation failed permanently
  or exhausted retries, a single postprocessor failed while the original file is kept, attachment
  move failed, first/ongoing poll, WebSocket, subscription, download or payment needs-review
  failure. Repeated failures are throttled: first occurrence WARN, further attempts DEBUG with
  counts/backoff; recovery is INFO. Empty/small file cleanup is DEBUG, not WARN/ERROR.
- **INFO** — default operational timeline: runtime start/stop, configuration/control audits
  (`action=activate/deactivate/set_*`), room observation tuple changes (`state`, `accessKind`,
  `episode`), scheduler state transitions (`Armed/Preparing/Recording/Stopping/Failed`, deduplicated
  so a repeated tick or retry flap does not spam), session start/end/first segment/rotation/gap
  summary, file open/close summary, postprocessor file start/done summary, WebSocket connection/
  recovery and payment/admin audits.
- **DEBUG** — diagnostic detail for a specific room/attempt: retry/backoff and scheduled retry,
  per-processor timing, duplicate/retry state flaps, late preview/attachment drops, safe file paths.
- **TRACE** — short-lived deep diagnostics only (for example redacted HTTP client messages, FSM
  snapshots, per-data trace); not intended for always-on production use.

Every new logger is a normal SLF4J/Logback logger, so the root `/log/level` setting (or
`rooms.json.logLevel` on restart) controls all of them; fixed noisy third-party
loggers stay pinned independently. New structured templates never include raw cookies, CSRF
values/timestamps, Authorization values, tokens, signed URLs, request/response bodies or raw chat
events. URLs and exception/HTTP/probe/wire messages are reduced to safe reason codes/types; shell
postprocessors log only program name, argument count, output line counts and exit code, never the
substituted command or stdout/stderr content. When masking is ON, the production converter redacts the full Cookie header and all signed-query/
header families; throwable stacks and HTTP wire messages additionally hide whole URLs and
registered dynamic identities. When masking is OFF, these log paths preserve raw text by design,
including throwable messages and HTTP wire/TRACE lines; use only for controlled debugging.

### Diagnosing a stalled recording

1. Check `GET /api/v2/status` (or the dashboard): `state` should be `Recording`, `status` should be
   `LIVE`, `error` should be empty and, for XHamsterLive, `payment` should not be `needs_review`.
   A room whose `payment.reasonCode` is `rate_above_cap`, `daily_budget_spent`,
   `insufficient_balance`, `insufficient_available`, `free_join_pending` or
   `same_episode_purchase_blocked` is waiting for policy/budget/balance or a new episode, not simply
   stalled.
2. `GET /diagnose` lists live components and payment health; `GET /diagnose?actor=WriterComponent`
   shows open files and bytes written. Follow a room's requests and downloads with
   `/debug/stream?types=request,data`.
3. Logs: in `logs/xhrec.log` search by `roomId=` or `platform=` and `scope=observation` for the
   LIVE/accessKind/episode tuple, `scope=scheduler` for `Armed/Preparing/Recording/Stopping/Failed`
   with reason and attempt (for example `state=Armed->Preparing`, `state=Preparing->Recording`,
   `state=Recording->Stopping reason=UserStop`). `scope=session` has one start/end per recording,
   one `event=first_segment`, `event=rotate reason=NewInit|SizeLimit|TimeLimit`, and the first
   `event=segment_gap` is WARN with count; `scope=downloader` has `event=retry` DEBUG, `event=expired`
   WARN and throttled `event=fetch_failed`; `scope=postprocessor` has file start/done INFO,
   processor DEBUG and file/processor failure WARN (`fileKept=true`); `scope=writer` has
   `event=file_open|file_close` with `fileKey=generation/ordinal`, bytes and duration. If the level
   is INFO and no scheduler/session line exists for the room, raise `/log/level` to DEBUG while
   reproducing, then restore INFO; third-party Netty/Ktor internals remain OFF.
4. Metrics: `GET /metrics` exposes Prometheus families such as `xhrec_segments_skipped_total`,
   `xhrec_segment_missing_total`, `xhrec_bytes_write_total`, `xhrec_room_armed`,
   `xhrec_recording` and room/session/actor families. The exact set is defined by
   `MetricComponent.kt`; the Grafana dashboard can be used as an example (`grafana-push-dashboard.py`,
   `grafana-xhrec-dashboard.json`).
5. `GET /diagnose` `payments.healthy=false` means the payment ledger is fail-closed after a corrupt
   `payments.json`. Restore a backup or follow the audited recovery procedure; do not delete the
   file to “start clean”.

## Migration from 1.x

There is **no automatic migration**, but the formal Release includes the `migrate-v1-to-v2.py` helper (repo path `tools/migrate-v1-to-v2.py`). It reads the old directory's `list.conf`, `users.txt` and `xhrec.json`, and writes NEW files (`xhamsterlive.json`, `migration-plan.json`, `v2.env`, `MIGRATION-README.txt`) into a fresh output directory. It never edits the old files or overwrites `rooms.json`. Review the output and account/secret permissions, then use `--apply` to create rooms through the running 2.x API (the server resolves platform channel IDs):

```bash
# 1) offline conversion into a new private directory (mode 0600)
python3 migrate-v1-to-v2.py --v1-dir /old/xhrec-config --out /tmp/xhrec-v2-migration
# 2) after starting 2.x with the generated xhamsterlive.json / v2.env, apply rooms + log level/mask
python3 migrate-v1-to-v2.py --v1-dir /old/xhrec-config --out /tmp/xhrec-v2-migration --force \
  --apply --insecure --server https://localhost:8090
# add --token "$XHREC_API_TOKEN" if the 2.x API requires authentication
```

The script refuses to overwrite existing output without `--force`; paid switches, account cookies, caps and spend history are not silently activated. Review every warning and verify after applying. You can also follow the table below to rebuild the 2.x files by hand:

| 1.x | 2.x replacement |
|---|---|
| `list.conf` (rooms, filters, limits, `autopay:*`, `maxticket`/`maxgroup`) | `rooms.json` (RoomCatalog v2). Rooms are normally added through `/api/v2/add`, `/settings` or the WebUI. Old lines are not parsed |
| `users.txt` (cookies for automatic payments) | `accounts[]` in `xhamsterlive.json` and/or `chaturbate.json`, then select account ids in `RoomSettings.accounts` |
| `xhrec.json` (`apiToken`, `logLevel`, `maskSensitiveLogs`, hosts, decrypt keys) | `XHREC_API_TOKEN` environment variable; `logLevel` and `mask` in `rooms.json`; `/config/hosts` writes `rooms.json.hosts`; XHamsterLive keys/accounts in `xhamsterlive.json`; `dailyTokenCap` in `payments.json` |
| 1.x `/dashboard`/diagnostics hints and per-component detail shapes | `/dashboard` now returns `rooms`, `sessions`, `statuses`, `spend`, `listv2`, `metrics`; `/api/v2/status` returns `RoomSession` including `payment`; `/diagnose` is a live component index/summary plus `WriterComponent` entries |
| 1.x “only ticket/private auto pay” flags | XHamsterLive `accessPolicy`: `autoPayTicket`, `autoPayGroup` (per-minute group; wire alias `autogroup`), `autoPaySpy`; caps `maxTicketRate`, `maxGroupRate` |
| Old `autopay` / `autopay:ticket` / `autopay:group` / `autopay:private` tokens | Semantic mapping only (not parsed): `autopay` = ticket + private, **never group**; `autopay:ticket` = `autoPayTicket`; `autopay:group` = `autoPayGroup`; `autopay:private` = `autoPaySpy` |
| `maxticket:<n>` / `maxgroup:<n>` | `maxTicketRate:<n>` / `maxGroupRate:<n>` in `accessPolicy` (non-negative Long, `0` = unlimited) |
| Old `nopublic` / `nofreespy` | `recordPublic=false` / `recordFreeSpy=false` in `accessPolicy` |
| Old `q:` / `limit:` / `size:` / `pkey:` tokens | `quality` / `timeLimit` (milliseconds) / `sizeLimitBytes` / `sourceOptions.pkey` |
| 1.x fixed/global payment settings | 2.x has only per-platform policy switches/caps plus the global 24h `dailyTokenCap`; there is no automatic conversion of old spend state. Review old 1.x paid-show behavior before enabling paid switches |

After migrating, verify with `GET /platforms`, `GET /api/v2/list`, `GET /api/v2/status` and
`GET /spend`. Run XhRec 2.x with only one instance managing a given account/config directory. The
old `REFACTOR_PLAN.md` and other historical notes describe earlier 1.x implementation and are not
operational instructions for 2.x.

## Development notes

- Module layout: root project (recorder, WebUI, tests) and `:cutter` subproject (XhCut). The
  XHamsterLive/Chaturbate/ManyVids adapters and platform contracts live under
  `src/main/kotlin/github/rikacelery/v3/platform` and `platforms/`; recording sessions, writer and
  scheduler are under `components/`; the payment ledger/coordinator is under `payments/`.
- Automated tests are mock-only: fake HTTP engines, temporary directories and ephemeral ports; no
  live platform calls, real cookies or real paid requests. Do not add a real paid call to tests.
- The ManyVids proxy has its own Go tests (`cd tools/manyvids-proxy && go test ./...`) and optional
  `-race`; it is not compiled by Gradle.
- Build artifacts: `build/libs/XhRec-all.jar` and `cutter/build/libs/cutter-all.jar` after
  `./gradlew shadowJar` (or `build`).

![grafana](img_1.png)
