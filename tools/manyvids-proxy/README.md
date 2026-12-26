# ManyVids Agora Proxy Daemon

这是一个独立部署的常驻 Go 服务：进程内初始化一次 Agora 官方 **Server Gateway Go SDK**，
按 XhRec 的 HTTP 请求建立房间会话，把公开 ManyVids 直播转成标准 **MPEG-TS
（H.264 + AAC）**，通过 HTTP chunked 响应交给 XhRec。

**它不随 XhRec 打包，也不由 XhRec 启动。** XhRec 只持有 daemon 的 base URL 和可选
Bearer token；代理二进制、Agora native SDK、ffmpeg、编码参数和监听端口都属于 daemon
自己的容器。

## 架构

```text
XhRec（独立进程/容器）
   │  GET http://manyvids-proxy:8091/v1/stream?url=<room>
   │  Authorization: Bearer <token>
   ▼
manyvids-proxy daemon（另一个容器）
   ├─ AgoraServerGateway：整个 daemon 只 Initialize 一次
   ├─ 每个活跃 HTTP 拉流：
   │    ├─ ManyVids guest HTML → channelId / rtc token / uid
   │    ├─ 独立 RtcConnection（官方 SDK 负责接入点/重连/ICE）
   │    ├─ OnEncodedVideoFrame（VP8）→ IVF pipe（90 kHz 时间戳）
   │    ├─ PCM s16le 48 kHz mono → PCM pipe
   │    └─ 独立 ffmpeg：libx264 + AAC → MPEG-TS
   └─ chunked video/mp2t 响应（带 X-ManyVids-Stream-Id）
   │
   ▼
XhRec ManyVidsRtcDriver : ContinuousDriver
   └─ WriterComponent 原样写入 .ts（RAW_ARCHIVE）
```

关键行为：

- daemon 可以长期后台运行；HTTP 请求到达才为该次录制开一个房间会话。
- 一个 GET 对应一个会话和一个消费者；客户端断开后，daemon 取消该房间的 Agora
  连接、结束 ffmpeg、释放会话资源。`DELETE /v1/streams/{id}` 也可显式停止。
- 多个不同房间可在同一 daemon 中并发，每个房间仍有自己的 `RtcConnection` 和一个
  ffmpeg 子进程；共享的是 daemon 进程、Agora SDK 初始化、HTTP 端口和监控入口。
- 视频使用 SDK 的 encoded VP8 回调；标准 MPEG-TS 需要 H.264，因此每个活跃会话
  做一次 VP8→H.264 转码和 PCM→AAC 编码。
- 不再有本地 `ProcessBuilder`、stdin EOF 停进程或随 XhRec 的代理二进制路径配置。

## HTTP API

除 `/healthz` 外，设置 `MANYVIDS_PROXY_TOKEN`/`--api-token` 后，`/v1/*` 都要求：

```http
Authorization: Bearer <token>
```

### 拉流

```bash
curl -N -H "Authorization: Bearer $TOKEN" \
  --get --data-urlencode "url=https://www.manyvids.com/live/cam/<handle>" \
  http://manyvids-proxy:8091/v1/stream -o recording.ts
```

- `url` 可为 ManyVids handle 或完整 `/live/cam/<handle>` URL。
- 成功返回 `200 OK`、`Content-Type: video/mp2t`、`Transfer-Encoding: chunked`，
  响应头 `X-ManyVids-Stream-Id: <id>`。
- 房间不可用/页面无 guest meeting 信息返回 `502` JSON error。
- 该 GET 是长连接；关闭响应体/断开 TCP 就会停止对应 daemon 会话。
- 客户端要开启流式读取，不要用会等待响应结束的普通 HTTP 缓存调用。

### 管理接口

```bash
# 所有近期会话（含 ended/error 诊断和统计）
curl -s -H "Authorization: Bearer $TOKEN" http://manyvids-proxy:8091/v1/streams

# 单个会话状态：state=starting|streaming|ended|error
curl -s -H "Authorization: Bearer $TOKEN" http://manyvids-proxy:8091/v1/streams/<id>

# 显式停止会话（取消 Agora + ffmpeg）
curl -s -X DELETE -H "Authorization: Bearer $TOKEN" http://manyvids-proxy:8091/v1/streams/<id>

# 健康检查（无需 token）
curl -s http://manyvids-proxy:8091/healthz
```

`GET /v1/streams/{id}` 返回 `state`、`error`、`handle`、`video_frames`、`key_frames`、
`audio_chunks`、`video_bytes`、`audio_bytes` 和时间戳。结束的会话保留约 1 小时，
供错误诊断与状态查询。

## 本机 macOS 运行（开发验证）

要求：Go ≥ 1.21、Git/make/C 编译器、ffmpeg（含 libx264/AAC）、当前平台 Agora
native SDK。当前 Mac 已实测：Go 1.27.5、ffmpeg 9.0.2、macOS arm64。

```bash
cd <repo>
tools/manyvids-proxy/build.sh

export MANYVIDS_PROXY_TOKEN=change-me
DYLD_LIBRARY_PATH="$PWD/tools/manyvids-proxy/bin/native" \
  tools/manyvids-proxy/bin/manyvids-proxy --listen 127.0.0.1:8091
```

`build.sh` 会：

1. 把 Agora Go Server SDK `release/2.2.8` 下载到
   `$HOME/.cache/xhrec/Agora-Golang-Server-SDK`（可用 `AGORA_GO_SERVER_SDK_DIR` 覆盖）。
2. 在 SDK 内运行 `make deps`。
3. 编译 Go 源码到 `tools/manyvids-proxy/bin/manyvids-proxy`。
4. 复制当前平台 native 库到 `tools/manyvids-proxy/bin/native/`。

这些产物都在 `.gitignore`，不会提交，也不属于 XhRec 运行包。Linux 用
`LD_LIBRARY_PATH=.../bin/native` 即可；daemon 的 `--ffmpeg` 可指定 ffmpeg 路径。

daemon 参数：

| 参数 | 默认 | 说明 |
|---|---|---|
| `--listen` | `0.0.0.0:8091` | HTTP 监听地址（Docker 内暴露 8091） |
| `--api-token` | 空 | `/v1/*` 的 Bearer token；生产必须设置。也读 `MANYVIDS_PROXY_TOKEN` |
| `--ffmpeg` | `FFMPEG_PATH`/`ffmpeg` | ffmpeg 可执行文件 |
| `--preset` | `veryfast` | libx264 preset，如 `ultrafast` |
| `--video-bitrate` | 4000000 | H.264 输出码率 bps |
| `--audio-bitrate` | 128000 | AAC 输出码率 bps |
| `--start-timeout` | 45s | 连接并等待首个视频关键帧 |
| `--idle-timeout` | 30s | 无视频帧多久后结束会话；0 关闭 |
| `--verbose` | false | 输出每会话 Agora 事件到容器日志 |

## 独立 Docker 容器

`tools/manyvids-proxy/` 下有自己的 `Dockerfile`、`.dockerignore` 和 `docker-compose.yml`。
没有修改 XhRec 自身的 Dockerfile/镜像，也没有把代理复制进 XhRec 镜像。

```bash
export MANYVIDS_PROXY_TOKEN='choose-a-long-random-token'
docker compose -f tools/manyvids-proxy/docker-compose.yml up -d --build

curl -s http://127.0.0.1:8091/healthz
```

Docker 构建使用两阶段：

- 构建阶段：`golang:1.23-bookworm`，调用同一个 `build.sh` 下载官方 SDK/native 库并编译。
- 运行阶段：`debian:bookworm-slim`（glibc，不能换成 Alpine/musl），安装 ffmpeg、
  ca-certificates、tini、curl；复制二进制和 native 库；以 uid 65534 运行。

**XhRec 是独立容器时**，不要用 compose 示例里的 `127.0.0.1:8091` 主机绑定，而是让
XhRec 与代理加入同一 Docker network，在 XhRec 配置里使用
`http://manyvids-proxy:8091`。不要把带 `/v1/stream` 的端口直接暴露到公网；至少设置
长随机 Bearer token，最好只在私有网络内可达。

注意：Dockerfile 书写基于本机 Go 原生构建和独立 Linux 实播验证，但本机未安装
Docker，**本容器镜像本身尚未在本机 build/run 验证**；首次部署时请在 Docker 主机
确认 `docker compose ... up --build` 和 `/healthz`。

## XhRec 侧配置

XhRec 的配置只包含 daemon 地址和 HTTP 参数，不再有 `proxyPath`、`ffmpegPath`、
`preset`、码率或超时（这些属于 daemon 容器）。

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

- 配置文件仍为 `manyvids.json` 或 `XHREC_MANYVIDS_CONFIG`。
- `proxyBaseUrl` 可用 `XHREC_MANYVIDS_PROXY_URL` 覆盖，本机默认
  `http://127.0.0.1:8091`。
- token 可用 `XHREC_MANYVIDS_PROXY_TOKEN`，须与 daemon 的 `MANYVIDS_PROXY_TOKEN`
  一致；生产不要留空。
- `ManyVidsRtcDriver` 的 `open()` 发一个 `GET /v1/stream?...`，只拿响应体
  `InputStream`；`read()` 直接转交 MPEG-TS 字节；`close()` 先关闭 HTTP 响应体，
  再 `DELETE /v1/streams/{id}`。流异常结束时查询状态接口的 `error` 并作为
  `DriverError.Temporary` 抛给 Scheduler。

连续源仍需要房间通过 `POST /settings?id=<id>` 允许
`allowedCuts=["RECONNECT"]` 和 `allowedOutputs=["RAW_ARCHIVE"]`；默认 HLS 要求不会
接受它。仅支持公开访客房间，私有/付费房不会进入代理。

## 验证记录

- 官方 Agora Go SDK 2.2.8 + Go 1.27.5、macOS arm64 正常初始化；daemon 全局只
  Initialize 一次。
- 实测一个 daemon 同时拉 `allisonstar` 和 `ambermooon` 两个真实直播会话：两条
  HTTP 流约 6 秒分别收到约 1.7 MB / 1.6 MB MPEG-TS，均识别为 H.264 1280×720 +
  AAC；最终会话全部自动结束，无残留 ffmpeg 子进程。
- 单流 curl 6 秒实测约 3.1 MB，ffprobe 识别 MPEG-TS、H.264 30fps、AAC 48 kHz mono，
  `ffmpeg -v error -f null -` 退出 0、stderr 0 字节。
- 完整 XhRec 链路（Kotlin adapter → HTTP daemon → 官方 SDK → ffmpeg → HTTP →
  ContinuousDriver/Writer）实播约 3.6 MB / 7.05 秒，close 约 31 ms，之后无残留
  ffmpeg 进程；daemon 状态接口显示会话 ended。
- Go 单测 8 项通过：覆盖房间解析、IVF mux、HTTP API 的 Bearer 认证/健康/会话状态/
  DELETE 取消。Kotlin 覆盖 daemon 配置、HTTP 拉流 + Authorization + DELETE、
  错误传播和 RAW_ARCHIVE `.ts` 写入；全量 Gradle 根项目 216 项（5 项既有跳过）和
  cutter 105 项均通过，0 失败。

## 限制与后续

- 每个并发 HTTP 拉流仍对应独立 Agora RtcConnection 与 ffmpeg 编码，这是媒体处理
  成本；共享 daemon 省去重复初始化/进程管理，但不会把多房间视频编码变成一份。
- 只支持一个消费者 per session；XhRec 断开即结束该会话，不把上游流长期缓存给多个
  订阅者。需要多订阅者或独立持续录制，需要另加会话生命周期/广播层。
- 当前 SDK Go 包装没有接收 encoded audio 的回调，音频是 PCM→AAC；标准 MPEG-TS
  需要 H.264，因此是转码而非零拷贝。
- token 到期约 24h 后会话结束，XhRec Scheduler 下一轮重新 GET 获取新访客 token；
  未实现同一连接内 `RenewToken`。
- 只转发第一个视频/音频发布者；仅 VP8，其他编码会让会话报错结束。
- daemon 不持久化媒体；录制文件由 XhRec Writer 写入。HTTP 响应关闭即停止上游。
