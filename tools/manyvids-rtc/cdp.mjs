// Small Chrome DevTools Protocol driver. Everything uses Node.js built-ins
// (Node >= 22): child_process, fetch, WebSocket, fs.

import { spawn, execFileSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';

export const CHROME_USER_AGENT =
  'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 ' +
  '(KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36';

export const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

export function findChromeBinary(explicit) {
  if (explicit) {
    if (!existsSync(explicit)) throw new Error(`Chrome 可执行文件不存在: ${explicit}`);
    return explicit;
  }
  const candidates = [];
  if (process.env.CHROME_PATH) candidates.push(process.env.CHROME_PATH);
  if (process.platform === 'darwin') {
    candidates.push(
      '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
      '/Applications/Chromium.app/Contents/MacOS/Chromium',
      '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge',
      '/Applications/Brave Browser.app/Contents/MacOS/Brave Browser',
    );
  } else if (process.platform === 'win32') {
    const roots = [process.env.PROGRAMFILES, process.env['PROGRAMFILES(X86)'], process.env.LOCALAPPDATA].filter(Boolean);
    for (const root of roots) {
      candidates.push(
        path.join(root, 'Google/Chrome/Application/chrome.exe'),
        path.join(root, 'Chromium/Application/chrome.exe'),
        path.join(root, 'Microsoft/Edge/Application/msedge.exe'),
      );
    }
  } else {
    for (const name of ['google-chrome', 'google-chrome-stable', 'chromium', 'chromium-browser', 'microsoft-edge']) {
      try {
        const found = execFileSync('which', [name], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim();
        if (found) candidates.push(found);
      } catch {
        // Try the next name.
      }
    }
  }
  for (const candidate of candidates) {
    if (candidate && existsSync(candidate)) return candidate;
  }
  throw new Error('找不到 Chrome/Chromium。请用 --chrome <path> 或环境变量 CHROME_PATH 指定可执行文件');
}

/** Launch an isolated Chrome with an ephemeral profile and a random DevTools port. */
export async function launchChrome({
  binary = findChromeBinary(),
  headless = true,
  noSandbox = true,
  timeoutMs = 25000,
  extraArgs = [],
} = {}) {
  const profileDir = await fs.mkdtemp(path.join(os.tmpdir(), 'manyvids-agora-chrome-'));
  const args = [
    '--remote-debugging-port=0',
    '--remote-allow-origins=*',
    `--user-data-dir=${profileDir}`,
    '--no-first-run',
    '--no-default-browser-check',
    '--disable-background-networking',
    '--disable-component-update',
    '--disable-sync',
    '--disable-extensions',
    '--disable-crash-reporter',
    '--disable-breakpad',
    '--disable-gpu',
    '--mute-audio',
    '--autoplay-policy=no-user-gesture-required',
    '--window-size=1600,1000',
    'about:blank',
  ];
  if (headless) args.unshift('--headless=new');
  if (noSandbox) args.unshift('--no-sandbox');
  args.push(...extraArgs);

  const child = spawn(binary, args, { stdio: ['ignore', 'ignore', 'pipe'] });
  let stderrTail = '';
  child.stderr.on('data', (chunk) => {
    stderrTail = (stderrTail + chunk.toString()).slice(-16000);
  });
  let spawnError = null;
  let exited = false;
  let exitInfo = null;
  const exitPromise = new Promise((resolve) => {
    child.once('exit', (code, signal) => {
      exited = true;
      exitInfo = { code, signal };
      resolve(exitInfo);
    });
  });
  child.once('error', (error) => {
    spawnError = error;
  });

  const portFile = path.join(profileDir, 'DevToolsActivePort');
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (spawnError) {
      await fs.rm(profileDir, { recursive: true, force: true }).catch(() => {});
      throw new Error(`Chrome 启动失败: ${spawnError.message}`);
    }
    if (exited) {
      await fs.rm(profileDir, { recursive: true, force: true }).catch(() => {});
      throw new Error(`Chrome 在启动阶段退出 (${JSON.stringify(exitInfo)}): ${stderrTail.split('\n').slice(-8).join('\n')}`);
    }
    try {
      const text = await fs.readFile(portFile, 'utf8');
      const [portText, browserWsPath] = text.trim().split(/\r?\n/);
      const port = Number(portText);
      if (Number.isInteger(port) && port > 0 && browserWsPath) {
        return {
          child,
          port,
          browserWsPath,
          profileDir,
          exitPromise,
          getStderr: () => stderrTail,
          async close() {
            await closeChromeInstance({ child, port, browserWsPath, exitPromise, profileDir });
          },
        };
      }
    } catch {
      // DevToolsActivePort is not ready yet.
    }
    await sleep(100);
  }
  child.kill('SIGKILL');
  await Promise.race([exitPromise, sleep(1500)]);
  await fs.rm(profileDir, { recursive: true, force: true }).catch(() => {});
  throw new Error(`等待 Chrome DevTools 端口超时: ${stderrTail.split('\n').slice(-8).join('\n')}`);
}

async function closeChromeInstance({ child, port, browserWsPath, exitPromise, profileDir }) {
  // Browser.close lets Chrome flush its profile and terminate its helper processes.
  try {
    const ws = new WebSocket(`ws://127.0.0.1:${port}${browserWsPath}`);
    await Promise.race([
      new Promise((resolve, reject) => {
        ws.addEventListener('open', resolve, { once: true });
        ws.addEventListener('error', reject, { once: true });
      }),
      sleep(1500).then(() => {
        throw new Error('browser WebSocket open timeout');
      }),
    ]);
    ws.send(JSON.stringify({ id: 1, method: 'Browser.close' }));
    await Promise.race([exitPromise, sleep(2500)]);
    ws.close();
  } catch {
    // Fall through to signal handling.
  }
  if (child.exitCode === null && child.signalCode === null) {
    child.kill('SIGTERM');
    await Promise.race([exitPromise, sleep(2000)]);
  }
  if (child.exitCode === null && child.signalCode === null) {
    child.kill('SIGKILL');
    await Promise.race([exitPromise, sleep(1000)]);
  }
  await fs.rm(profileDir, { recursive: true, force: true }).catch(() => {});
}

export async function openPage({ port, url = 'about:blank', timeoutMs = 30000 } = {}) {
  const response = await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(url)}`, { method: 'PUT' });
  if (!response.ok) throw new Error(`创建 Chrome 标签页失败: HTTP ${response.status}`);
  const target = await response.json();
  return connectToTarget(target, port);
}

export async function attachPage(targetId, { port } = {}) {
  const targets = await fetch(`http://127.0.0.1:${port}/json/list`).then((r) => r.json());
  const target = targets.find((t) => t.id === targetId || t.url === targetId);
  if (!target) throw new Error(`找不到 Chrome 标签页: ${targetId}`);
  return connectToTarget(target, port);
}

async function connectToTarget(target, port) {
  const ws = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise((resolve, reject) => {
    ws.addEventListener('open', resolve, { once: true });
    ws.addEventListener('error', () => reject(new Error('连接 Chrome DevTools WebSocket 失败')), { once: true });
  });
  let nextId = 1;
  const pending = new Map();
  const handlers = new Set();
  let closed = false;
  ws.addEventListener('message', (event) => {
    let message;
    try {
      message = JSON.parse(event.data);
    } catch {
      return;
    }
    if (message.id) {
      const entry = pending.get(message.id);
      if (!entry) return;
      pending.delete(message.id);
      if (entry.timer) clearTimeout(entry.timer);
      if (message.error) entry.reject(new Error(`${entry.method}: ${JSON.stringify(message.error)}`));
      else entry.resolve(message.result);
      return;
    }
    for (const handler of handlers) {
      try {
        handler(message);
      } catch {
        // A listener error must not break delivery of subsequent CDP events.
      }
    }
  });
  ws.addEventListener('close', () => {
    closed = true;
    for (const entry of pending.values()) {
      if (entry.timer) clearTimeout(entry.timer);
      entry.reject(new Error(`Chrome DevTools 连接已关闭: ${entry.method}`));
    }
    pending.clear();
  });

  function send(method, params = {}, { timeoutMs = 30000 } = {}) {
    if (closed) return Promise.reject(new Error(`Chrome DevTools 连接已关闭: ${method}`));
    const id = nextId++;
    return new Promise((resolve, reject) => {
      const entry = { resolve, reject, method, timer: null };
      if (timeoutMs > 0) {
        entry.timer = setTimeout(() => {
          pending.delete(id);
          reject(new Error(`CDP 调用超时 ${Math.round(timeoutMs / 1000)}s: ${method}`));
        }, timeoutMs);
      }
      pending.set(id, entry);
      ws.send(JSON.stringify({ id, method, params }));
    });
  }

  function onEvent(handler) {
    handlers.add(handler);
    return () => handlers.delete(handler);
  }

  function close() {
    try {
      ws.close();
    } catch {
      // Ignore an already closed socket.
    }
  }

  await send('Page.enable');
  await send('Runtime.enable');
  await send('Network.enable');
  return { target, ws, send, onEvent, close, port, get closed() { return closed; } };
}

export async function evaluate(page, expression, {
  awaitPromise = true,
  returnByValue = true,
  timeoutMs = 30000,
  userGesture = false,
} = {}) {
  const result = await page.send('Runtime.evaluate', {
    expression,
    awaitPromise,
    returnByValue,
    userGesture,
  }, { timeoutMs });
  if (result.exceptionDetails) {
    const details = result.exceptionDetails;
    const description = details.exception?.description || details.text || 'unknown error';
    throw new Error(`页面脚本执行失败: ${description.slice(0, 2000)}`);
  }
  return result.result?.value;
}
