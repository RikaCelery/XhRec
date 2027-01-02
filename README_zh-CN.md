# XhREC

[English](README.md)

XhRec 是基于 2.x 平台框架的 Kotlin/JVM 直播录制器：按房间配置访问策略与账号、可插拔平台适配器、有序录制、后处理、WebUI 与 Prometheus 指标。仓库包含两个组件：录制端 **XhRec**，以及剪辑录制结果的远程粗剪工具 **[XhCut](#xhcut--剪辑端)**。

> **XhRec 2.x 不是 1.x 的原地升级。** 房间配置从 `list.conf` 改为版本化的 `rooms.json`；`users.txt` 改为各平台独立的账号配置；`xhrec.json` 被拆分到 `rooms.json`、各平台配置文件以及付费账本 `payments.json`。**任何 1.x 文件都不会自动导入**，请先阅读[从 1.x 迁移](#从-1x-迁移)。

## 快速开始

要求：OpenJDK/Temurin 17 与 Gradle wrapper（`./gradlew`）。**请使用 OpenJDK/Temurin 17 或官方 Docker 镜像**；Oracle JRE 等严格校验 JCE 的运行环境可能拒绝用于 Chaturbate 浏览器指纹伪装的 BouncyCastle 提供者，并抛出 `SecurityException`（添加房间失败 `JCE cannot authenticate the provider BC`）。XhCut 的容器另外需要录制主机上有 ffmpeg。

```shell
./gradlew build
java -jar build/libs/XhRec-all.jar
```

打开 `https://localhost:8090` 进入控制台。没有任何配置文件时，录制器以空房间目录和平台默认值启动。桌面浏览器首次访问会提示自签名证书 `xhrec.keystore` 不受信任，这是正常现象。

常用开发/验证命令：

```shell
./gradlew test          # 录制端测试（全 mock，不访问真实平台）
./gradlew check         # 所有 JVM 模块（含 XhCut）检查
./gradlew build         # 测试 + 可执行 jar
./gradlew shadowJar     # build/libs/XhRec-all.jar 与 cutter/build/libs/cutter-all.jar
```

ManyVids 代理是独立的 Go 服务，自带测试和容器，见 [ManyVids RTC 适配器](#manyvids-rtc-适配器)。

## XhCut — 剪辑端

XhCut 是专为剪辑 XhRec 录制结果而生的远程粗剪工具。`./gradlew build` 会一并构建两个组件，每次 release 都随 `XhRec-all.jar` 提供 `XhCut-all.jar`。

它为“低带宽剪 6 小时级原始录像”设计：文件访问与**全部 ffmpeg 计算都在录制主机内完成**，浏览器只取低码率预览，原始文件不必拷到剪辑机器上。

- 主时间轴 + 辅助车道：解析 XhRec 的 `.event`，把平台事件（玩具 / 礼物 / 等级…）映射到媒体时间
- 无损剪切：始终 `-c copy`，并先把 `-ss` 对齐到关键帧
- 按需 HLS 低清预览，拖动时画面即时跟随；导出队列 + `.llc` JSON5 项目读写
- 电平/频谱图：音频已归一化，轻录的场次不再是一条平线；频谱使用对数频率轴
- 媒体库：Shift 区间多选、删除不需要的素材、缓存容量上限、可选“导出后删除源文件”

```shell
java -jar cutter/build/libs/cutter-all.jar -m /media/nas/out -o /media/nas/cuts -c /mnt/xhcut_cache
# release 中同一个 jar 叫 XhCut-all.jar；然后打开 http://<主机>:8092/
```

三个位置必填，缺少任一个会直接报错，不会回退到镜像内路径；容器通过 `XHCUT_MEDIA` / `XHCUT_OUT` / `XHCUT_CACHE` 提供。部署、快捷键与时间轴设计见 [`cutter/README.md`](cutter/README.md)。

## CLI 选项

每个选项都可用 `XHREC_` 前缀环境变量替代。除非另有说明，命令行参数优先于环境变量，环境变量优先于内置默认值。

| 选项 | 环境变量 | 说明 | 默认值 |
|---|---|---|---|
| `-f`, `--file` | `XHREC_FILE` | 房间目录路径（`rooms.json`，RoomCatalog v2） | `rooms.json` |
| `-o`, `--output` | `XHREC_OUTPUT` | 录制输出目录 | `out` |
| `-t`, `--tmp` | `XHREC_TMP` | 临时下载目录 | `tmp` |
| `-p`, `--port` | `XHREC_PORT` | HTTP/HTTPS 端口 | `8090` |
| `-s`, `--tls` | `XHREC_TLS` | 使用自签名证书启用 HTTPS | `true` |
| `-post` | `XHREC_POST` | 后处理器配置 | `postprocessor.json` |
| `--dailyTokens` | `XHREC_DAILYTOKENS` | XHamsterLive 付费节目全局滚动 24h 代币预算（`0` = 不限） | `0` |

`--dailyTokens` 没有短选项。预算优先级为 **flag > 环境变量 > `payments.json` 中持久化的值 > `0`**；显式 flag/env 会覆盖并写回。值必须是非负十进制整数；负数或非法值会让启动报错，而不是静默变成不限或 0。`0` 表示不限。

`XHREC_API_TOKEN` 是可选环境变量，不是 CLI 选项。非空时保护 HTTP API 与 WebUI（见 [API 参考](#api-参考)）。

其他环境变量属于各组件：`XHREC_XHLIVE_CONFIG`、`XHREC_CB_CONFIG`、`XHREC_MANYVIDS_CONFIG`、`XHREC_MANYVIDS_PROXY_URL`、`XHREC_MANYVIDS_PROXY_TOKEN`（见[配置](#配置)）。

```shell
java -jar build/libs/XhRec-all.jar -p 12340 -f rooms.json -post postprocessor.json -t /tmp/xhrec -o /out
```

2.x **没有** `-u` / `--users` 选项和 `XHREC_USERS` 变量。账号位于平台配置文件（`xhamsterlive.json`、`chaturbate.json`），见[从 1.x 迁移](#从-1x-迁移)。

Docker Compose（[`docker/docker-compose.yml`](docker/docker-compose.yml)）设置了 `XHREC_OUTPUT`、`XHREC_TMP`、`XHREC_FILE`、`XHREC_POST`、三个平台配置变量，以及可选的 `XHREC_API_TOKEN` / `XHREC_DAILYTOKENS` 和下述 JVM 内存预算变量。入口脚本会在 `exec java ... -jar xhrec.jar "$@"` 前加入有界的 JVM 默认参数；没有软链接，也没有 `xhrec.json`。

## Docker 与部署

`docker/Dockerfile` 分两阶段构建运行镜像：builder 执行 `./gradlew shadowJar`，运行阶段把 `/app/build/libs/*-all.jar` 复制为 `/app/xhrec.jar`；入口脚本默认使用 `-Xms32m -Xmx160m -XX:+UseSerialGC -XX:ActiveProcessorCount=2 -Dkotlinx.coroutines.scheduler.max.pool.size=8`，再 `exec java ... -jar xhrec.jar "$@"`。运行镜像包含 ffmpeg 与 tzdata，暴露端口 `8090`。

最简单的部署是使用提供的 Compose 文件。相对卷 `./config`、`./recordings`、`./tmp` 按 **Compose 文件所在目录**（`docker/`）解析，因此建议这样启动：

```shell
cd docker
docker compose up -d --build
```

在仓库根目录执行等价命令 `docker compose -f docker/docker-compose.yml up -d --build` 时，宿主机目录同样是 `docker/config`、`docker/recordings`、`docker/tmp`。启动前创建这些目录，并把 `rooms.json`、可选的 `payments.json`、各平台 JSON（`xhamsterlive.json`、`chaturbate.json`、`manyvids.json`）与可选 `postprocessor.json` 放入 `docker/config`：

```shell
mkdir -p docker/config docker/recordings docker/tmp
# 复制或创建 docker/config/rooms.json、docker/config/xhamsterlive.json 等
docker compose -f docker/docker-compose.yml up -d --build
```

Compose 挂载：

- `docker/config` → `/app/config`：`XHREC_FILE=/app/config/rooms.json`、`XHREC_POST=/app/config/postprocessor.json`，以及可选的 `XHREC_XHLIVE_CONFIG`、`XHREC_CB_CONFIG`、`XHREC_MANYVIDS_CONFIG`。**务必备份该目录**，特别是记录付费义务与 24h 花费的 `payments.json`，并同时备份 `rooms.json` 与平台 JSON。删除或损坏 `payments.json` 不是“重置”：损坏时账本 fail-closed，删除会失去重复购买保护。请恢复已知良好备份或使用审计化支付端点。
- `docker/recordings` → `/app/recordings`：`XHREC_OUTPUT=/app/recordings`（完成的录制文件）。
- `docker/tmp` → `/app/tmp`：`XHREC_TMP=/app/tmp`（下载中的临时文件；封口完成前保留）。

可选 Compose 环境变量（在 `docker/docker-compose.yml` 取消注释或通过本地 override 设置）：`XHREC_API_TOKEN` 保护 API/WebUI（建议用 Docker secret 或受管环境变量）；`XHREC_DAILYTOKENS` 设置全局滚动 24h 付费预算（`0` = 不限）；`XHREC_TLS`、`XHREC_PORT` 覆盖默认值（`true`、`8090`），端口需与发布端口一致。控制台地址为 `https://localhost:8090`（自签名证书）。

### 内存预算与共享 HTTP transport

容器入口显式设置较小的 JVM 内存预算，避免本机实测到的 JVM 默认 4GiB 最大堆/G1 持续扩张。各部分均可在 Compose 环境或本地 override 中覆盖：

| 变量 | 默认值 | 含义 |
|---|---|---|
| `XHREC_JAVA_XMS` | `-Xms32m` | 初始提交堆 |
| `XHREC_JAVA_XMX` | `-Xmx160m` | 最大堆；高码率房间较多时调大 |
| `XHREC_JAVA_GC` | `-XX:+UseSerialGC` | 单线程 GC，降低 GC 原生内存与线程开销 |
| `XHREC_JAVA_CPU` | `-XX:ActiveProcessorCount=2` | 限制 JVM GC/编译并行度与探测到的 CPU 数 |
| `XHREC_JAVA_WORKERS` | `-Dkotlinx.coroutines.scheduler.max.pool.size=8` | 保留 8 个 `Dispatchers.Default` worker 以支持可扩展房间处理（IO 有独立池） |
| `XHREC_JAVA_OPTS` | 未设置 | 完整替换 JVM 参数（按空白分词）；空字符串 = JVM 原始默认值 |
| `XHREC_HTTP_MAX_REQUESTS` | `256` | 每个共享 OkHttp Dispatcher 的 `maxRequests` 与 `maxRequestsPerHost`；非法/非正数回退 256 |

`docker/docker-compose.yml` 设置 `mem_limit: 384m`，为原生内存/Metaspace/代码缓存/线程留余量。该限制是容器安全上限，不保证任意负载的 RSS 都低于它；高码率或大房间数请同时调大 `XHREC_JAVA_XMX` 与内存上限，若硬件上 Serial GC 停顿不可接受，可改用 `XHREC_JAVA_OPTS="-Xms64m -Xmx256m -XX:+UseG1GC"`。在 Docker 外直接 `java -jar build/libs/XhRec-all.jar` 不会读取这些变量，请自行显式传入相同参数。

**为什么是 160m 和 workers=8。** t33/t35 重复测试发现 `128m`+8 Default workers 在 128 房合成高载下会非确定性 OOM；`128m`+4 workers 只是把压力转为降低应用并发并抬高 GC 停顿，对数百/数千房间不可扩展。默认保留全部 8 个应用 worker 并用 `160m` 堆余量；网络在途并发在 HTTP transport 层单独设界（见下），而不是限制协程 worker。不得把旧的 `128m/pool8` 默认描述为稳定。

Mac arm64 / Temurin 17 本地实测（进程内合成录制驱动，仅环回、无凭据；`ps` KiB/1024=MiB；走真实 RecorderRuntime/Scheduler/Session/Writer/MseStore/Metric；跳过预览帧不影响录制字节完整性）：

| 场景 | t31 基线（JVM 默认 G1） | 最终默认（`160m/pool8` + MseStore + 共享 HTTP） |
|---|---|---|
| 实际 jar、空目录、`/metrics` 热身 12s | 160.7MiB RSS、提交堆约 68MiB、36 线程 | **131.0MiB** 峰值、提交堆约 31MiB、22 线程、GC 总 29ms |
| 1 个活跃合成房间、512KiB/2s、12s | 未单独测（参考上方空载下限） | **120.8MiB** 峰值、21 线程、9/9 成功、GC 总 29ms |
| 32 活跃房间、512KiB/2s、32s | 峰值 317.8MiB、提交堆 334MiB、50 线程 | **151.8MiB** 峰值、26 线程、608/608 成功、GC 总 90ms（t33 另有 147–156MiB） |
| 128 活跃房间、1MiB/2s（t35 最终 3 轮：40s、40s、60s） | 峰值 872.7MiB、提交堆 2.50GiB、103 线程 | **峰值 215.4 / 262.8 / 274.2MiB**、每轮 26 线程、成功 2944/2944/4224、OOM/ERROR 0、GC 总 635/549/742ms |
| 128 活跃房间、同负载（t33 独立候选 A 3 轮） | — | 224.23 / 256.78 / 280.69MiB，全部健康，GC 总 389.1/672.4/317.2ms，最大停顿 31.0–51.3ms |

**≤200MiB 只针对 warm idle 与典型 32 房负载。** 上述 6 轮健康 `160m/pool8` 高载实测为 **约 215–281MiB**（均值约252MiB），**不是** ≤200MiB 负载，也不作任意/高载 ≤200MiB 的声明。差距来自已提交堆与 JVM 固定的 native/Metaspace/code/线程开销，不是残留 Mse 预览媒体。本机 JVM/native 栈尚未证明可重复的健康高载 ≤200MiB 档位；若这是硬指标，需另立项进一步降低在途网络字节/缓冲区或采用非阻塞 NIO/虚拟线程等方案，并在 Linux 容器/cgroup 与更长真实负载复测。低堆探针（`128m/pool4`、`96m`、`80m`）要么靠降低并发不可扩展，要么出现 OOM/GC 回退，均非默认；`160m` G1 健康但约269–277MiB且线程更多，`192m` 探索性一轮约304MiB，也非默认。

`MseStore`（`/mse/live`）仍是旁路预览，录制不依赖它。只有至少一个 SSE 订阅者的房间保留一个最新媒体段（零观看者 = 零媒体字节常驻）；init/房间元数据在开始与数据两条路径受硬上限（64 房间、每房 init 1MiB/总计 8MiB）；最后订阅者退出立即释放媒体，StreamEnd 释放全部状态。每个慢观看者只有 4 帧队列：满时丢弃较新的媒体帧、保留 init，新 init 清空旧代队列。跳过预览帧不影响写入字节、Writer 队列或最终文件。最终直方图：typical32 `[B`=4.42MB、`RoomState`=32、无 `SegmentEntry`；high128 `[B`=5.05MB、`RoomState`=64、无 `SegmentEntry`（t31 基线 high128 `[B`=132.88MiB、128 个保留段）。

**HTTP 客户端所有权（t37 结构性修复）。** `ClientManager` 将调用方**key 租约**与底层**共享 transport** 分离。transport profile 为 `(direct/proxied/impersonated, http1, expectSuccess, role/pool policy, proxy, impersonated TLS profile + cookieJarKey)`。同 profile 的 key 共享一个 Ktor `HttpClient` 及其 OkHttp engine/Dispatcher/ConnectionPool。Chat 匿名公开房间共享匿名 jar；不同账号 `cookieJarKey` 永远是不同 transport，cookie jar 绝不合并。已 seed/登录 cookie 保留在各自 jar 内，个别 key evict 不丢会话，但不会跨 jar。

- 真实 driver key 分类：`cb_<slug>_m3u8`、`xhlive_<id>_m3u8`、`cb_m3u8_<slug>`、`xhlive_m3u8_<id>` 为 playlist；`xhlive_master_<id>`/`master_*` 为 master；`cb_<slug>_seg`、`xhlive_<id>_seg`、`dl_*` 为 download；`preconfig_*` 为 preconfig；`px_*` 为 proxy。playlist/master/preconfig 使用短池（`maxIdle=4`、keep-alive 30s）、ping 与连接遥测；download/other 使用长池（`maxIdle=16`、5min），不加每请求 listener 开销。probe/master 解析客户端在 resolver `finally` 中 evict。
- 每个共享 transport 有独立的有界 OkHttp `Dispatcher`：默认 `maxRequests=256`、`maxRequestsPerHost=256`，可由 `XHREC_HTTP_MAX_REQUESTS` 覆盖。排队在 OkHttp 异步 dispatcher 内完成，不阻塞调用方；只限制网络在途调用/线程，不降低房间/协程并行。这是网络侧背压：突发超过上限时请求排队、延迟上升。
- `removeClient(key)` 只释放该 key 的租约。只要仍有任一 key 租用，transport 保持存活，evict 房间 A 绝不会关闭房间 B 的 client/Dispatcher/Pool；只有最后一个租约才关闭一次，之后新 key 获得新 transport。`ClientManager.close()` 清空全部租约/cookie，并把每个存活 transport 关闭一次。付费 `newSingleShotClient` 保持独立、不缓存不共享。有兄弟租约时强制 evict 不会对共享池 `evictAll()`；坏连接由 OkHttp 在请求失败时丢弃。

**共享 transport 基准**（`docker/network-benchmark.sh`，仅环回 HTTP、无 TLS/凭据；基准 JVM 参数 `Xms64m/Xmx1024m/SerialGC/ActiveCPU2/pool8/NMT` 仅为与 t37 对比，不是产品默认）。每个逻辑 driver key 先顺序热身，然后**所有逻辑客户端并发**发 200ms 延迟请求；随后 evict 一半 key 并再次请求剩余客户端。所有轮次 warm/burst/evict 后均 100% 成功。

| 模式 / 逻辑客户端 | t37 每 key 独立 client 基线（RSS、线程、TCP） | t35 共享 transport（峰值 RSS、线程、TCP） |
|---|---|---|
| Direct，32 clients | 128.56MiB、46、32 | 130.38MiB、57、16（小规模噪声；并发突发保留更多活跃线程） |
| Direct，300 clients | 171.56MiB、315、300 | 169.05MiB、285、16 |
| Direct，1000 clients | 295.81MiB、1015、1000 | **190.63MiB**、299、16 |
| Proxied XHLive，32 房 / 64 clients | 143.34MiB、78、64 | **135.31MiB**、85、20 |
| Proxied XHLive，300 房 / 600 clients | 228.08MiB、615、300 | **211.36MiB**、539、20 |
| Proxied XHLive，1000 房 / 2000 clients | 448.08MiB、2015、2000 | **250.75MiB**、555、20 |
| Impersonated Chat，32 房 / 64 clients | 148.17MiB、78、64 | 147.89MiB、86、20 |
| Impersonated Chat，300 房 / 600 clients | 291.86MiB、615、300 | **221.36MiB**、540、20 |
| Impersonated Chat，1000 房 / 2000 clients | 662.41MiB、2016、2000 | **261.89MiB**、561、20 |

1000 房最终运行只保留 1–2 个存活 transport、约16–20 条 TCP/FD 总25–29，而非每 key 一个 client/线程/池化 socket；RSS 下降约 direct 35%、proxied 44%、最坏 impersonated 路径61%，线程由约1000/2015/2016降至299/555/561。表中线程在并发突发期间采样：每个饱和 transport 的 OkHttp executor 最多256个在途线程，会保留到其约60s空闲回收期。32 房全并发时因为总共仅64请求同时在途，线程/RSS收益很小甚至有测量噪声；结构性收益在数百/数千逻辑客户端以及有界空闲连接池。以上为环回明文 HTTP 数据；真实 TLS/impersonator native 缓冲、CDN 延迟/失败与 Linux cgroup 计费仍需目标机器复测。网络逻辑客户端规模只实测到1000房；完整 RecorderRuntime 实测到128活跃房。

### 可复现本机内存基准

`docker/memory-benchmark.sh` 构建 jar，编译 `src/test/kotlin/github/rikacelery/v3/benchmark/MemoryLoadHarness.kt` 的进程内合成 harness，仅通过环回端口启动，每秒采样 RSS，并把 `heap_info`、`jstat`、线程转储、类直方图、各房间 `/status`、`/metrics` 与汇总保存在 `/tmp/xhrec-memory-benchmark/results/`。不使用真实平台、外网 socket 或凭据。

```shell
docker/memory-benchmark.sh --name idle --rooms 0 --seconds 12
docker/memory-benchmark.sh --name one-room --rooms 1 --segment-bytes 524288 --seconds 12
docker/memory-benchmark.sh --name typical32
docker/memory-benchmark.sh --name high128 --rooms 128 --segment-bytes 1048576 --seconds 40
docker/memory-benchmark.sh --name high128-long --rooms 128 --segment-bytes 1048576 --seconds 60
docker/memory-benchmark.sh --name baseline-g1 --java-opts ""   # 使用 JVM 原始默认值对照
```

`GC.class_histogram` 在时间线采样后执行并会触发 Full GC，因此直方图后的 RSS 单独报告，绝不当成稳态峰值。证据同时记录优化前后堆 used/committed 与 GC 次数；直方图中 `[B` 总量与 `MseStore$RoomState`/`SegmentEntry` 数量可证明预览保留修复生效。

`docker/network-benchmark.sh` 构建 test classes/shadowJar，并启动仅环回的 `docker/network-benchmark-server.py`。每个 mode/房间数起独立 JVM，用50ms `ps` 采样峰值 RSS，记录 heap/non-heap、线程数、通过 `lsof` 统计 open FD/TCP、GC 次数/耗时、NMT 摘要、存活 transport/租约及 warm/burst/evict 后成功数：

```shell
docker/network-benchmark.sh --modes direct,proxied,impersonated --rooms 32,300,1000 --delay 0.2
# 原始结果：/tmp/xhrec-network-benchmark/results/<mode>-<rooms>.txt
```

同一配置目录/账号只能运行**一个** XhRec 容器，不要用同一账号或共享配置扩缩容/复制容器。2.x 不自动导入任何 1.x 文件。ManyVids proxy 不是该 Compose 文件中的服务：请用 `docker compose -f tools/manyvids-proxy/docker-compose.yml up -d --build` 单独部署（有自己的 token、网络、镜像与卷）；两个容器共享 Docker network 时，在 XhRec Compose 环境中取消 `XHREC_MANYVIDS_PROXY_URL` / `XHREC_MANYVIDS_PROXY_TOKEN` 的注释，详见 [ManyVids RTC 适配器](#manyvids-rtc-适配器)。

不用 Compose 时，在仓库根目录直接构建并运行：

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

## 配置

### 文件总览

| 文件 | 用途 |
|---|---|
| `rooms.json`（或 `-f` 指定） | 版本化房间目录：房间、设置、armed 状态、日志等级、脱敏开关、host 覆盖 |
| `payments.json` | XHamsterLive 支付账本 + 滚动 24h 预算；需要时创建在 `rooms.json` 同目录 |
| `xhamsterlive.json` | XHamsterLive hosts/密钥与 `accounts[]`；`XHREC_XHLIVE_CONFIG` 覆盖路径 |
| `chaturbate.json` | Chaturbate hosts 与 `accounts[]`；`XHREC_CB_CONFIG` 覆盖路径 |
| `manyvids.json` | ManyVids hosts、代理 URL/token 与 HTTP 设置；`XHREC_MANYVIDS_CONFIG` 覆盖路径 |
| `postprocessor.json` | 有序后处理流水线（`-post` 指定其他路径） |

除 `payments.json` 外都是按路径读取的普通文件，启动时读取。`rooms.json` 与 `payments.json` 由应用原子写入；**运行期间不要手工编辑**。平台配置文件可缺省，缺失时使用该平台默认值。

### rooms.json — RoomCatalog v2

顶层字段：

| 字段 | 含义 |
|---|---|
| `version` | 必须为 `2` |
| `nextId` | 下一个房间 id；必须大于所有现有房间 id |
| `rooms` | 房间对象数组；id 与 `(platform, nativeId)` 必须唯一 |
| `mask` | 可选布尔：日志脱敏开关（WebUI 修改时写入） |
| `logLevel` | 可选字符串：持久化的 root 日志等级（`TRACE`…`OFF`） |
| `hosts` | 可选 `platform -> 适配器 hosts JSON` 映射；由 `/config/hosts` 的运行时覆盖写入 |

房间包含 `id`、`channel`（`key.platform`、`key.nativeId`、`displayName`）、`settings`、`armed`。示例：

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

`RoomSettings` 字段：

| 字段 | 默认值 | 说明 |
|---|---|---|
| `quality` | `"highest"` | 传给适配器的画质偏好（`highest`、`160p`、`240p`、`360p`、`480p`、`540p`、`720p`、`720p60`、`960p`、`1080p`、`1080p60`、`2560p60`）。优先精确匹配平台档位，否则选择最接近的平台档位。 |
| `timeLimit` | `0` | 毫秒；`0` = 不限。`/limit` 接收秒并转换为毫秒存储 |
| `sizeLimitBytes` | `0` | 字节；`0` = 不限。`/add` 与 `/sizelimit` 接受 `500M` 等字符串 |
| `requirements.allowedCuts` | `["COMPLETE_UNIT"]` | HLS/XHamsterLive/Chaturbate 使用 `COMPLETE_UNIT`；ManyVids 等连续源需要 `["RECONNECT"]` |
| `requirements.allowedOutputs` | `["INDEPENDENT"]` | ManyVids RTC 需要 `RAW_ARCHIVE`（其他 HLS 录制用 `INDEPENDENT`） |
| `requirements.requireResume` | `false` | 要求已验证位置的精确续录 |
| `accounts` | `[]` | 选中的账号 `{ "platform", "id" }`；id 必须存在于平台 JSON 的 `accounts[]`。为空时继承平台默认账号，没有默认账号时不做账号相关/付费动作。可在 WebUI 房间设置的账号勾选框，或 `GET /accounts?id=<id>&accounts=<逗号分隔的 id>` 更新 |
| `accessPolicy` | `{}` | 适配器专用 JSON；未知 key 或错误类型在添加/修改房间时被拒绝 |
| `sourceOptions` | `{}` | 适配器专用源选项；只有 XHamsterLive 接受 `pkey`（非空字符串） |

修改房间设置的规范入口是 `POST /api/v2/settings?id=<id>`（或 `/settings`），请求体是完整的 `RoomSettings` JSON；`/add`、`/filter`、`/quality`、`/limit`、`/sizelimit`、`/ratecap`、`/accounts` 与 WebUI 是便捷入口。2.x 不读取 `list.conf` 行语法。

#### 各平台 accessPolicy

| 平台 | 允许的 `accessPolicy` 键（默认值） |
|---|---|
| `xhamsterlive` | `recordPublic`（`true`）、`recordFreeSpy`（`true`）、`autoPayTicket`（`false`）、`autoPayGroup`（`false`）、`autoPaySpy`（`false`）、`maxTicketRate`（`0`）、`maxGroupRate`（`0`）。布尔必须是 JSON boolean；两个上限必须是非负 JSON 整数且在 Long 范围内 |
| `chaturbate` | `recordPublic`（`true`）、`recordPrivate`（`false`）、`recordGroup`（`false`） |
| `manyvids` | `recordPublic`（`true`） |

付费开关、报价、上限与预算见 [XHamsterLive 付费节目](#xhamsterlive-付费节目)。没有 `maxSpyRate`，也没有按账号的周期预算。

### xhamsterlive.json

```json
{
  "streamAuthKey": "可选，覆盖内置 stream key",
  "decryptKeys": { "optionalKeyId": "optionalBase64Key" },
  "accounts": [
    {
      "id": "main",
      "userId": 123456,
      "username": "viewer",
      "cookie": "替换为该账号的 cookie",
      "coins": 0,
      "default": true
    }
  ]
}
```

- 顶层 host 覆盖：`platformHosts`、`webSocketHosts`、`hlsMasterHost`、`hlsHosts`、`webHost`、`previewHost`、`thumbHost`；可选，默认值在 `XHamsterLiveHosts`。
- `streamAuthKey`、`decryptKeys` 覆盖内置推流/解密密钥，请按敏感信息保管。
- `accounts[].id` 是 `RoomSettings.accounts` 引用的 id；`userId`、`username`、`cookie` 属于该账号。`cookie` 是凭据，不要提交或写进日志。`accounts[].default: true` 表示该账号用于房间未显式选择账号时的默认回退；可标记多个默认账号。若一个都没标记且只配置了一个账号，该唯一账号自动作为默认；多个未标记账号不会自动选中。
- `coins` 只是**展示快照**（供 `/users` 使用），**付款判断从不使用它**。运行时会用各账号 cookie 从 `initial.client.user.tokens` 刷新它：启动后立即一次、之后每 5 分钟一次，并在 `/users` 请求时按需刷新（每账号短缓存）。回写只原子更新此文件的 `accounts[].coins`，保留其它字段、cookie 与 POSIX 权限；付款判断仍独立实时读取 token 余额。
- 路径：默认 `xhamsterlive.json`，或 `XHREC_XHLIVE_CONFIG=/path/to/xhamsterlive.json`。文件缺失表示无账号并使用内置 hosts/密钥。
- WebUI/API 的 host 覆盖（`POST /config/hosts?platform=xhamsterlive`）持久化在 `rooms.json.hosts`，不写回此文件，并立即生效。

### chaturbate.json

```json
{
  "accounts": [
    { "id": "cb-main", "username": "viewer", "cookie": "替换为该账号的 cookie", "default": true }
  ],
  "bulkUpdate": true,
  "bulkCacheTtlMs": 20000,
  "rateLimitCooldownMs": 180000
}
```

可选顶层字段：`platformHosts`（默认 `["chaturbate.com","en.chaturbate.com"]`）、`thumbHost`、`accounts[]`（`id`、`username`、`cookie`、可选 `default`）、`bulkUpdate`、`bulkCacheTtlMs`、`rateLimitCooldownMs`、`affiliateWm`。路径：`chaturbate.json` 或 `XHREC_CB_CONFIG`。Chaturbate 的 `accessPolicy` 只有上述三个布尔键；私人/团体录制需要配置账号。`accounts[].default: true` 用于房间未显式选择账号时的默认回退；唯一配置账号自动作为默认。2.x 中 Chaturbate **没有**自动付费购买。

### manyvids.json

```json
{
  "platformHosts": ["www.manyvids.com"],
  "proxyBaseUrl": "http://manyvids-proxy:8091",
  "apiToken": "与 daemon 相同的 token",
  "connectTimeoutSeconds": 5,
  "requestTimeoutSeconds": 30,
  "cacheTtlMs": 10000,
  "streamBufferBytes": 65536
}
```

路径：`manyvids.json` 或 `XHREC_MANYVIDS_CONFIG`。`proxyBaseUrl` 可用 `XHREC_MANYVIDS_PROXY_URL` 覆盖（默认 `http://127.0.0.1:8091`）；`apiToken` 可用 `XHREC_MANYVIDS_PROXY_TOKEN` 覆盖。超时范围：`connectTimeoutSeconds` 1–120、`requestTimeoutSeconds` 1–300、`cacheTtlMs >= 0`、`streamBufferBytes` 1024–4194304。daemon 不随 XhRec 打包，见 [ManyVids RTC 适配器](#manyvids-rtc-适配器)。

### payments.json

`payments.json` 位于 `rooms.json` 同目录（`configPath` 的 sibling），由支付账本独占，包含 `version`、`dailyTokenCap`、`charges[]`、`operations[]`、`accountBalances` 与每频道场次状态 `episodes`。它是本地保守账本，**不是平台账单**。每次预留、发送前、状态变化、每分钟计费和人工处置都通过临时文件 + 原子 rename 同步落盘。安全规则、恢复与备份见 [XHamsterLive 付费节目](#xhamsterlive-付费节目)。

## XHamsterLive 付费节目

2.x 中只有 XHamsterLive 支持自动付费动作。自动付费动作（`autoPayTicket`、`autoPayGroup`、`autoPaySpy`）**默认关闭**，开启后可能花费真实代币；`recordPublic` 与 `recordFreeSpy` 按开关表默认为 `true`。真实账号与付款只能由用户明确操作；自动化测试全部走 mock，禁止调用真实平台或真实付费端点。

### 节目类型、开关与报价

平台把一次性票务群秀和按分钟群秀都报告为 `groupShow`。只有 cam payload 的 `cam.show.details.groupShow.type` 能区分 `ticket` 与 `perMinute`；缺失或未知类型按 **ticket** 行为处理，绝不当作免费。kind 在运行期读取，不写入房间设置。

私有秀状态 `p2p`、`p2pVoice` 在 WebUI 中显示为正在直播的私密状态，排期历史也记为开放的 P2P 时段。这两种状态不允许 spy 录制，按设计不录制：访问规划直接以 `p2p_show_unsupported` 等待，不请求平台、不使用账号、也不发起付费动作。节目回到 public/private HLS 后会自动恢复正常。

| 开关 | 默认 | 允许的动作 |
|---|---|---|
| `recordPublic` | `true` | 公开节目 |
| `recordFreeSpy` | `true` | 所选账号有免费 spy 权益的私密节目；也允许在 `autoPaySpy` 关闭时复用已有私密 token 而不付费 |
| `autoPayTicket` | `false` | 一次性票务群秀（`type=ticket` 或 type 缺失/未知） |
| `autoPayGroup` | `false` | 仅按分钟群秀（`type=perMinute`）；旧 `autopay` 不会自动开启它 |
| `autoPaySpy` | `false` | 付费私密节目（按分钟计费）；即使 `recordFreeSpy=false` 也允许使用已有/免费私密权益 |

`autoPayGroup` 与 Chaturbate 的 `recordGroup` 是两回事。在 legacy `/filter` 上，XHamsterLive 的按分钟群秀开关是 **`autogroup`**；`kind=group` 永远只表示 Chaturbate 的 `recordGroup`。

| 动作 | 费用字段（回退） | 计费方式 |
|---|---|---|
| 票务群秀 | `user.user.ticketRate` → `cam.show.details.rates.ticketRate` | 每场一次性 |
| 按分钟群秀 | `user.user.groupRate` → `cam.show.details.rates.groupRate` | 每分钟：加入时收首分钟，之后每录制一分钟收一分钟 |
| 付费私密 | `user.user.spyRate` | 每分钟：加入/已有付费 token 时收首分钟，之后每录制一分钟收一分钟 |

价格必须是正整数（数字形式的整数 JSON 字符串也可严格解析）；缺失、0、负数、小数或不可解析都表示**不付款**——房间以 `price_unavailable` 等待，不当免费。群秀 type 缺失/未知时按 `autoPayTicket` 与 `maxTicketRate` 处理，绝不变成按分钟购买。

房间级上限（`maxTicketRate`、`maxGroupRate`，非负 Long，`0` = 不限）：

- 价格超过对应上限时绝不购买/加入。房间进入 **Armed**，原因包含价格与上限（`rate_above_cap`），只在设置、场次/观察或激活状态变化时重新评估——**没有定时重试**。通过 `/ratecap` 或 `/settings` 提高上限后，下次评估即可购买/加入。
- 录制中把 `maxGroupRate` 降到当前每分钟价格以下，会**立即停止该按分钟群秀**（否则平台继续计费）。
- 已购买的一次性票不会因调低 `maxTicketRate` 或预算耗尽而中止，会继续录完；但关闭 `autoPayTicket` 会停止该房间。
- 关闭 `autoPayGroup` 会停止正在录制的按分钟群秀，即使 `autoPayTicket` 仍开着；关闭 `autoPaySpy` 会停止按付费计量的私密录制；免费/未计量的已有 token 复用不受影响。
- **没有** `maxSpyRate`；私密节目只受实时余额、全局预算与 `autoPaySpy` 约束。

### 账号、免费权益与已有 token

- 只有同时位于 `RoomSettings.accounts` 与 `xhamsterlive.json` 的账号才可用；账号池为空时不发起账号/付费动作。可用账号按 `xhamsterlive.json` 的 `accounts[]` JSON 数组顺序处理（过滤出 `RoomSettings.accounts` 中选中的 id）；`RoomSettings.accounts` 是 Set，不定义顺序；也不按 id 排序。该配置数组顺序中第一个通过相应检查的账号会被采用；若它不可用或不合格（例如 `available` 不足），仍会继续尝试后面的合格账号。
- 已有授权优先：用每个可用账号的 cookie 读 cam payload；任一账号已有 model token 就复用，不发起新购买。
- 有免费 spy 权益的私密节目免费观看且**不计量**；只开 `autoPaySpy`、即使 `recordFreeSpy=false`，仍允许已有 token、免费权益与免费加入（`autoPaySpy` 是私密录制总许可）。
- 没有 token 时先尝试免费候选，再考虑付费。免费加入每个 episode/account 只发送**一次**。若加入返回 2xx 但 token 未到，`joinFree` 返回 `Waiting("free_token_waiting")`（本次尝试以 `free_token_waiting` 停在 Armed）；之后的慢复查中 `plan` 看到待处理免费尝试，返回 `Wait("free_join_pending", retry=true)`，只重读 cam payload，绝不重复 PUT。若免费尝试仍未结案（`IN_FLIGHT`、已受理待 token、未知），**即使免费资格消失，同一 episode 也绝不自动转付费**；只有 closed denied 后资格消失，或可观察新场边界，才可重新规划付费（仍需 `autoPaySpy`、预算、available、上限）。
- 已有 token 且无免费权益、`autoPaySpy` 开启时，付费私密按保守规则计量（即使 token 来自站外已有购买）；必须有正 `spyRate` 与预算，否则拒绝录制而不是免费录制付费内容。`autoPaySpy` 关闭、`recordFreeSpy` 开启时，已有 token 免费复用且不计量。
- 每次选择付款账号都会用该账号 cookie 读取**实时**余额 `initial.client.user.tokens`；`available = 实时 tokens − Σ unsettledAmount`（见下文），只有 `available >= price` 才可付款。`xhamsterlive.json` 的 `coins` 绝不用于此判断。付款账号按 `xhamsterlive.json` 的 `accounts[]` 顺序选择：该顺序中第一个 `available >= price` 且满足其他检查的账号即为付款账号；第一个余额不足的账号不会阻止后面的合格账号。
- 免费或付费 spy 会话正在录制期间，录制器会发送心跳保持会话：`PUT api/front/show/models/{modelId}/viewers/{userId}/show`。私密录制刚变为活跃时在数秒内发送第一次，之后约每 10 秒一次（与网页客户端一致）；请求使用该私密 grant 对应账号的 cookie 与 CSRF。私密录制结束、被撤销或切换到其它节目后停止发送。心跳属于保活而非购买，不受一次性付费请求保护约束。

### 一次付费尝试会发生什么

1. Planner 只读；需要购买时给出包含 action、episode、account、price、unit、settings/observation 版本的 Quote。购买前会检查当前 episode 的同场禁购历史、策略、上限、预算与 available。
2. 在账号锁内先用新余额核销历史 unsettled，再预留金额（outstanding claim 与账号 `unsettledAmount`），**先落盘 pending 再发送**。
3. 付费平台调用**只发送一次**：`POST api/front/show/models/{modelId}/groupShows/{userId}` 或 `PUT api/front/show/models/{modelId}/viewers/{userId}/spy?source=proposePrivate`，使用付款账号的 cookie 以及用该账号取得的 CSRF。付费传输禁用通用重试、跨 host failover 与重定向重放；2xx 后绝不重发。
4. 2xx 后只轮询 cam payload 获取 token。token 缺失/迟到保持 `waiting`/`obtained`；`waiting` 与 `obtained` 把预留金额转为已记 charge（按分钟动作记首分钟，`TICKET` 记整笔一次性金额；`claimAmount=0`，已有 charge 不重复）并保留 `unsettledAmount`；只有 `unknown` 才同时保留 outstanding claim 与 unsettled。**绝不因 token 未到再次发送付费请求**。按分钟节目计入首分钟；实际录制期间每分钟继续计费。
5. 明确 4xx 拒绝（401/403 凭据、408/429 暂时未受理除外）释放本次 claim/unsettled，记录 `denied`，允许用下一个合格账号重新规划，或同账号同 episode/action 至多 1 次有界慢重试。401/403 是凭据失败，不重试同账号；408/429 释放后可慢重试。
6. 请求可能已经发出后的超时、断线、5xx、异常或取消记为 `unknown`：claim 与 unsettled 保留，只允许只读 check，绝不重发付费请求。可证明发生在发送前的失败才释放预留。

### 同场禁购、重启与新场边界

- 每个 operation 绑定持久的 `durableLocalEpisodeRef`。在**当前开放/未确认结束的 episode** 内，只要该频道+action 已存在任何已预留/已发送/已获授权记录——状态 `pending`、`unknown`、`waiting`、`obtained`、`needs_review`、`cleared` 或 `written_off`——**同一 episode/action 一律不得再次 purchase**。即使 clear/write-off/reconcile 之后、设置变更或重新激活、重启后该 episode 仍开放/未确认，也不得购买。只有明确 4xx 的 `denied` 记录例外（按正常 4xx 规则重规划）。
- cleared/written-off 或其他旧义务收到迟到 token 时，挂回旧义务复用：不再 purchase，也不重复收首分钟；按分钟 meter 沿用旧记录。
- 同场禁购只由**可观察的新场边界**解除：offline/ended 后再 live，或 accessKind / paid show kind 变化。进程重启、occurrence 重置、clear、write-off、reconcile、token 到达、手动重新激活都**不是**新场。
- 重启时只对**当前开放/未确认结束的 episode** 判定阻塞，依据持久化的每频道场次代次与最后可信观察。已经观察到 offline/ended 的旧 episode 记录保留审计，旧 charge 仍计入 24h spent 窗口，但**不阻塞新 episode**；旧 unsettled 仍会减少账号 available 直到真实余额下降核销或受控 reconcile——这是账号余额占用，不是同场禁购。
- 若无法确认上一场已结束（例如重启后仍同 accessKind 的 LIVE、无 token、无 offline/ended 证据），则属于未确认的开放 episode：禁止购买，只读 check/等待或 `needs_review`；已有 token/免费权益仍可复用。开始新 episode 会使用新的 episode ref、新业务键与新 operation，绝不复用旧场首分钟或旧义务。
- 重启时未完成的 `pending` 保守恢复：从未标记发送的变为 `denied`/`payment_not_sent` 并释放 claim 与 unsettled；已标记发送的变为 `unknown`/`recovered_pending_after_send` 并保留 claim 与 unsettled，不自动重发。

### 全局 24h 预算

- `dailyTokenCap` 是**全局滚动 24h** 代币预算，覆盖所有付费节目、房间、账号与动作（`ticket`、`group`、`private`），`0` = 不限。它不是账号级/房间级周期预算；账号余额占用另行计算。
- 预算检查与预留在同一账本锁内原子完成。预算对照滚动 24h 的 charges **加未结清 claim** 计算；`spent24h` 是窗口内已记录 charges 合计，`kinds` 分为 `ticket`、`group`、`private`。
- 票务只收一次。按分钟群秀与付费私密在加入或采用已有付费 token 时收首分钟，之后实际录制期间每个 `spendMeterInterval`（默认 1 分钟）收一分钟。每次计费先检查 `cap==0` 或 `rate <= cap − used`；放不下就**不写超限 charge**，立即停录并进入 Armed + `daily_budget_spent`。首分钟放不下则拒绝加入/录制且不产生 charge。
- 已购票不因之后预算耗尽或上限调低而中止。窗口滑出后可重新评估；已收过首分钟的同一场按分钟节目恢复时不再收首分钟。
- 来源优先级：`--dailyTokens` > `XHREC_DAILYTOKENS` > `payments.json` 的 `dailyTokenCap` > `0`。`POST /spend/cap` 运行时修改并持久化；负数或非法值返回 400。`/spend` 与 `/dashboard.spend` 返回 `spent24h`、`cap`、`kinds`，以及 `reserved`（未结清 claim）与 `unsettled`（账号占用）。

### 账号占用（unsettled）与余额安全

每个 operation 初始 `unsettledAmount = amount`；每分钟的 meter charge 会为同一账号追加预期扣费。每次读实时余额先用相对上次观察余额的下降额核销较早的占用（oldest-first；余额上升不释放），然后：

`available(account) = max(0, 实时 tokens − 该账号的 Σ unsettledAmount)`

- `denied` 或证明未发送的尝试释放预算 claim 与账号占用。
- `obtained` 与 `waiting` 在结果到达时**不释放**占用；直到之后实时余额下降证明扣费已反映。`unknown` 保留 claim 与占用。
- 每分钟 meter 的预期扣费追加到占用；停止录制不会自动释放未反映的 meter 占用。
- 可释放/调低 unsettled 占用的只有：之后实时 `tokens` 读数相对下降带来的核销；核实平台余额后的受控 `POST /payments/reconcile` API；允许状态下的 `clear`（未发送的 `pending` 释放其占用；`unknown`/`needs_review` 释放占用但保留预算 charge）；以及证明未发送/`denied` 的尝试释放自身占用。`write-off` 本身**不**释放占用。成功的只读 `check` 或 token 采纳**不**释放占用：它可能把 operation 置为 `obtained` 并补入/保留首分钟 charge，但 `unsettledAmount` 仍在。解除前，同一账号的第二个房间会以 `insufficient_available` 被拒/等待，绝不发送第二次付费尝试。若平台 `initial.client.user.tokens` 长期不反映扣款，占用可能一直留在账号上；请谨慎使用审计化的 reconcile。

### Operation 状态、clear、write-off 与 reconcile

`payments.json` 的 operation 状态有 `pending`、`waiting`、`obtained`、`denied`、`unknown`、`needs_review`、`cleared`、`written_off`。每个 operation 有本地 `operationId`（也显示在 WebUI 支付面板和 `/api/v2/status` 的 `payment.operationId`）、所属 episode ref、action、账号 id、金额、单位、时间戳与审计字段。`PaymentStateChanged` 事件包含 room/platform/episode/action/account/amount/unit/state/reason/operationId；`PaymentReconciled` 记录对账审计。这些都不包含账号 cookie、CSRF、model token、带签名的 URL 或平台原始响应。

三个审计化人工处置 POST 端点同时挂在 `/payments/...` 与 `/api/v2/payments/...`（form-urlencoded 或 query 参数；`reason` 必填非空白，`operator` 默认 `api`；失败返回 JSON `{"error": ...}`）：

| 端点 | 允许状态与效果 |
|---|---|
| `POST /payments/clear`（`operationId`、`reason`、可选 `operator`） | 仅 `pending` 且 `sentAt == null`（证明未发送）、`unknown`、`needs_review`。`pending` 释放预算 claim 与账号占用；`unknown`/`needs_review` 保留预算 charge、释放账号占用。`waiting`、`obtained`、`written_off`、`denied`、`cleared` 以及已发送的 `pending` → 409；未知 id → 404；非法字段 → 400 |
| `POST /payments/write-off`（`operationId`、`reason`、可选 `operator`） | 仅 `waiting` 或 `obtained`（2xx 已受理但卡住）→ `written_off`。保留预算 charge，账号占用**不自动释放**；若核实余额后需要调整占用，另行 reconcile。其他状态 → 409 |
| `POST /payments/reconcile`（`operationId`、`reason`、可选 `operator`、可选 `remainingUnsettled`） | 仅 `waiting`、`obtained`、`unknown`、`needs_review`、`written_off` 且 `unsettledAmount > 0` 的 operation。把该 operation 的账号占用设为 `remainingUnsettled`（非负 Long，默认 `0`，不得超过当前占用，否则 400）。**不改变预算 charge/spent、不改变义务状态、不解除同场禁购** |

- **clear、write-off、reconcile 绝不解除当前 episode 的同场禁购。** `cleared` 与 `written_off` 仍占该 episode+action 业务键；迟到的 token 只能挂回旧义务复用，不重新购买、不重复首分钟。只有可观察新场边界才解除禁购。WebUI 只对允许状态显示 Clear，要求填原因并确认；Write off 与 Reconcile 需要额外确认（Reconcile 还会询问 `remainingUnsettled`）。
- 对 `unknown`/`needs_review` 执行 clear 时，如果该 operation 尚无 charge，会先补入预算 charges 再标记 cleared，避免预算被悄悄退还。write-off 也保留 charges。Reconcile 是唯一调整占用的操作，只改变本地 `available`——**不是退款**，必须核实平台余额后使用；误用会让本地可用余额虚高并透支。
- `/api/v2/status` 与 `/dashboard` 的 payment 视图包含 `state`、`action`、`amount`、`unit`、`cap`、`spent`、`reasonCode`、`needsReview`、`operationId`、`unsettledAmount`、`clearAllowed`、`writeOffAllowed`、`reconcileAllowed`。常见原因代码：`rate_above_cap`、`payment_disabled`、`price_unavailable`、`insufficient_balance`、`insufficient_available`、`daily_budget_spent`、`free_join_pending`、`free_token_waiting`、`paid_token_waiting`、`payment_unknown`、`payment_denied`、`same_episode_purchase_blocked`、`needs_review`。
- `/diagnose`（不带 `actor`）包含 payments 摘要：`healthy`、`spent24h`、`cap`、`reserved`、`unsettled`、`operations`、`needsReview`。

### payments.json 恢复与备份

- 把 `payments.json` 与 `rooms.json` 一起放在持久的配置目录并备份。它是未结义务与已花费金额的唯一记录；删除它会丢失本地认知并可能导致重复购买，平台没有完整的交易历史可供重建。
- 若文件损坏、不可解析、版本不支持或含负数，账本**fail-closed**：`healthy=false`，禁止新的付费动作并报告 `needs_review`；不会静默清零花费或继续扣费。公开节目与已确认的免费访问仍可录制。不要手工编辑该文件；恢复已知良好备份或使用上述审计端点。
- **只运行一个进程**：不要用同一账号运行两个 XhRec 实例，也不要在实例间共享配置目录。2.x 不做跨进程/跨实例去重；单实例内所有房间、账号与预算统一管理。
- 本地账本是保守的策略护栏，不是平台账单，也不保证远端恰好扣款一次。平台不提供付费调用的幂等键；录制器按上述规则防止本地重复发送，结果未知时必须人工核对。
- unsettled 占用、旧 charges 与旧 operations 都跨重启保留。已观察 offline/ended 的旧 episode 不阻塞新 episode，但旧 charges 在移出 24h 窗口前仍计入 spent，旧 unsettled 仍减少实时 `available`，直到余额下降或受审计 reconcile 核销。

### 示例：启用受保护的付费节目

1. 在 `xhamsterlive.json` 添加账号（`id: "main"`、实时 cookie），并在房间的 `accounts` 中选中它。
2. 选择开关，例如通过 `/api/v2/add` 或 `/settings`：`autoPayTicket=true`、`autoPayGroup=true`、`autoPaySpy=false`、`maxTicketRate=80`、`maxGroupRate=20`。
3. 设置全局预算：`--dailyTokens 500`、`XHREC_DAILYTOKENS=500`，或 `curl -k -X POST -d 'cap=500' https://localhost:8090/spend/cap`。
4. 查看花费与支付状态：

```shell
curl -sk https://localhost:8090/spend
curl -sk https://localhost:8090/dashboard | jq '{spend, payment: [.sessions[] | select(.payment != null) | {roomId, state, error, payment}]}'
```

不要用真实账号或真实付费端点做自动化测试。本仓库自动化测试只使用 mock 平台响应与临时账本。

## DRM 与加密 HLS

HLS 录制**不**实现 DRM、CDM、许可证获取、AES 解密或取密钥。适配器会拒绝受保护或不支持的内容，并作为永久 driver 错误上报，避免调度器对受保护房间无限重试：

- 播放列表按 KEYFORMAT 分组跟踪 key；只要受保护内容实际被某个 key 覆盖，即使后面出现 `METHOD=NONE` 或明文分段仍会拒绝。DRM 优先于 AES-128；未知且非 `NONE` 的 METHOD fail-closed；受保护的 `EXT-X-SESSION-KEY` 声明会被拒绝；未覆盖任何分段/MAP 的尾部受保护 key 暂时忽略，直到它覆盖分片或 `EXT-X-MAP`。
- AES-128 与 DRM 分开报告，同样不支持。被拒绝的播放列表/窗口不会产生新的媒体请求或文件；此前已封口的有效文件保留。
- fMP4 会检查 init 分段的 `encv`/`enca` 受保护 sample entry。只检查已通过正常 Downloader 取回的字节，因此 init 的传输失败保持正常重试/过期语义，只有确认加密才拒绝；被拒批次不会写入任何 init 或媒体字节。
- 仅适用于 XHamsterLive 与 Chaturbate 的 HLS 路径。ManyVids 是独立的 RTC 连续源路径（`completeUnits=false`、`RAW_ARCHIVE`），不使用 playlist/key 或 init box 检测，不受 `HlsEncryptionGuard` 约束。

## ManyVids RTC 适配器

ManyVids 使用独立部署的 **manyvids-proxy** daemon（Go + Agora Server SDK + ffmpeg）。XhRec 不启动、不打包，也不把它作为自身镜像的 sidecar；XhRec 只持有 daemon 的 base URL 和可选 Bearer token。daemon 的构建、CLI、Docker 镜像与限制见 [`tools/manyvids-proxy/README.md`](tools/manyvids-proxy/README.md)。

- 独立构建/运行 daemon（主机或独立容器），设置长随机 `MANYVIDS_PROXY_TOKEN` 并使用私有网络监听。daemon 默认监听 `0.0.0.0:8091`，token 为空时允许所有 `/v1/*`；务必设置 token，且不要把 8091 暴露到公网。提供的 proxy compose 强制要求 token，并把宿主机监听绑定在 `127.0.0.1:8091` 供本机使用。
- 在 XhRec 侧通过 `manyvids.json` 配置 `proxyBaseUrl`、`apiToken`、超时；也可用 `XHREC_MANYVIDS_PROXY_URL` / `XHREC_MANYVIDS_PROXY_TOKEN`。两个容器分离部署时，把它们放入同一 Docker network，并使用 `http://manyvids-proxy:8091`；另一个容器内不能使用宿主机的 `127.0.0.1` 绑定。
- ManyVids 房间是连续源：设置 `requirements.allowedCuts=["RECONNECT"]`、`requirements.allowedOutputs=["RAW_ARCHIVE"]`（例如 `POST /api/v2/settings`），否则默认 HLS 要求会拒绝该源。只支持公开访客房间，私有/付费房不会进入代理。daemon 输出 MPEG-TS（H.264 + AAC），Writer 原样写成 `.ts`。
- 独立 compose：导出 `MANYVIDS_PROXY_TOKEN` 后执行 `docker compose -f tools/manyvids-proxy/docker-compose.yml up -d --build`。主 `docker/docker-compose.yml` 不包含 proxy 服务；在与 XhRec 加入同一网络时取消其中 `XHREC_MANYVIDS_PROXY_URL` / `XHREC_MANYVIDS_PROXY_TOKEN` 的注释。
- 不要把 `/v1/stream` 暴露到公网；即使在内网也要设置 Bearer token。

## WebUI 与浏览器扩展

### 控制台

`https://localhost:8090` 提供内置 WebUI：管理房间、查看直播状态、录制会话与支付状态、控制录制/限额、导入收藏、查看指标、切换日志脱敏。房间列表支持按平台、直播状态（`roomStatus`）、录制状态（`sessionStatus`）、是否监听（`listening`）组合筛选，带清除筛选与显示计数，选择保存在浏览器 `localStorage`。控制台来自内置 `vue.html`，没有独立前端构建。

XHamsterLive 房间的设置对话框显示五个录制开关：**Public shows**、**Free spy**、**Paid ticket**、**Paid autogroup**（按分钟群秀）、**Paid private**，以及 `Max ticket rate`、`Max group minute rate`，有支付 operation 时还显示支付状态面板。工具栏的硬币按钮打开全局 24h 预算对话框（`spend24h`、`cap`、按 kind 分项），通过 `POST /spend/cap` 保存。Chaturbate 房间保留 **Public shows**、**Private shows**、**Group shows**（`recordPrivate`/`recordGroup`）；ManyVids 只有 **Public shows**。

支付面板显示 state、reason、operationId 与 unsettled amount。**Clear unresolved payment** 只在允许状态（未发送的 `pending`、`unknown`、`needs_review`）出现；**Write off accepted payment** 只对已受理卡住的 `waiting`/`obtained` 出现；**Reconcile unsettled amount** 在存在可调整占用时出现（需先核实平台余额）。三者都要求填写原因；write-off 与 reconcile 还需额外确认。**这些按钮都不会解除当前 episode 的同场禁购**——只能等待可观察的新场，或复用旧义务到达的 token。

### 导入收藏

工具栏心形按钮从已配置账号导入收藏：

1. 选择平台（`xhamsterlive` 或 `chaturbate`；账号下拉来自该平台 JSON 配置中的 `accounts[]`，不再有 `users.txt`）；
2. **Fetch Favorites** 把收藏模型解析为房间名；已在 `rooms.json` 中的会标为 `existing`；
3. 勾选需要的模型并 **Import Selected**。

导入的房间**不会自动启用**：它们以 `armed=false` 写入 `rooms.json`，需要在房间列表中手动激活。API 等价入口见[工具、历史与预览](#工具历史与预览)。

### 用户脚本

[安装](https://greasyfork.org/zh-CN/scripts/582444-xhrec-control-panel)
![user script](image-1.png)

## API 参考

除非另有说明，端点返回 JSON。查询参数放在 URL 中；支付管理端点接受 `application/x-www-form-urlencoded`，同时也可从 query 读取参数。

**鉴权**：当 `XHREC_API_TOKEN` 非空时，除 `GET /` 与 `GET /favicon.ico` 外所有请求必须携带 `Authorization: Bearer <token>` 或 `?token=<token>`，否则返回 `401`。`apiToken` 不读取 `xhrec.json`、`rooms.json` 或平台配置，只来自该环境变量。

**Root 与 `/api/v2`**：房间控制与支付路由同时挂在根路径（legacy 别名）和 `/api/v2`（新客户端规范入口）下；工具、历史、诊断、dashboard 是根路由。两种房间控制入口的差异见下。

### 房间管理

`/add` 与 `/api/v2/add` 都接受：

`name`、`platform`（`/api/v2/add` 必填；legacy `/add` 缺省 `xhamsterlive`）、`quality`（默认 `highest`）、`active`（`true|false`，默认 `false`）、`limit`（秒，`0` = 不限）、`size`（字节或 `500M`/`2G` 等字符串）、`pkey`、`autopayTicket`（布尔）、`autoPaySpy`（布尔）、`autoPayGroup`（布尔）、`maxTicketRate` 与 `maxGroupRate`（非负整数，`0` = 不限）。`/api/v2/add` 返回数字房间 id；legacy `/add` 在省略 `platform` 时返回 `Room added: <name>`，否则返回 id。非法 flag/数字返回 400。

| 端点（`/api/v2/` 下同样提供） | 参数 | 说明 |
|---|---|---|
| `/add` | 见上 | 添加房间及设置 |
| `/remove` | `id` | 移除房间并停止轮询/会话 |
| `/activate` | `id` | 启用自动录制（armed） |
| `/deactivate` | `id` | 停用自动录制 |
| `/restart` | `id` | legacy：重启房间；`/api/v2/restart` 刷新房间与观察 |
| `/break` | `id` | legacy：信号切点（`NewInit`）；`/api/v2/break` 是用户停止信号 |
| `/quality` | `id`, `q` | 设置画质偏好（legacy 省略 `q` 默认 `highest`；`/api/v2` 要求 `q`） |
| `/limit` | `id`, `seconds`（legacy）/ `v`（也接受） | 时长限制（秒），`0` = 不限 |
| `/sizelimit` | `id`, `size` 或 `v` | 大小限制，`0` = 不限 |
| `/accounts` | `id`, `accounts` | 替换房间选中的账号 id（逗号分隔；空值清空），按房间平台存为 `{platform,id}` 引用 |
| `/settings` | query `id` + JSON 请求体 | 替换全部 `RoomSettings`（规范完整设置入口） |

`POST /api/v2/settings?id=<id>` 示例（`Content-Type: application/json`）：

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

### 房间开关与价格上限

| 端点（`/api/v2/` 下同样提供） | 参数 | 说明 |
|---|---|---|
| `/filter` | `id`, `kind`, `v=true|false` | 切换一个策略开关。`kind`：`public`（`recordPublic`）、`freespy`（`recordFreeSpy`）、`private`（`recordPrivate`，Chaturbate）、`group`（`recordGroup`，仅 Chaturbate）、`ticket`（`autoPayTicket`）、`paidspy`（`autoPaySpy`）、**`autogroup`**（`autoPayGroup`，XHamsterLive）。`group` 绝不为 XHamsterLive 改写含义 |
| `/ratecap`（GET） | `id`, `kind=ticket|group`, `v`（非负 Long） | 设置 `maxTicketRate`（`kind=ticket`）或 `maxGroupRate`（`kind=group`，每分钟 tokens）。`0` = 不限。成功返回文本 `OK`，非法参数 400 文本 |

### 全局预算与支付管理

以下路由同时存在于根路径和 `/api/v2`（如 `/spend` 与 `/api/v2/spend`）。

| 端点 | 方法 / 参数 | 说明 |
|---|---|---|
| `/spend` | GET | 滚动 24h 账本：`{spent24h, cap, kinds:{ticket,group,private}, reserved, unsettled}` |
| `/spend/cap` | POST `cap`（form 或 query，非负 Long；`0` = 不限） | 设置并持久化 `payments.json` 的 `dailyTokenCap`；返回更新后的 spend JSON。非法/负数 → 400；账本 fail-closed → 409 |
| `/payments/clear` | POST `operationId`、`reason`（非空白）、可选 `operator`（默认 `api`） | 仅清除未发送的 `pending`、`unknown`、`needs_review`；规则见上文。返回 JSON `{cleared, operationId, state:"cleared", clearedAt, clearedBy, reason, budgetChargeRetained}`；错误为 400/404/409 JSON |
| `/payments/write-off` | POST `operationId`、`reason`、可选 `operator` | 仅 `waiting`/`obtained` → `written_off`；保留 charge，账号占用不自动释放。返回 `{writtenOff, operationId, state, writtenOffAt, writtenOffBy, reason, unsettledAmountRetained}` |
| `/payments/reconcile` | POST `operationId`、`reason`、可选 `operator`、可选 `remainingUnsettled` | 核实平台余额后调整允许状态的占用。`remainingUnsettled` 非负 Long，默认 `0`，不得超过当前 `unsettledAmount`。返回 `{reconciled, operationId, state, remainingUnsettled, reconciledAt, operator, reason, unsettledAmount}` |

三者都不解除同场禁购，见[同场禁购、重启与新场边界](#同场禁购重启与新场边界)；cleared/written-off 记录仍占 episode+action 键。

### 状态与监控

| 端点 | 说明 |
|---|---|
| `/` | 内置 WebUI（只有 `GET /` 与 `GET /favicon.ico` 绕过 API token 鉴权） |
| `/api/v2/list` | 原始 `Room[]` 目录 |
| `/api/v2/status` | `RoomSession[]`：`roomId`、`state`、`status`、`quality`、`precision`、`error`、`accessKind`、可选 `payment` |
| `/list` | legacy 数组行（状态、armed/listening、recording、name、id、quality、limit 秒） |
| `/status` | legacy 每房间传输/状态映射：`id`、`name`、`platform`、计数与 running 下载 |
| `/dashboard` | 汇总 `{rooms, sessions, statuses, spend, listv2, metrics}`；`spend` 与 `/spend` 同形 |
| `/platforms` | 已注册平台 id 的排序数组（`chaturbate`、`manyvids`、`xhamsterlive` 取决于模块） |
| `/metrics` | Prometheus 文本指标 |
| `/graceful-stop` | 完成录制/后处理后停止服务（不先 disarm 房间） |
| `/stop-server` | 先 disarm 房间，完成在途工作后退出 |
| `/diagnose` | 诊断索引或组件摘要，见下文 |
| `/debug/stream` | 实时 NDJSON 调试流，见下文 |
| `/log/level` | GET 返回 `{level, levels}`；POST form `level=TRACE|DEBUG|INFO|WARN|ERROR|OFF` 修改并持久化到 `rooms.json` |
| `/mask/status`, `/mask/toggle` | 查看/切换日志脱敏；持久化为 `rooms.json.mask` |
| `/cdn/clear-cooldown` | `platform`（默认 `xhamsterlive`）、`host` 清除该 CDN host 冷却 |
| `/config/hosts` | GET/POST `platform` 及该适配器的 host 表单；持久化到 `rooms.json.hosts` 并即时生效 |
| `/ml/status`, `/ml/train` | 预测模型状态 / 触发重训 |
| `/model/schedule`, `/model/schedule/all`, `/model/schedule/grid` | 开播预测视图（用 `id`/`name` 选房，可选 `platform`） |
| `/preview/latest`, `/preview/sprite`, `/preview/index` | 房间预览图/sprite/索引（`id` 或 `name`，可选 `platform`） |
| `/mse/live` | 正在录制的房间实时 MP4 预览流（`id`） |

`RoomSession.state` 为 `Disabled`、`Armed`、`Preparing`、`Recording`、`Stopping`、`Failed` 之一；`status` 为 `LIVE`、`OFFLINE`、`ENDED`、`UNKNOWN`。`error` 是安全的诊断文本。`payment`（若有）见[Operation 状态、clear、write-off 与 reconcile](#operation-状态clearwrite-off-与-reconcile)。

### 工具、历史与预览

| 端点 | 参数 | 说明 |
|---|---|---|
| `/users` | `platform`（默认 `xhamsterlive`） | 该适配器配置账号的 `id`、`userId`、`username`、`coins`（自动从网站刷新的展示快照，并回写 `xhamsterlive.json`）与 `default` 标记；绝不返回 cookie |
| `/favorites/candidates` | `platform`（默认 `xhamsterlive`）、`users`（逗号分隔 id） | 收藏模型解析为名字；`existing` 标记已在 `rooms.json` 中的房间 |
| `/favorites/import` | POST form `ids`、可选 `platform` | 导入勾选模型为未启用房间 |
| `/ml/*`, `/model/schedule*`, `/preview/*` | 见上 | 预测、开播时刻与预览数据 |

预览采样：后台对已启用且正在公开直播的房间每分钟检查一次，每个 5 分钟槽保存一张平台截图；`/preview/index` 最多保留最近 24 个采样（2 小时）用于 sprite 拖动预览，磁盘上超过 24 小时的文件会清理。样本保留平台原始格式（WebP/PNG/JPEG，WebP 由 Java ImageIO WebP 插件解码；只有 sprite 拼图输出 JPEG）。XHammerLive 房间从 cam API 读取头像（优先 `avatarUrlThumb`，退化到 `previewUrl*`），按需缓存 24 小时并在 `/preview/index` 中返回 `avatar`/`avatarAt`；Chaturbate 离线回退尝试房间图接口 `/ri/<slug>.jpg`（返回可用图片才显示，否则保持占位）。`avatar=1` 让 `/preview/latest` 优先返回原头像/离线图，`avatar=0` 禁止回退、只返回采样或实时截图（WebUI 对直播/录制房间使用此模式），WebUI 开启图片预览时仅离线房间使用 `avatar=1`。

2.x 没有 `list.conf`/`users.txt`/`xhrec.json` 读取器或 API。host 覆盖走 `/config/hosts` 并存 `rooms.json`；日志等级与脱敏也存 `rooms.json`。

### 诊断与调试流

`/diagnose`（不带 `actor`）返回存活组件索引（`components[].name/sections`）、调试 tap 状态（`monitor.watched`、`monitor.dropped`）和 payments 摘要（`payments.healthy`、`spent24h`、`cap`、`reserved`、`unsettled`、`operations`、`needsReview`）。`GET /diagnose?actor=<name>&section=summary` 返回该组件实时摘要（身份、存活、邮箱深度/容量）；未知 actor 返回 404。`WriterComponent` 另外提供 `section=entries`（打开文件与字节数）。这里没有旧版每房间 preconfig/hint 状态机或续录标记诊断字段；请使用 `/api/v2/status`、`RoomSession.error` 与 `RoomSession.payment`。

`/debug/stream?types=request,data,event` 是 NDJSON tap（`types` 为 `request`、`data`、`event` 的子集，默认 `request,data`）：先发 `hello` 行，之后推送事件并周期性发 `heartbeat`；只在客户端连接期间启用，慢客户端丢最旧行而不阻塞录制器。示例：

```shell
curl -skN "https://localhost:8090/debug/stream?types=request" | jq -c 'select(.kind=="request" and .ms > 100)'
curl -skN "https://localhost:8090/debug/stream?types=request,data" | jq -c '.'
```

## 后处理

配置在 `postprocessor.json`（`-post` / `XHREC_POST` 可改路径）。录制文件封口后按顺序执行处理器。文件缺失或没有 `default` 处理器时，回退为单个 `move` 到输出目录。支持的 `type`：

| 类型 | 必填 / 可选字段 | 说明 |
|---|---|---|
| `fix_stamp` | `output` | 修复 MP4 时间戳 |
| `move` | `output`；可选 `date_pattern`（默认 `yyyy-MM-dd-HHmmss`） | 使用模板变量移动/重命名 |
| `slice` | `output`、`duration`（整数秒，数字或数字字符串） | 分段 |
| `shell` | `cmd`（数组）；可选 `noreturn`（默认 `true`）、`remove_input`（默认 `false`）、`date_pattern` | 执行命令；`noreturn: true` 不等待其退出 |

`move` 目标与 `shell` 参数可用的模板变量：`{{ROOM_NAME}}`、`{{ROOM_ID}}`、`{{RECORD_START}}`、`{{RECORD_END}}`、`{{RECORD_DURATION}}`（秒）、`{{RECORD_DURATION_STR}}`、`{{RECORD_QUALITY}}`、`{{INPUT_ABS}}`、`{{INPUT_DIR}}`、`{{INPUT_NAME}}`、`{{INPUT_NAME_NOEXT}}`、`{{TOTAL_FRAMES}}`、`{{TOTAL_FRAMES_GUESS}}`。

### 启动恢复

启动 Writer 之前，XhRec 会扫描 `XHREC_TMP` 根目录中上次运行遗留的录制文件：带时长后缀的已封口文件，以及中断的 `-init` 文件。中断文件若不小于最小输出大小，会以文件最后修改时间作为结束时间进行封口并重命名加上时长后缀。所有候选按开始时间从旧到新，在启动后异步加入正常后处理队列，与刚关闭的新录制走完全相同的处理器流程。

房间 id、开始时间、时长从 v1/v2 录制文件名解析；当前 catalog 中还能找到房间时，会用其名称与画质补全。隐藏文件、空文件/过小文件、不认识的命名、sidecar 与 `.fixed` 输出会被忽略。后处理成功前原临时文件会保留，因此处理器失败的文件会在下次重启时重试；内置 `fix_stamp` 与 `slice` 重试时覆盖旧输出，`move` 也覆盖目标；自定义 `shell` 处理器应同样能承受重放。已经移出临时目录到最终输出位置的文件不会再被扫描。

示例：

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

注意 2.x 的 `slice.duration` 是秒数（例如 `70`），不是旧版的 `1m10s` 语法。

## 日志与监控

日志写入 `logs/xhrec.log` 并每日滚动归档（`logs/xhrec.yyyy-MM-dd.log`），同时输出到控制台。root 等级即时生效并持久化在 `rooms.json`（`logLevel`）。

### 日志脱敏

敏感信息默认脱敏；`rooms.json` 的 `mask` 记录显示开关。**生产应保持脱敏开启。** 开启时，完整 `Cookie:` 头（任意名称/数量的每个 `name=value` pair；无 `=` 的 raw 值 fail-closed 遮到行/字段边界）、引号形式 `cookie=...`、`Set-Cookie`、带引号或普通 `Authorization`/`Proxy-Authorization`、`aclAuth`/`pkey`、token/modelToken/csrfToken/csrfTimestamp/session id、连字符认证头（`X-Api-Key`、`X-Auth-Token`、`X-CSRF-Token`、`X-Session-Token`、`X-Access-Token`）以及 AWS/Google/CDN 签名族（`X-Amz-*`、`X-Goog-*`、`Key-Pair-Id`、`Policy`、`Credential`、`Signature`、`Security-Token`）都替换为 `***`。JSON/对象形式允许带引号 key（`{"token":"...","next":"kept"}`），只遮 value，闭合引号、后续 key 与 `nextField=...` 字段保留。动态字符串（模型名、用户名、房间 id）启动时注册并替换为稳定 hash；房间 id 与模型名使用同一 hash，因此 `roomId=` 与包含模型 id 的 URL 仍可关联而不暴露身份；其他位置的裸数字保持不变。Throwable 栈与 HTTP wire/TRACE 遵循同一开关，但开启时更严格：完整 URL 折叠为 `<url>`，并遮盖已注册模型/账号名称与 room id，异常类和栈帧保留。

**`mask=false` 是有意关闭脱敏并保留原文**：普通消息、throwable 栈、Actor/Writer 错误日志及 ClientManager TRACE/wire 都原样输出。该模式可能暴露 cookie、token、CSRF 值、签名 URL 与已注册身份，仅用于受控本地调试；不要在不可信或共享日志汇上运行。可在 WebUI 用眼睛图标切换显示脱敏，或用 API：

```shell
curl -k https://localhost:8090/mask/status
curl -k https://localhost:8090/mask/toggle
```

### 日志等级

```shell
curl -sk https://localhost:8090/log/level
# {"level":"INFO","levels":["TRACE","DEBUG","INFO","WARN","ERROR","OFF"]}
curl -sk -X POST -d "level=TRACE" https://localhost:8090/log/level
# TRACE
```

非法等级返回 HTTP 400。设置持久化到 `rooms.json` 并跨重启保留；`logback.xml` 中固定的第三方 logger 保持各自等级。

日志统一使用稳定 `key=value` 字段（如 `roomId=… platform=… scope=scheduler
state=Armed->Preparing reason=… attempt=…`）；`roomId`/模型名仍经过生产脱敏转换器。等级语义：

- **ERROR** — 需要人工介入或可能损失数据/正确性：文件打开/写入/关闭/移动失败、后处理丢失
  `FileReady`、Actor 未捕获异常、启动/账本损坏。
- **WARN** — 降级但范围有限或可自愈：某操作永久失败或重试耗尽、单个后处理失败且原文件保留、
  附件移动失败、首次/持续性的状态轮询、WebSocket、订阅、下载或支付 needs_review 失败。重复
  失败限频：首次 WARN，后续 DEBUG 带次数/backoff；恢复 INFO。空/小文件清理为 DEBUG，不是
  WARN/ERROR。
- **INFO** — 默认运维时间线：服务启停、配置/控制审计（`action=activate/deactivate/set_*`）、
  房间观测 tuple 变化（`state`、`accessKind`、`episode`）、Scheduler 可见状态迁移
  （`Armed/Preparing/Recording/Stopping/Failed`，去重避免重复 tick/重试 flap 刷屏）、每 session
  开始/结束/首段/旋转/缺口摘要、文件打开/关闭摘要、后处理每文件开始/完成摘要、WS 连接/恢复与
  支付/人工操作审计。
- **DEBUG** — 单房间/单次尝试排障细节：重试/backoff/计划重试、每处理器耗时、重复状态 flap、
  迟到附件丢弃、脱敏文件路径。
- **TRACE** — 仅短时深水区诊断（脱敏 HTTP 客户端消息、FSM 快照、逐数据 trace）；不要常驻生产。

所有新 logger 都是普通 SLF4J/Logback logger，受 root `/log/level`（以及启动时
`rooms.json.logLevel`）控制；固定嘈杂第三方 logger 独立保持 OFF。新结构化
模板不包含原始 cookie、CSRF 值/时间戳、Authorization、token、签名 URL、请求/响应体或原始聊天
事件。URL 与异常/HTTP/probe/wire 消息只保留安全 reason/type；Shell 后处理只记程序名、参数
个数、输出行数与退出码，不记替换后的命令或 stdout/stderr 内容。脱敏开启时，生产转换器遮盖
完整 Cookie 头及所有签名 query/header 族；throwable 栈与 HTTP wire 消息额外隐藏完整 URL 与
已注册动态身份。脱敏关闭时这些日志路径按设计保留原文（含 throwable 消息与 HTTP wire/TRACE），
仅用于受控调试。

### 排查卡住的录制

1. 查看 `GET /api/v2/status`（或控制台）：`state` 应为 `Recording`、`status` 为 `LIVE`、`error` 为空，XHamsterLive 的 `payment` 不应为 `needs_review`。`payment.reasonCode` 为 `rate_above_cap`、`daily_budget_spent`、`insufficient_balance`、`insufficient_available`、`free_join_pending` 或 `same_episode_purchase_blocked` 时，房间是在等待策略/预算/余额或新场，不是简单卡死。
2. `GET /diagnose` 列出存活组件与支付健康；`GET /diagnose?actor=WriterComponent` 查看打开文件与已写字节；`/debug/stream?types=request,data` 跟踪某房间的请求与下载。
3. 日志：在 `logs/xhrec.log` 按 `roomId=` 或 `platform=` 搜索：`scope=observation` 看
   LIVE/accessKind/episode tuple；`scope=scheduler` 看 `Armed/Preparing/Recording/Stopping/Failed`
   及 reason/attempt（如 `state=Armed->Preparing`、`state=Preparing->Recording`、
   `state=Recording->Stopping reason=UserStop`）；`scope=session` 每 session 一条 start/end、
   一次 `event=first_segment`、`event=rotate reason=NewInit|SizeLimit|TimeLimit`，首个
   `event=segment_gap` 为 WARN 并带 count；`scope=downloader` 有 `event=retry` DEBUG、
   `event=expired` WARN 与限频 `event=fetch_failed`；`scope=postprocessor` 每文件 start/done
   INFO、处理器 DEBUG、文件/处理器失败 WARN（`fileKept=true`）；`scope=writer` 有
   `event=file_open|file_close`，带 `fileKey=generation/ordinal`、bytes、duration。若 INFO 下
   没有该房间的 scheduler/session 行，请在复现期间把 `/log/level` 调到 DEBUG，之后恢复 INFO；
   Netty/Ktor 内部 logger 仍保持 OFF。
4. 指标：`GET /metrics` 提供如 `xhrec_segments_skipped_total`、`xhrec_segment_missing_total`、`xhrec_bytes_write_total`、`xhrec_room_armed`、`xhrec_recording` 以及房间/会话/Actor 系列。完整集合以 `MetricComponent.kt` 为准；Grafana 示例见 `grafana-push-dashboard.py`、`grafana-xhrec-dashboard.json`。
5. `/diagnose` 的 `payments.healthy=false` 表示 `payments.json` 损坏后账本已 fail-closed。请恢复备份或按审计流程处理；不要通过删除文件来“清零”。

## 从 1.x 迁移

**没有自动迁移**，但正式版 Release 附带 `migrate-v1-to-v2.py` 迁移辅助脚本（仓库路径 `tools/migrate-v1-to-v2.py`）。它会读取旧目录的 `list.conf`、`users.txt`、`xhrec.json`，只在新的输出目录生成 `xhamsterlive.json` / `migration-plan.json` / `v2.env` / `MIGRATION-README.txt`，不会修改旧文件或直接覆盖 `rooms.json`。先检查生成结果并确认账号/密钥后，再用 `--apply` 通过运行中的 2.x API 创建房间（由 2.x 解析平台频道 ID）：

```bash
# 1) 离线生成并审阅（0600 权限，不碰旧目录）
python3 migrate-v1-to-v2.py --v1-dir /old/xhrec-config --out /tmp/xhrec-v2-migration
# 2) 在 2.x 使用生成的 xhamsterlive.json / v2.env 启动后，应用房间与日志等级/脱敏
python3 migrate-v1-to-v2.py --v1-dir /old/xhrec-config --out /tmp/xhrec-v2-migration --force \
  --apply --insecure --server https://localhost:8090
# 如 API 需要鉴权，追加 --token "$XHREC_API_TOKEN"
```

脚本默认拒绝覆盖已有输出；旧付费开关、账号 cookie、上限和花费历史不会静默生效，迁移后请逐项检查输出中的警告并验证。也可以继续按下面的表手工重建 2.x 文件：

| 1.x | 2.x 替代 |
|---|---|
| `list.conf`（房间、过滤、限额、`autopay:*`、`maxticket`/`maxgroup`） | `rooms.json`（RoomCatalog v2）。通常通过 `/api/v2/add`、`/settings` 或 WebUI 添加房间；旧行语法不再解析 |
| `users.txt`（自动付费 cookie） | `xhamsterlive.json` 与/或 `chaturbate.json` 的 `accounts[]`，再在 `RoomSettings.accounts` 中选择账号 id |
| `xhrec.json`（`apiToken`、`logLevel`、`maskSensitiveLogs`、hosts、解密密钥） | `XHREC_API_TOKEN` 环境变量；`logLevel`/`mask` 在 `rooms.json`；`/config/hosts` 写 `rooms.json.hosts`；XHamsterLive 密钥/账号在 `xhamsterlive.json`；`dailyTokenCap` 在 `payments.json` |
| 1.x `/dashboard`/诊断 hint 与逐组件细节 | `/dashboard` 返回 `rooms`、`sessions`、`statuses`、`spend`、`listv2`、`metrics`；`/api/v2/status` 返回含 `payment` 的 `RoomSession`；`/diagnose` 是组件索引/摘要加 `WriterComponent` entries |
| 1.x 只有票务/私密自动付费 | XHamsterLive `accessPolicy`：`autoPayTicket`、`autoPayGroup`（按分钟群秀，wire 别名 `autogroup`）、`autoPaySpy`；上限 `maxTicketRate`、`maxGroupRate` |
| 旧 `autopay` / `autopay:ticket` / `autopay:group` / `autopay:private` 标记 | 仅语义映射（不自动解析）：`autopay` = ticket + private，**绝不含 group**；`autopay:ticket` = `autoPayTicket`；`autopay:group` = `autoPayGroup`；`autopay:private` = `autoPaySpy` |
| `maxticket:<n>` / `maxgroup:<n>` | `accessPolicy` 的 `maxTicketRate:<n>` / `maxGroupRate:<n>`（非负 Long，`0` = 不限） |
| 旧 `nopublic` / `nofreespy` | `accessPolicy` 的 `recordPublic=false` / `recordFreeSpy=false` |
| 旧 `q:` / `limit:` / `size:` / `pkey:` | `quality` / `timeLimit`（毫秒）/ `sizeLimitBytes` / `sourceOptions.pkey` |
| 1.x 固定/全局支付设置 | 2.x 仅有每平台策略开关/上限加全局 24h `dailyTokenCap`；旧花费状态不会自动换算。启用付费开关前请先核对旧版付费行为 |

迁移后用 `GET /platforms`、`GET /api/v2/list`、`GET /api/v2/status`、`GET /spend` 检查。同一账号/配置目录只能由一个 XhRec 2.x 实例管理。`REFACTOR_PLAN.md` 等历史说明描述的是早期 1.x 实现，不能作为 2.x 的操作指南。

## 开发说明

- 模块：根项目（录制器、WebUI、测试）与 `:cutter` 子项目（XhCut）。适配器与平台契约在 `src/main/kotlin/github/rikacelery/v3/platform` 与 `platforms/`；录制会话、Writer 与调度器在 `components/`；支付账本/协调器在 `payments/`。
- 自动化测试全部使用 mock：假 HTTP 引擎、临时目录与临时端口；不访问真实平台、不使用真实 cookie、不发起真实付费请求。不要把真实付费调用加入测试。
- ManyVids proxy 有独立 Go 测试（`cd tools/manyvids-proxy && go test ./...`，可加 `-race`），不由 Gradle 编译。
- 构建产物：`./gradlew shadowJar`（或 `build`）后得到 `build/libs/XhRec-all.jar` 与 `cutter/build/libs/cutter-all.jar`。

![grafana](img_1.png)
