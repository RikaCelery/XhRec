# ManyVids RTC 录制（不依赖 Agora SDK）

这套 helper 用于把 ManyVids 公开直播间的 Agora RTC 媒体，转换为可供
`platform-framework` `ContinuousDriver` 读取的连续 WebM 字节流。

它**不会加载 Agora Web SDK**，也不会加载 ManyVids 页面里的播放器脚本。
页面侧脚本 `page-rtc.js` 只调用 Chrome 原生的 `WebSocket`、`RTCPeerConnection`、
`MediaRecorder` 与 `FileReader`；Agora 网关信令、ORTC 能力转换和 SDP 合成由
我们自己实现。ICE/DTLS/SRTP、RTP 解包和 VP8/Opus 解码使用浏览器内置的 WebRTC 引擎。

## 协议与媒体链路

下面是实际抓包和实现验证过的链路。

1. `meeting-info.mjs` 请求
   `https://www.manyvids.com/live/cam/<handle>`，从 Next.js RSC 的
   `meetingInfo` 中取公开访客的 `channelId`、`rtc`（Agora token）、`uid`。
2. `record-stream.mjs` 用该访客 token 请求 Agora 接入点发现接口
   `POST https://ap-web-1-oversea.agora.io/api/v2/transpond/webrtc?v=2`
   （multipart 字段 `request`）。响应中 `flag=4096` 的 buffer 提供：
   - 新 token（`detail["10"]`，加入网关时作为 `channel_key`）；
   - `edges_services` 的 IP/端口，以及 `cid/cname/cert/detail` 等网关上下文。
3. 在空白浏览页内创建一个原生 `RTCPeerConnection`，添加 `recvonly` 的
   video/audio transceiver，调用 `createOffer()`。本地 SDP 的
   `a=ice-ufrag`、`a=ice-pwd`、`a=fingerprint` 和 codec/extmap 列表被转换为
   ORTC 结构。
4. 打开网关 WebSocket（例如
   `wss://164-52-124-14.edge.sd-rtn.com:4700/`），发送：

   ```json
   {"_type":"join_v3","_message":{
     "app_id":"…","channel_name":"…","channel_key":"…",
     "role":"audience","mode":"live","codec":"vp8",
     "session_id":"…","p2p_id":1,
     "ap_response":{…},"ortc":{
       "iceParameters":{"iceUfrag":"…","icePwd":"…"},
       "dtlsParameters":{"fingerprints":[{"hashFunction":"sha-256","fingerprint":"…"}]},
       "rtpCapabilities":{…},"version":"2"
     }
   }}
   ```

   网关以同一 `_id` 返回 `_result:"success"`，`_message.ortc` 给出远端的
   ICE/DTLS 参数、指纹、候选地址和 codec 能力。
5. 将远端 ORTC 转成 SDP **answer**（`a=sendonly`、服务端指纹/ICE/候选、
   `a=setup:active`），本地先 `setLocalDescription(offer)` 再
   `setRemoteDescription(answer)`。之后 DTLS 握手、SRTP 收流全部由 Chrome
   的内置 WebRTC 完成。
6. 解析网关事件：
   - `on_add_video_stream` / `on_add_audio_stream` 给出发布者 `uid`、SSRC、
     payload type（常见：VP8=96，Opus=111，视频 SSRC=40000，音频 SSRC=20000）；
   - 发送 `subscribe`（`stream_id`、`stream_type`、`p2p_id`、`ssrcId` 等）；
   - 把带 `a=ssrc` 的远端 SDP 以 **offer** 形式再次交给同一个 PC，`createAnswer()`
     后 `setLocalDescription()`，触发原生 `ontrack` 并绑定真实 SSRC。
   - 每 12 秒发一次 `ping` 保活。
7. `ontrack` 得到的原生 `MediaStreamTrack` 接到一个极小、静音的 `<video>` 和
   一个 `<audio>` sink 上，确保接收端正常解码出帧。满足视频
   `unmuted && width>0` 且音频在宽限期内 `unmuted` 后，创建
   `MediaRecorder(new MediaStream([videoTrack, audioTrack?]), {mimeType:
   "video/webm;codecs=vp8,opus"})`。
8. `MediaRecorder` 的 `dataavailable` 分块被转成 base64，经 CDP
   `Runtime.addBinding` 回传 Node；Node 解码后仅写 stdout（二进制），日志全部写
   stderr。Kotlin 的 `ContinuousDriver` 读取 stdout，由 `WriterComponent`
   原样写入 `.webm`。

### 验证到的环境事实（2026-12-26，Chrome 159）

- ManyVids 当时使用 Agora Web SDK NG `4.16.1`，app id
  `07af9cc5c9cd4cf7bf0b730a72997902`；网关/ORTC 协议字段为 version `2`。
- 原生 WebRTC 协商成功后，稳定房间可收到 `1280×720@30` 的 VP8 视频和
  48 kHz 单声道 Opus 音频。
- 用无 SDK 的 helper 录制 6 秒得到：VP8 194 帧 + Opus 100 帧，`ffmpeg -f null -`
  完整解码退出码 0、stderr 为空。
- 通过 Kotlin `ManyVidsAdapter` → `ManyVidsRtcDriver` → Node/Chrome helper
  实际联调录制约 9 秒得到 1.5 MiB WebM，同样包含 VP8 与 Opus。
- 早期用 SDK 做可行性验证时，ManyVids 主播 MillyKane 的公开源约每 2–3 秒发生
  `user-unpublished` / 再次发布，并且未发布音频。随后用本目录的无 SDK 客户端
  对同一房间录制 8 秒，得到连续的 246 帧 VP8 视频（当时仍只有视频、无音频），
  `ffmpeg -f null -` 完整解码零错误；说明该房间的短暂抖动已恢复，或自有客户端
  的接收方式与早期 SDK 观察不同。其他公开房间（如 abbymora）验证时稳定带音频。

## 运行要求

- Node.js ≥ 22（使用内置 `fetch`、`FormData`、`WebSocket`，没有 npm 依赖）。
- 本机 Chrome/Chromium；headless 模式即可。路径自动探测，或通过
  `CHROME_PATH` / `--chrome` 指定。
- 可选：`ffmpeg`/`ffprobe` 用于验证产物（例如
  `ffprobe -v error -show_entries stream=codec_name,width,height ... recording.webm`）。
- 当前容器镜像（JRE + ffmpeg）没有 Node/Chrome；容器化运行前需要安装它们，并
  把 `tools/manyvids-rtc/` 放进运行时工作目录（或配置 `helperPath`）。本适配器
  本身不依赖 Agora 的任何 SDK/npm 包。

## 直接使用 helper

```bash
cd <repo>
node tools/manyvids-rtc/record-stream.mjs \
  --url https://www.manyvids.com/live/cam/<handle> \
  --stdout --duration 10 --audio-grace-ms 2000 \
  > recording.webm
```

- stdout 只有 WebM 字节；`--stdout` 必须显式给出，避免把二进制打到终端。
- `--url` 可传完整直播地址或单独的 handle。
- 不传 `--duration` 时持续录制，直到 Ctrl-C / SIGTERM。`--stop-on-stdin-eof`
  用于父进程关闭 stdin 时优雅收尾（Kotlin ProcessBuilder 会传入）。
- 调试可加 `--verbose`、`--headed`；在受限/嵌套环境默认传 `--no-sandbox`
  （`--chrome-sandbox` 可切回 Chrome 自带沙箱）。

## Kotlin 平台适配器

`src/main/kotlin/github/rikacelery/v3/platforms/manyvids/`：

| 文件 | 作用 |
|---|---|
| `ManyVidsConfig.kt` | 配置/默认值/`manyvids.json` 与 `XHREC_MANYVIDS_CONFIG` |
| `ManyVidsApiClient.kt` | 用 Ktor 浏览器指纹客户端读取公开房间 HTML，解析状态并短期缓存 |
| `ManyVidsStatus.kt` | 解析 `roomState`/`streamingState` 与标题；维护 episode 边界 |
| `ManyVidsAdapter.kt` | `PlatformAdapter`：频道解析、直播状态、public 访问策略、MediaSource |
| `ManyVidsRtc.kt` | `ManyVidsRtcDriver : ContinuousDriver`，用 `ProcessBuilder` 启动 helper 并读取 WebM 字节 |

适配器通过 `META-INF/services/...PlatformAdapter` 已注册到 `ServiceLoader`。

### 配置

放在工作目录的 `manyvids.json`，或设置 `XHREC_MANYVIDS_CONFIG`：

```json
{
  "platformHosts": ["www.manyvids.com"],
  "nodePath": "node",
  "helperPath": "tools/manyvids-rtc/record-stream.mjs",
  "chromePath": null,
  "audioGraceMs": 2000,
  "chunkMs": 1000,
  "videoBitrate": 4000000,
  "audioBitrate": 128000,
  "startTimeoutSeconds": 45,
  "cacheTtlMs": 10000,
  "streamBufferBytes": 65536,
  "verboseHelper": false
}
```

- `nodePath` 默认读 `XHREC_NODE_PATH` 或 `node`；`chromePath` 默认读
  `CHROME_PATH`/`CHROME_BIN`。
- `helperPath` 默认是相对**进程工作目录**的
  `tools/manyvids-rtc/record-stream.mjs`，部署时请保证路径存在。
- `platformHosts` 可配置镜像/备用域名；每个请求按顺序尝试。

### 启用房间所需的录制能力

**重要：** `platform-framework` 的 RTC/连续流录制要求房间明确允许
`CutPrecision.RECONNECT` 和 `OutputMode.RAW_ARCHIVE`。默认的
`RecordingRequirements()` 只允许 `COMPLETE_UNIT + INDEPENDENT`（面向 HLS 分片），
不会接受连续 RTC 源。这不是 ManyVids 的适配器私有行为，而是框架的能力协商。

添加房间后（或通过自定义控制端调用 `AddRoom` 时），用
`POST /settings?id=<roomId>` 提交包含 requirements 的 `RoomSettings`：

```bash
curl -X POST 'http://localhost:8090/settings?id=1' \
  -H 'Content-Type: application/json' \
  -d '{"requirements":{"allowedCuts":["RECONNECT"],"allowedOutputs":["RAW_ARCHIVE"]}}'
```

对应的 Kotlin `RoomSettings`：

```kotlin
RoomSettings(
    quality = "highest",
    requirements = RecordingRequirements(
        allowedCuts = setOf(CutPrecision.RECONNECT),
        allowedOutputs = setOf(OutputMode.RAW_ARCHIVE)
    )
)
```

公开访问策略默认允许 `recordPublic=true`；目前不提供私有/付费房间的自动入场
（没有使用或绕过任何主播/付费令牌）。确认适配器已注册：
`GET /platforms` 应包含 `manyvids`。添加房间的 `/add` 默认不带自定义 requirements，
所以首次添加后还要执行上面的 `/settings` 调用。

### 适配器行为

- `roomState == "ONLINE"` 且 `streamingState` 为 `PUBLIC` → `LiveState.LIVE`，
  `accessKind="public"`；私有状态（例如 `PRIVATE`）会被访问规划器拒绝。
- 离开公开状态会清除 episode；再次开播会生成新 episode，避免把两场录制当作同一场。
- `media.resolve` 只在公开直播时返回 `SourceResult.Available`：
  `extension="webm"`、`ContinuousDriver=ManyVidsRtcDriver`，无稳定 timeline /
  不可独立分片解码。
- helper 退出码非 0 时，`ManyVidsRtcDriver.read()` 在流结束后抛
  `DriverError.Temporary`，Scheduler 会按现有重试策略处理。
- 读取在 `Dispatchers.IO` 的 `runInterruptible` 中进行；`reader.close()` 关闭
  helper stdin、同时排空剩余 stdout（让 helper 不阻塞在写最后一块上），并等待其
  优雅退出（实测约 0.2 秒），最多等待数秒，超时后强制终止。

### 已知限制

- 只支持公开的访客 RTC 房间；不保存 token、不记录私有/付费房，也不绕过权限。
- 单个 helper/Chrome 实例占几百 MiB 内存，启动需数秒；每个 ManyVids 会话会启动
  一个实例。当前容器镜像未内置 Node/Chrome。
- `MediaRecorder` 输出的是实时 WebM：没有 `Duration`/Cues。helper 正常停止时会
  写出最后一个分块；框架因大小/时长上限直接断开 reader 时，末尾可能停在分块中间，
  `ffmpeg` 可能打印 `File ended prematurely`，但已写入的帧/音频通常仍可解码；
  后续可用 ffmpeg 重新封装或修复。
- 当前只记录一个视频/音频组合（取最新 `ontrack` 轨）；不支持一个频道里同时录制
  多个发布者（ManyVids 公开秀正常只有一个主播）。发布者短暂 unpublish 时
  不会凭空生成缺失媒体，会话会在停顿超时后重连/重录。
- ManyVids 页面/协议可能变更；若 `meetingInfo` 解析、`join_v3` 或 codec 列表变化，
  需更新 `meeting-info.mjs` 或 `page-rtc.js`。

## 安全与合规

仅用于你有权录制且符合 ManyVids 服务条款、版权和表演者同意的公开直播。
不要用于私密/付费内容或未经同意的录制。
