// Extract ManyVids' public-guest Agora meeting information from the live room HTML.
// The page's Next.js RSC payload is served either as plain JSON-like text or with
// escaped quotes (`\"`), so the parser accepts both forms for the meetingInfo object.

const USER_AGENT =
  'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 ' +
  '(KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36';

export function normalizeRoomUrl(input) {
  const text = String(input || '').trim();
  if (!text) throw new Error('缺少 ManyVids 直播地址或主播 handle');
  let url;
  if (/^[A-Za-z0-9_.-]+$/.test(text)) {
    url = new URL(`https://www.manyvids.com/live/cam/${text}`);
  } else {
    try {
      url = new URL(text);
    } catch {
      throw new Error(`无法解析 ManyVids 直播地址: ${input}`);
    }
  }
  if (url.protocol !== 'https:' || url.hostname !== 'www.manyvids.com') {
    throw new Error('只支持 https://www.manyvids.com/live/cam/<handle> 形式的 ManyVids 直播地址');
  }
  if (!/^\/live\/cam\/[A-Za-z0-9_.-]+\/?$/.test(url.pathname)) {
    throw new Error('地址必须指向 https://www.manyvids.com/live/cam/<handle>');
  }
  url.search = '';
  url.hash = '';
  if (!url.pathname.endsWith('/')) url.pathname += '/';
  return url.href;
}

export function extractMeetingInfo(html) {
  if (typeof html !== 'string' || !html) throw new Error('ManyVids 页面 HTML 为空');
  const marker = html.indexOf('meetingInfo');
  if (marker < 0) {
    throw new Error('页面中没有 meetingInfo；直播间可能未开播，或页面被风控/地区限制拦截');
  }
  // Replace only the escaped representation in the bounded region. Other RSC escapes
  // outside this object cannot affect the value we parse here.
  const region = html.slice(marker, marker + 8192).replaceAll('\\"', '"');
  const keyEnd = 'meetingInfo'.length;
  let cursor = keyEnd;
  // In the escaped RSC payload the key is \"meetingInfo\":{...}; after unescaping
  // there is a closing quote between the word and the colon.
  if (region[cursor] === '"') cursor++;
  while (/\s/.test(region[cursor] || '')) cursor++;
  if (region[cursor] !== ':') throw new Error('meetingInfo 字段格式异常');
  cursor++;
  while (/\s/.test(region[cursor] || '')) cursor++;
  if (region[cursor] !== '{') throw new Error('meetingInfo 对象格式异常');
  const start = cursor;
  let depth = 0;
  let inString = false;
  let escaped = false;
  let end = -1;
  for (let i = start; i < region.length; i++) {
    const ch = region[i];
    if (inString) {
      if (escaped) escaped = false;
      else if (ch === '\\') escaped = true;
      else if (ch === '"') inString = false;
      continue;
    }
    if (ch === '"') inString = true;
    else if (ch === '{') depth++;
    else if (ch === '}') {
      depth--;
      if (depth === 0) {
        end = i;
        break;
      }
    }
  }
  if (end < 0) throw new Error('meetingInfo 对象未闭合');
  let info;
  try {
    info = JSON.parse(region.slice(start, end + 1));
  } catch (error) {
    throw new Error(`meetingInfo JSON 解析失败: ${error.message}`);
  }
  if (typeof info.channelId !== 'string' || !info.channelId) {
    throw new Error('meetingInfo 缺少 channelId');
  }
  if (typeof info.rtc !== 'string' || !info.rtc) {
    throw new Error('meetingInfo 缺少 RTC token');
  }
  if (!Number.isFinite(info.uid) || info.uid <= 0) {
    throw new Error('meetingInfo 缺少有效 uid');
  }
  if (info.isHost !== false) {
    throw new Error('只支持访客观看令牌（meetingInfo.isHost=false），不会使用主播令牌');
  }
  return {
    isHost: info.isHost,
    isMobile: Boolean(info.isMobile),
    channelId: info.channelId,
    rtc: info.rtc,
    uid: info.uid,
    expires: Number(info.expires || 0),
  };
}

export async function fetchMeetingInfo(roomUrl, {
  retries = 2,
  timeoutMs = 20000,
  fetchImpl = fetch,
} = {}) {
  const url = normalizeRoomUrl(roomUrl);
  let lastError;
  for (let attempt = 0; attempt <= retries; attempt++) {
    try {
      const response = await fetchImpl(url, {
        headers: {
          'user-agent': USER_AGENT,
          'accept': 'text/html,application/xhtml+xml',
          'accept-language': 'en-US,en;q=0.9',
          'cache-control': 'no-cache',
        },
        signal: AbortSignal.timeout(timeoutMs),
        redirect: 'follow',
      });
      if (!response.ok) {
        throw new Error(`ManyVids 页面请求返回 HTTP ${response.status}`);
      }
      const html = await response.text();
      return { ...extractMeetingInfo(html), roomUrl: url };
    } catch (error) {
      lastError = error;
      if (attempt < retries) {
        await new Promise((resolve) => setTimeout(resolve, 800 * 2 ** attempt));
      }
    }
  }
  const detail = lastError?.name === 'TimeoutError' ? '请求超时' : (lastError?.message || String(lastError));
  throw new Error(`获取 ManyVids 访客 RTC 信息失败: ${detail}`);
}
