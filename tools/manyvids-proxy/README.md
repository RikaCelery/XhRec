# ManyVids Agora Proxy (Go + 官方 Server Gateway SDK)

这是一个独立的媒体代理：使用 **Agora 官方 Server Gateway Go SDK** 以访客身份加入
ManyVids 的公开 Agora RTC 频道，把远端媒体转换成标准 **MPEG-TS（H.264 + AAC）**
写到 stdout。XhRec 的 `ManyVidsAdapter` 只负责平台状态/访问策略和启动该代理，
不需要浏览器、Node.js、Java 运行时或 Agora JS SDK。

## 数据路径

```text
ManyVids guest HTML (channelId, rtc token, uid)
        │
        ▼
tools/manyvids-proxy（Go 静态调用官方 Server Gateway SDK）
        ├─ Agora Go SDK：加入频道、自动订阅、网关选择/重连/ICE 由官方处理
        ├─ OnEncodedVideoFrame：收到 VP8 access unit（不解码）
        ├─ OnPlaybackAudioFrameBeforeMixing：48 kHz / mono / s16le PCM
        ├─ IVF pipe（90 kHz 到达时间戳）┐
        ├─ PCM s16le pipe              ├─► ffmpeg：libx264 + AAC → MPEG-TS
        └──────────────────────────────┘              │
                                                       ▼
                                           stdout（仅二进制 TS）
                                                       │
XhRec ManyVidsRtcDriver : ContinuousDriver ◄──────────┘
        └─ WriterComponent 原样写入 .ts（RAW_ARCHIVE）
```

关键点：

- 官方 Go SDK 负责 Agora 的接入点选择、网络重连、ICE、DTLS/SRTP 与订阅；
  我们不再自己实现 Agora 网关协议。
- 视频直接使用 SDK 回调里的 encoded VP8，不先解码再编码；因为标准 MPEG-TS
  需要 H.264，代理只做一次 VP8→H.264 转码。
- 当前 Go SDK 2.2.8 没有暴露“接收 encoded audio”回调，因此音频以 PCM 取出并由
  ffmpeg 编码成 AAC。输出是通用播放器/ffprobe 可直接识别的 MPEG-TS。
- **没有 Chrome、MediaRecorder、Node.js、Java 或 Agora Web SDK。**

## 依赖与构建

构建要求：

- Go ≥ 1.21（本机实测 Go 1.27.5）
- Git、make、C 编译器（Go SDK 使用 cgo）
- `ffmpeg` 带 `libx264` 和 `aac` 编码器（本机 ffmpeg 9.0.2 已验证）
- 网络能访问 GitHub 与 Agora SDK 下载地址

运行平台：

- 生产目标：Linux x86_64（Agora 官方 Server Gateway 支持 Ubuntu 18.04+；需 glibc，
  标准 Alpine `musl` 运行时不能直接加载；请使用 Debian/Ubuntu 基础镜像或独立容器）
- 本机开发：macOS（Agora Go SDK 提供 `agora_sdk_mac`，已验证 macOS arm64）
- 官方文档写明 Go SDK 需要 Go 1.21+、约 2 GB RAM；底层 native 库由官方分发

构建（自动拉取 Agora Go Server SDK `release/2.2.8` 及当前平台 native 库）：

```bash
cd <repo>
tools/manyvids-proxy/build.sh
```

脚本会：

1. 将官方 SDK 克隆到 `$HOME/.cache/xhrec/Agora-Golang-Server-SDK`（可用
   `AGORA_GO_SERVER_SDK_DIR` 覆盖）。
2. 在 SDK 内运行 `make deps`。
3. 生成临时 `go.work` 并以当前平台编译本目录，产物为
   `tools/manyvids-proxy/bin/manyvids-proxy`（已 `.gitignore`，不提交二进制）。
4. 将当前平台 native 库复制到 `tools/manyvids-proxy/bin/native/`。Kotlin 启动器会
   自动给子进程设置 `DYLD_LIBRARY_PATH`（macOS）或 `LD_LIBRARY_PATH`（Linux），
   无需污染系统环境。

### 手动运行代理

```bash
cd <repo>
DYLD_LIBRARY_PATH="$PWD/tools/manyvids-proxy/bin/native" \
  tools/manyvids-proxy/bin/manyvids-proxy \
  --url https://www.manyvids.com/live/cam/<handle> \
  --stdout --duration 10s --verbose > recording.ts
```

Linux 将 `DYLD_LIBRARY_PATH` 换成 `LD_LIBRARY_PATH`。不传 `--duration` 时持续录制，
直到 Ctrl-C/SIGTERM；`--stop-on-stdin-eof` 可在父进程关闭 stdin 时优雅收尾
（Kotlin ProcessBuilder 会传）。

主要参数：

| 参数 | 默认 | 说明 |
|---|---|---|
| `--url` | 必填 | ManyVids handle 或完整公开房间 URL |
| `--stdout` | 必填 | 只写二进制 MPEG-TS 到 stdout；日志全部到 stderr |
| `--duration` | 0 | Go duration，如 `10s`；0 表示持续 |
| `--start-timeout` | 45s | 等待加入频道并收到首个 VP8 关键帧 |
| `--idle-timeout` | 30s | 超过该时间没有视频帧则退出（0 关闭） |
| `--ffmpeg` | `FFMPEG_PATH`/`ffmpeg` | ffmpeg 可执行文件 |
| `--preset` | `veryfast` | libx264 preset；CPU 紧张可换 `ultrafast` |
| `--video-bitrate` | 4000000 | H.264 输出码率（bps） |
| `--audio-bitrate` | 128000 | AAC 输出码率（bps） |
| `--stop-on-stdin-eof` | false | stdin 关闭时优雅停止 |
| `--verbose` | false | 在 stderr 输出 Agora 连接事件与选择到的发布者 |

检查产物：

```bash
ffprobe -v error -show_entries format=format_name,duration \
  -show_entries stream=codec_name,codec_type,width,height,avg_frame_rate,sample_rate,channels \
  -of json recording.ts
ffmpeg -v error -i recording.ts -f null -
```

预期：`mpegts`、H.264（30 fps 输出）、AAC 48 kHz mono；完整解码 stderr 为空。

## Kotlin 适配器接入

源码在 `src/main/kotlin/github/rikacelery/v3/platforms/manyvids/`：

| 文件 | 改动后的职责 |
|---|---|
| `ManyVidsConfig.kt` | `proxyPath`、`ffmpegPath`、x264 preset/码率/超时等配置 |
| `ManyVidsApiClient.kt` | 沿用浏览器指纹 Ktor 客户端解析公开房间状态 |
| `ManyVidsStatus.kt` | 直播状态、episode 边界、标题解析 |
| `ManyVidsAdapter.kt` | `PlatformAdapter`，`media.resolve` 返回 `extension="ts"` 的连续源 |
| `ManyVidsRtc.kt` | `ManyVidsRtcDriver : ContinuousDriver`，启动 Go 代理、读取 TS stdout、设置 native library 路径、取消/退出清理 |

默认配置：

```json
{
  "platformHosts": ["www.manyvids.com"],
  "proxyPath": "tools/manyvids-proxy/bin/manyvids-proxy",
  "ffmpegPath": "ffmpeg",
  "preset": "veryfast",
  "videoBitrate": 4000000,
  "audioBitrate": 128000,
  "startTimeoutSeconds": 45,
  "idleTimeoutSeconds": 30,
  "cacheTtlMs": 10000,
  "streamBufferBytes": 65536,
  "verboseProxy": false
}
```

`proxyPath` 可用 `XHREC_MANYVIDS_PROXY` 覆盖；`ffmpegPath` 可用 `FFMPEG_PATH`。
`proxyPath` 若位于 `tools/.../bin/manyvids-proxy`，启动器会自动寻找同级 `native/`。

**房间能力要求未变**：连续源仍需通过 `POST /settings?id=<roomId>` 允许
`CutPrecision.RECONNECT` 与 `OutputMode.RAW_ARCHIVE`，否则 `CapabilityNegotiator`
会以默认 HLS requirements 拒绝它。示例：

```bash
curl -X POST 'http://localhost:8090/settings?id=1' \
  -H 'Content-Type: application/json' \
  -d '{"requirements":{"allowedCuts":["RECONNECT"],"allowedOutputs":["RAW_ARCHIVE"]}}'
```

只支持公开访客房间；私有/付费房不会进入代理，也不保存或复用主播令牌。公开访问策略
默认 `recordPublic=true`，可在 accessPolicy 中关掉。

## 验证记录（2026-12-26）

- 官方 Server Gateway Go SDK 2.2.8 + Go 1.27.5 在本机 macOS arm64 编译成功。
- 直接用官方 SDK 加入 ManyVids 当前公开房间 `_cat_18`（ManyVids App ID 与访客 token）：
  15 秒收到 418 个 encoded VP8 帧（1 个 keyframe）与约 14.5 秒 48 kHz mono PCM。
- Go 代理实际输出（`--duration 6s`）：ffprobe 识别 MPEG-TS + H.264 30 fps + AAC
  48 kHz mono，duration≈6.10s；`ffmpeg -f null -` 退出 0、stderr 0 字节。
- Kotlin `ManyVidsAdapter → ManyVidsRtcDriver → Go proxy` 实播联调：输出 1280×720
  H.264 30fps + AAC 48k mono，约 3.4 MiB，解码成功；`reader.close()` 约 41 ms，
  之后无残留 `manyvids-proxy` / `ffmpeg` 进程。
- 另有一次同一房间输出 960×540，说明发布端会动态改变发送分辨率；代理按 SDK 回调
  实际尺寸出流。
- Go 单测 5 项通过；Kotlin ManyVids 适配器 12 项通过；完整 Gradle 套件
  （根项目 216 项、5 项既有跳过、0 失败；cutter 105 项、0 失败）全部通过。

## 限制与后续方向

- 这是**代理/转码**，不是零拷贝录制：MPEG-TS 需要 H.264/AAC，因此 ffmpeg 会把
  VP8 转 H.264、PCM 转 AAC。可在 `preset`/码率/硬件编码器上优化 CPU，但换来的是
  标准播放器兼容和稳健的连续 TS。
- 当前依赖 Agora 官方闭源 native 库（Server Gateway SDK），必须遵守 Agora 的
  SDK 许可、计费与授权要求；ManyVids 的 App ID 和访客 token 用于公开访客接入的
  场景需要你自行确认合规。代理本身不创建或伪造 Agora 凭据。
- SDK 自动处理网络重连/网关回退；但 token 到期（约 24h）时代理会结束当前进程，由
  Scheduler 新开 session 获取新访客 token。未实现同一连接内 `RenewToken`。
- 仅转发第一个视频发布者与第一个音频发布者的媒体，适用于 ManyVids 公开单人直播。
- 仅支持 VP8 远端编码（ManyVids Web 发布端实际使用 VP8）。若出现 H.264/AV1/HEVC，
  代理会报 unsupported codec 并退出。
- 输出是实时 MPEG-TS，不写 moov/duration 头；ffprobe/播放器可正常扫描时长。框架
  在录制上限处直接停止 reader 时，最后不足一个 TS 包的尾部可能被丢弃；MPEG-TS
  可在任意 TS 边界继续解码，日志/产物仍可用。
- 当前 Docker 运行镜像是 Alpine，需改为 glibc Linux 或单独运行代理容器；并将
  `bin/manyvids-proxy` + `bin/native` 及 ffmpeg 打包到运行环境。源码、构建脚本和
  本地验证已完成，容器镜像打包未在本机（无 Docker）验证。
