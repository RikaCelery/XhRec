#!/usr/bin/env node
// ManyVids RTC -> WebM stream helper.
//
// This is an independent Agora gateway/ORTC client: it does not load the ManyVids
// page's Agora SDK. Only the browser's built-in WebSocket/WebRTC/MediaRecorder are
// used. WebM bytes go to stdout; diagnostics go to stderr.

import fs from 'node:fs/promises';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import {
  CHROME_USER_AGENT,
  evaluate,
  launchChrome,
  openPage,
  sleep,
} from './cdp.mjs';
import { fetchMeetingInfo, normalizeRoomUrl } from './meeting-info.mjs';

const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const PAGE_CLIENT_PATH = path.join(THIS_DIR, 'page-rtc.js');
const APP_ID = '07af9cc5c9cd4cf7bf0b730a72997902';
const BINDING_NAME = '__manyVidsRtcChunk';
const AP_HOSTS = [
  'ap-web-1-oversea.agora.io',
  'ap-web-1.agora.io',
];

const HELP = `ManyVids RTC -> WebM 流式录制 helper（不使用 Agora SDK）

用法:
  node tools/manyvids-rtc/record-stream.mjs --url <handle|直播地址> --stdout [选项] > recording.webm

必填:
  -u, --url <值>        主播 handle，或 https://www.manyvids.com/live/cam/<handle>
      --stdout          将 WebM 媒体字节写到标准输出（不要把日志混入 stdout）

可选:
  -d, --duration <秒>   录制时长，0 表示一直录到 Ctrl-C / 管道关闭 / 流断开
      --start-timeout <秒> 等待 RTC 媒体开始发布的超时（默认 45）
      --chunk-ms <毫秒>  MediaRecorder timeslice（默认 1000）
      --video-bitrate <bps>（默认 4000000）
      --audio-bitrate <bps>（默认 128000）
      --audio-grace-ms <ms> 视频就绪后等待音频轨的时间（默认 900）
      --stop-on-stdin-eof  stdin 被关闭时优雅停止（Kotlin ProcessBuilder 使用）
      --chrome <路径>    Chrome/Chromium 可执行文件（默认为 CHROME_PATH 或自动查找）
      --headed           显示 Chrome 窗口以便调试
      --chrome-sandbox   启用 Chrome 沙箱（默认使用 --no-sandbox）
      --verbose          输出协议/连接诊断
  -h, --help

stdout 只包含 WebM 字节；诊断信息全部走 stderr。该 helper 只使用公开房间的
访客令牌，以 audience 身份自行连接 Agora 网关、协商原生 WebRTC 接收轨道，
再用浏览器 MediaRecorder 输出 WebM（VP8 + Opus）。
`;

function parseCli() {
  const { values } = parseArgs({
    options: {
      url: { type: 'string', short: 'u' },
      stdout: { type: 'boolean' },
      duration: { type: 'string', short: 'd' },
      'start-timeout': { type: 'string' },
      'chunk-ms': { type: 'string' },
      'video-bitrate': { type: 'string' },
      'audio-bitrate': { type: 'string' },
      'audio-grace-ms': { type: 'string' },
      'stop-on-stdin-eof': { type: 'boolean' },
      chrome: { type: 'string' },
      headed: { type: 'boolean' },
      'chrome-sandbox': { type: 'boolean' },
      verbose: { type: 'boolean' },
      help: { type: 'boolean', short: 'h' },
    },
  });
  if (values.help) {
    process.stdout.write(HELP);
    process.exit(0);
  }
  if (!values.url) throw new Error('缺少 --url');
  if (!values.stdout) throw new Error('必须传 --stdout 并重定向二进制输出，或由父进程通过管道读取');
  const positive = (raw, name, fallback, min = 1) => {
    if (raw === undefined) return fallback;
    const value = Number(raw);
    if (!Number.isFinite(value) || value < min) throw new Error(`--${name} 的值无效: ${raw}`);
    return value;
  };
  return {
    roomUrl: normalizeRoomUrl(values.url),
    duration: positive(values.duration, 'duration', 0, 0),
    startTimeout: positive(values['start-timeout'], 'start-timeout', 45, 1),
    chunkMs: Math.round(positive(values['chunk-ms'], 'chunk-ms', 1000, 100)),
    videoBitrate: Math.round(positive(values['video-bitrate'], 'video-bitrate', 4000000, 10000)),
    audioBitrate: Math.round(positive(values['audio-bitrate'], 'audio-bitrate', 128000, 6000)),
    audioGraceMs: Math.round(positive(values['audio-grace-ms'], 'audio-grace-ms', 900, 0)),
    stopOnStdinEof: Boolean(values['stop-on-stdin-eof']),
    chrome: values.chrome || process.env.CHROME_PATH,
    headless: !values.headed,
    noSandbox: !values['chrome-sandbox'],
    verbose: Boolean(values.verbose),
  };
}

async function discoverGateway(meeting) {
  const sid = crypto.randomBytes(16).toString('hex').toUpperCase();
  const opid = crypto.randomInt(100000000000, 999999999999);
  const request = {
    appid: APP_ID,
    client_ts: Date.now(),
    opid,
    sid,
    request_bodies: [{
      uri: 22,
      buffer: {
        cname: meeting.channelId,
        detail: { 11: 'AS,EU,AF,NA,SA,OC' },
        key: meeting.rtc,
        service_ids: [11, 26],
        uid: meeting.uid,
      },
    }],
  };
  let lastError = null;
  for (const host of AP_HOSTS) {
    for (let attempt = 0; attempt < 2; attempt++) {
      try {
        const form = new FormData();
        form.append('request', JSON.stringify(request));
        const response = await fetch(`https://${host}/api/v2/transpond/webrtc?v=2`, {
          method: 'POST',
          body: form,
          headers: {
            Origin: 'https://www.manyvids.com',
            Referer: 'https://www.manyvids.com/',
            'User-Agent': CHROME_USER_AGENT,
          },
          signal: AbortSignal.timeout(20000),
        });
        const text = await response.text();
        if (!response.ok) throw new Error(`AP HTTP ${response.status}`);
        const apResponse = JSON.parse(text);
        const gateways = apResponse.response_body || [];
        if (!gateways.some((item) => item.buffer?.flag === 4096)) {
          throw new Error('AP response has no gateway buffer');
        }
        return { sid, opid, apResponse };
      } catch (error) {
        lastError = error;
        if (attempt === 0) await sleep(500);
      }
    }
  }
  throw new Error(`Agora gateway discovery failed: ${lastError?.message || lastError}`);
}

function writeStdout(buffer) {
  return new Promise((resolve, reject) => {
    if (process.stdout.destroyed) {
      reject(new Error('stdout is closed'));
      return;
    }
    process.stdout.write(buffer, (error) => {
      if (error) reject(error);
      else resolve();
    });
  });
}

async function main() {
  let options;
  try {
    options = parseCli();
  } catch (error) {
    process.stderr.write(`参数错误: ${error.message}\n\n${HELP}`);
    process.exit(2);
  }

  let chrome = null;
  let page = null;
  let monitor = null;
  let stopReason = null;
  let resolveStop;
  const stopPromise = new Promise((resolve) => { resolveStop = resolve; });
  const requestStop = (reason) => {
    if (stopReason) return;
    stopReason = reason;
    resolveStop(reason);
  };
  const onSignal = (signal) => {
    process.stderr.write(`\n[record] 收到 ${signal}，正在收尾…\n`);
    requestStop('signal');
  };
  process.once('SIGINT', onSignal);
  process.once('SIGTERM', onSignal);

  let writeChain = Promise.resolve();
  let writeError = null;
  let recordingStartedAt = 0;
  let lastChunkAt = 0;
  let lastSequence = -1;
  let chunksSent = 0;
  let bytesSent = 0;
  let recordingStopped = false;
  let stopCallError = null;
  let finalSnapshot = null;
  let starting = false;
  let startedLogged = false;

  try {
    const meeting = await fetchMeetingInfo(options.roomUrl);
    const discovery = await discoverGateway(meeting);
    if (options.verbose) process.stderr.write(`[rtc] 已取得访客令牌并发现网关\n`);

    chrome = await launchChrome({
      binary: options.chrome,
      headless: options.headless,
      noSandbox: options.noSandbox,
    });
    page = await openPage({ port: chrome.port });
    await page.send('Emulation.setUserAgentOverride', {
      userAgent: CHROME_USER_AGENT,
      acceptLanguage: 'en-US,en;q=0.9',
      platform: 'MacIntel',
    });
    await page.send('Emulation.setLocaleOverride', { locale: 'en-US' });
    await page.send('Runtime.addBinding', { name: BINDING_NAME });

    page.onEvent((message) => {
      if (message.method !== 'Runtime.bindingCalled' || message.params.name !== BINDING_NAME) return;
      let payload;
      try {
        payload = JSON.parse(message.params.payload);
      } catch (error) {
        writeError = new Error(`页面回传数据不是合法 JSON: ${error.message}`);
        requestStop('write-error');
        return;
      }
      if (payload.type === 'recording-started') {
        recordingStartedAt = Number(payload.startedAt) || Date.now();
        process.stderr.write(
          `[record] 已开始录制：${payload.width || '?'}x${payload.height || '?'}，` +
          `${payload.hasAudio ? '视频+音频' : '仅视频'}，${payload.mimeType}\n`,
        );
        startedLogged = true;
      } else if (payload.type === 'chunk') {
        if (typeof payload.sequence !== 'number' || typeof payload.b64 !== 'string') {
          writeError = new Error('页面回传分块格式无效');
          requestStop('write-error');
          return;
        }
        const data = Buffer.from(payload.b64, 'base64');
        writeChain = writeChain.then(async () => {
          if (writeError) return;
          if (payload.sequence !== lastSequence + 1) {
            throw new Error(`录制分块序号不连续：期望 ${lastSequence + 1}，收到 ${payload.sequence}`);
          }
          await writeStdout(data);
          lastSequence = payload.sequence;
          chunksSent++;
          bytesSent += data.length;
          lastChunkAt = Date.now();
          if (options.verbose) {
            process.stderr.write(`[record] 分块 #${payload.sequence} ${data.length} bytes\n`);
          }
        }).catch((error) => {
          writeError = error;
          requestStop('write-error');
        });
      } else if (payload.type === 'recording-stopped') {
        recordingStopped = true;
        if (options.verbose) {
          process.stderr.write(`[record] MediaRecorder 已停止：${payload.chunks} 个分块，${payload.bytes} bytes\n`);
        }
      } else if (payload.type === 'recorder-error') {
        writeError = new Error(`页面 MediaRecorder 错误: ${payload.message}`);
        requestStop('page-error');
      }
    });

    const bindingPresent = await evaluate(page, `typeof window[${JSON.stringify(BINDING_NAME)}]`);
    if (bindingPresent !== 'function') throw new Error('Chrome 未安装数据绑定');
    const pageSource = await fs.readFile(PAGE_CLIENT_PATH, 'utf8');
    process.stderr.write(`[rtc] 正在自行协商 Agora WebRTC（未加载 Agora SDK）…\n`);
    const rtcConfig = {
      appId: APP_ID,
      sid: discovery.sid,
      opid: discovery.opid,
      apResponse: discovery.apResponse,
    };
    const initial = await evaluate(
      page,
      `(${pageSource.trim()})(${JSON.stringify(rtcConfig)})`,
      { timeoutMs: 40000 },
    );
    if (options.verbose) {
      process.stderr.write(`[rtc] ORTC/DTLS 已建立，renegotiations=${initial.renegotiations}\n`);
    }

    const recordingConfig = {
      bindingName: BINDING_NAME,
      timesliceMs: options.chunkMs,
      videoBitsPerSecond: options.videoBitrate,
      audioBitsPerSecond: options.audioBitrate,
      audioGraceMs: options.audioGraceMs,
      startTimeoutMs: Math.round(options.startTimeout * 1000),
    };
    starting = true;
    const started = await evaluate(
      page,
      `window.__manyVidsRtc.startRecording(${JSON.stringify(recordingConfig)})`,
      { timeoutMs: Math.round(options.startTimeout * 1000) + 10000 },
    );
    starting = false;
    if (!started?.started) throw new Error('MediaRecorder 未能启动');

    if (options.stopOnStdinEof) {
      process.stdin.resume();
      process.stdin.once('end', () => requestStop('stdin-eof'));
      process.stdin.once('close', () => requestStop('stdin-eof'));
    }

    let polling = false;
    monitor = setInterval(async () => {
      if (polling) return;
      polling = true;
      try {
        const raw = await evaluate(
          page,
          `window.__manyVidsRtc?.getSnapshot ? JSON.stringify(window.__manyVidsRtc.getSnapshot()) : 'null'`,
          { timeoutMs: 5000 },
        );
        const snapshot = JSON.parse(raw);
        if (!snapshot) return;
        finalSnapshot = snapshot;
        const now = Date.now();
        if (options.duration > 0 && recordingStartedAt > 0 && now - recordingStartedAt >= options.duration * 1000) {
          requestStop('duration-reached');
        } else if (!recordingStartedAt && starting === false && now - startedAt > options.startTimeout * 1000) {
          requestStop('start-timeout');
        } else if (snapshot.closed && !stopReason) {
          requestStop('stream-closed');
        }
      } catch (error) {
        if (!stopReason) {
          writeError = writeError || error;
          requestStop('page-error');
        }
      } finally {
        polling = false;
      }
    }, 250);
  } catch (error) {
    if (!writeError) writeError = error;
    requestStop('fatal-error');
  }
  const startedAt = Date.now();

  // Wait until duration/signal/stream closed or a failure requests a stop.
  await stopPromise;
  if (monitor) clearInterval(monitor);

  if (page && !page.closed) {
    try {
      finalSnapshot = await evaluate(
        page,
        `window.__manyVidsRtc?.stopRecording ? window.__manyVidsRtc.stopRecording(${JSON.stringify(stopReason)}) : null`,
        { timeoutMs: 20000 },
      );
    } catch (error) {
      stopCallError = error;
    }
  }
  await sleep(100);
  await writeChain.catch((error) => { writeError = writeError || error; });

  if (page) page.close();
  if (chrome) {
    try { await chrome.close(); } catch { /* best effort */ }
  }
  process.removeListener('SIGINT', onSignal);
  process.removeListener('SIGTERM', onSignal);

  const pageErrors = finalSnapshot?.errors || [];
  const fatalReasons = new Set(['fatal-error', 'write-error', 'page-error', 'start-timeout']);
  const failed = !startedLogged || bytesSent === 0 || Boolean(writeError) || Boolean(stopCallError) ||
    fatalReasons.has(stopReason) || (stopReason === 'stream-closed' && !recordingStopped);
  if (!startedLogged) {
    process.stderr.write(`[record] 未能开始录制：${writeError?.message || pageErrors.at(-1) || 'no media'}\n`);
  } else {
    const finalBytes = finalSnapshot?.recording?.bytes ?? bytesSent;
    process.stderr.write(
      `[record] 结束：${bytesSent} bytes，${chunksSent} 个分块，原因=${stopReason || 'unknown'}，` +
      `MediaRecorder=${recordingStopped ? '已收尾' : '未确认收尾'}\n`,
    );
    if (options.verbose) {
      process.stderr.write(`[record] 页面统计=${JSON.stringify(finalSnapshot?.recording || null)}，最终字节=${finalBytes}\n`);
    }
  }
  if (writeError) process.stderr.write(`[record] 错误：${writeError.message}\n`);
  if (stopCallError) process.stderr.write(`[record] 停止调用失败：${stopCallError.message}\n`);
  if (pageErrors.length && options.verbose) {
    process.stderr.write(`[record] 页面错误：${JSON.stringify(pageErrors.slice(-5))}\n`);
  }
  process.exit(failed ? 1 : 0);
}

await main();
