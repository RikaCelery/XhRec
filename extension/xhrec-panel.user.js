// ==UserScript==
// @name         XhRec Control Panel
// @namespace    https://github.com/RikaCelery/XhRec
// @version      2.1.0
// @description  XhRec 2.x recording control panel for XHamsterLive, Chaturbate and ManyVids
// @author       RikaCelery
// @match        https://xhamsterlive.com/*
// @match        https://*.xhamsterlive.com/*
// @match        https://xham.live/*
// @match        https://*.xham.live/*
// @match        https://stripchat.com/*
// @match        https://*.stripchat.com/*
// @match        https://chaturbate.com/*
// @match        https://*.chaturbate.com/*
// @match        https://manyvids.com/*
// @match        https://*.manyvids.com/*
// @license      MIT
// @grant        GM_getValue
// @grant        GM_setValue
// @grant        GM_xmlhttpRequest
// @connect      localhost
// @connect      127.0.0.1
// @connect      *
// @run-at       document-end
// @downloadURL https://update.greasyfork.org/scripts/582444/XhRec%20Control%20Panel.user.js
// @updateURL https://update.greasyfork.org/scripts/582444/XhRec%20Control%20Panel.meta.js
// ==/UserScript==

(function () {
  "use strict";

  // ── server configuration ──────────────────────────────────────────
  // Reuse the old "host" key so existing installations keep their value.
  let rawHost = String(GM_getValue("host", "localhost:8090") || "localhost:8090");
  let apiToken = String(GM_getValue("apiToken", "") || "");

  function normalizeServer(value) {
    let v = String(value || "").trim();
    if (!v) return null;
    if (!/^https?:\/\//i.test(v)) v = "https://" + v;
    try {
      const u = new URL(v);
      if (u.protocol !== "https:" && u.protocol !== "http:") return null;
      return (u.origin + u.pathname).replace(/\/+$/, "");
    } catch (_) {
      return null;
    }
  }

  let SERVER = normalizeServer(rawHost) || "https://localhost:8090";

  const PLATFORM_LABELS = {
    xhamsterlive: "XHamsterLive",
    chaturbate: "Chaturbate",
    manyvids: "ManyVids"
  };

  function platformForHostname(hostname) {
    const host = String(hostname || "").toLowerCase();
    const on = suffix => host === suffix || host.endsWith("." + suffix);
    // XHamsterLive and StripChat share the same 2.x adapter and API platform id.
    if (on("xhamsterlive.com") || on("xham.live") || on("stripchat.com")) return "xhamsterlive";
    if (on("chaturbate.com")) return "chaturbate";
    if (on("manyvids.com")) return "manyvids";
    return null;
  }

  const HANDLE_RE = /^[A-Za-z0-9_.-]{1,80}$/;

  // Paths that look like a single model slug on XHamsterLive/StripChat but are site pages.
  const XHLIVE_RESERVED = new Set([
    "about", "api", "blog", "categories", "chat", "cookies-policy", "couples",
    "discover", "dmca", "favorites", "girls", "help", "login", "manifest.json",
    "men", "model", "models", "parental-control", "privacy", "register", "report",
    "robots.txt", "search", "signup", "sitemap.xml", "strips", "support", "tags",
    "terms", "trans", "watch-history"
  ]);

  // Top-level Chaturbate pages are not model rooms.
  const CHATURBATE_RESERVED = new Set([
    "about", "accounts", "affiliates", "api", "apps", "auth", "billing", "blog",
    "broadcast", "cam-models", "categories", "chat", "contest", "contact", "couples",
    "couples-cams", "dmca", "faq", "featured", "female", "female-cams", "girls",
    "help", "home", "login", "logout", "male-cams", "mobile", "new", "payments",
    "photos", "privacy", "register", "search", "signup", "support", "tags", "terms",
    "trans", "trans-cams", "videos", "voucher", "winners"
  ]);
  const CHATURBATE_ROOM_TABS = new Set(["about", "photos", "videos"]);

  function routeFromLocation() {
    let parts;
    try {
      parts = window.location.pathname.split("/").filter(Boolean)
        .map(p => decodeURIComponent(p));
    } catch (_) {
      return null;
    }
    const platform = platformForHostname(window.location.hostname);
    if (!platform) return null;

    if (platform === "manyvids") {
      // XhRec's ManyVids adapter room URL: /live/cam/<handle>/
      if (parts.length < 3 || parts[0].toLowerCase() !== "live" || parts[1].toLowerCase() !== "cam") return null;
      const candidate = parts[2];
      if (!HANDLE_RE.test(candidate)) return null;
      return { platform, slug: candidate };
    }

    if (platform === "chaturbate") {
      // Room page: /<username>/; optionally a profile tab such as /<username>/videos/.
      if (parts.length < 1 || parts.length > 2) return null;
      if (parts.length === 2 && !CHATURBATE_ROOM_TABS.has(parts[1].toLowerCase())) return null;
      const candidate = parts[0];
      if (!HANDLE_RE.test(candidate)) return null;
      if (CHATURBATE_RESERVED.has(candidate.toLowerCase())) return null;
      return { platform, slug: candidate };
    }

    // XHamsterLive / StripChat: room at /<username>, model page at /model/<username>.
    if (parts.length === 2 && parts[0].toLowerCase() === "model") parts = [parts[1]];
    if (parts.length !== 1) return null;
    const candidate = parts[0];
    if (!HANDLE_RE.test(candidate)) return null;
    if (XHLIVE_RESERVED.has(candidate.toLowerCase())) return null;
    return { platform, slug: candidate };
  }

  // ── style ─────────────────────────────────────────────────────────
  document.head.insertAdjacentHTML("beforeend", `
    <style>
      #xhrec-toggle {
        position: fixed; bottom: 20px; right: 20px; z-index: 2147483648;
        width: 38px; height: 38px; border-radius: 50%; border: none;
        background: #02ac4f; color: #fff; font-size: 18px; cursor: pointer;
        box-shadow: 0 2px 12px rgba(0,0,0,.35); line-height: 1;
      }
      #xhrec-panel {
        position: fixed; bottom: 68px; right: 20px; z-index: 2147483647;
        background: #1a1a2e; border-radius: 12px; padding: 12px;
        font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
        font-size: 12px; color: #eee; box-shadow: 0 4px 24px rgba(0,0,0,.55);
        display: flex; flex-direction: column; gap: 6px; min-width: 300px;
        transition: transform .25s, opacity .25s;
      }
      #xhrec-panel.xhrec-hidden { transform: translateY(20px); opacity: 0; pointer-events: none; }
      #xhrec-panel .xhrec-status {
        padding: 7px 10px; border-radius: 7px; font-weight: 600; text-align: center;
        background: #4caf50; font-size: 11px; transition: background .3s;
        word-break: break-word;
      }
      #xhrec-panel .xhrec-status.recording { background: #d32f2f; }
      #xhrec-panel .xhrec-status.failed { background: #b45309; }
      #xhrec-panel .xhrec-status.offline { background: #555; }
      #xhrec-panel .xhrec-row { display: flex; gap: 4px; }
      #xhrec-panel button {
        flex: 1; padding: 6px 2px; border: none; border-radius: 5px;
        background: #02ac4f; color: #fff; font-size: 11px; cursor: pointer;
        white-space: nowrap; transition: background .15s;
      }
      #xhrec-panel button:hover { filter: brightness(1.2); }
      #xhrec-panel button:disabled { background: #555; cursor: not-allowed; filter: none; }
      #xhrec-panel .xhrec-cfg { display: flex; gap: 4px; align-items: stretch; }
      #xhrec-panel .xhrec-fields { flex: 1; display: flex; flex-direction: column; gap: 4px; }
      #xhrec-panel .xhrec-cfg input {
        flex: 1; padding: 4px 6px; border: 1px solid #555; border-radius: 5px;
        background: #111; color: #eee; font-size: 11px; outline: none;
      }
      #xhrec-panel .xhrec-cfg input:focus { border-color: #02ac4f; }
      #xhrec-panel .xhrec-cfg button { flex: 0 0 auto; padding: 4px 8px; }
      #xhrec-panel .xhrec-toast {
        padding: 5px 10px; border-radius: 5px; color: #fff; font-size: 11px;
        text-align: center; word-break: break-word;
        animation: xhrec-fade-in .2s ease-out;
      }
      @keyframes xhrec-fade-in { from { opacity: 0; transform: translateY(-4px); } to { opacity: 1; transform: translateY(0); } }
      @keyframes xhrec-fade-out { from { opacity: 1; } to { opacity: 0; } }
    </style>
  `);

  // ── cached state ──────────────────────────────────────────────────
  let slug = null;
  let platform = null;
  let roomId = null;
  let quality = "";
  let visible = GM_getValue("visible", true) !== false;
  let busy = false;
  let refreshing = false;
  const actionButtons = [];

  // ── toast ─────────────────────────────────────────────────────────
  let toastTimer;
  function toast(msg, isError) {
    clearTimeout(toastTimer);
    const old = panel.querySelector(".xhrec-toast");
    if (old) old.remove();
    const el = document.createElement("div");
    el.className = "xhrec-toast";
    el.textContent = String(msg);
    el.style.background = isError ? "#d32f2f" : "#02ac4f";
    panel.insertBefore(el, panel.firstChild);
    toastTimer = setTimeout(() => {
      el.style.animation = "xhrec-fade-out .25s ease-out forwards";
      setTimeout(() => el.remove(), 250);
    }, 3000);
  }

  // ── HTTP via GM_xmlhttpRequest ────────────────────────────────────
  // XhRec does not send CORS headers, and the browser blocks cross-origin
  // fetches from the cam site. GM_xmlhttpRequest is not subject to CORS.
  class ApiError extends Error {
    constructor(status, body) {
      super(body || ("HTTP " + status));
      this.status = status;
    }
  }

  function apiGet(path, params) {
    let url = SERVER + path;
    if (params) {
      const qs = new URLSearchParams();
      for (const [key, value] of Object.entries(params)) {
        if (value !== undefined && value !== null) qs.set(key, String(value));
      }
      const text = qs.toString();
      if (text) url += "?" + text;
    }
    const headers = { Accept: "application/json, text/plain, */*" };
    if (apiToken) headers.Authorization = "Bearer " + apiToken;
    return new Promise((resolve, reject) => {
      GM_xmlhttpRequest({
        method: "GET",
        url,
        headers,
        timeout: 15000,
        rejectUnauthorized: false,
        onload: (res) => {
          if (res.status >= 200 && res.status < 300) {
            resolve(res.responseText || "");
          } else {
            reject(new ApiError(res.status, (res.responseText || "").trim().slice(0, 240)));
          }
        },
        onerror: () => reject(new Error("Network error — is XhRec running and reachable?")),
        ontimeout: () => reject(new Error("Request timed out")),
        onabort: () => reject(new Error("Request aborted"))
      });
    });
  }

  function errorText(e) {
    if (!e) return "Unknown error";
    if (e.status === 401) return "401 Unauthorized — check the API token";
    if (e.status != null) {
      return e.status + (e.message ? " — " + e.message : "");
    }
    return e.message || String(e);
  }

  function jsonGet(path, params) {
    return apiGet(path, params).then(text => JSON.parse(text));
  }

  // ── panel ─────────────────────────────────────────────────────────
  const toggleBtn = document.createElement("button");
  toggleBtn.id = "xhrec-toggle";
  toggleBtn.textContent = "✕";
  toggleBtn.title = "XhRec";

  const panel = document.createElement("div");
  panel.id = "xhrec-panel";
  panel.style.display = "none";

  const statusEl = document.createElement("div");
  statusEl.className = "xhrec-status";
  statusEl.textContent = "...";
  panel.appendChild(statusEl);

  function setStatus(text, cls) {
    statusEl.textContent = text;
    statusEl.classList.remove("recording", "failed", "offline");
    if (cls) statusEl.classList.add(cls);
    toggleBtn.style.background = cls === "recording" ? "#d32f2f" : cls === "offline" ? "#555" : "#02ac4f";
  }

  // ── server + token settings ───────────────────────────────────────
  const cfgRow = document.createElement("div");
  cfgRow.className = "xhrec-cfg";
  const fields = document.createElement("div");
  fields.className = "xhrec-fields";
  const hostInput = document.createElement("input");
  hostInput.type = "text";
  hostInput.value = rawHost;
  hostInput.placeholder = "https://localhost:8090";
  hostInput.title = "XhRec server address";
  const tokenInput = document.createElement("input");
  tokenInput.type = "password";
  tokenInput.value = apiToken;
  tokenInput.placeholder = "API token (optional)";
  tokenInput.title = "XHREC_API_TOKEN";
  tokenInput.autocomplete = "off";
  fields.appendChild(hostInput);
  fields.appendChild(tokenInput);
  const saveBtn = document.createElement("button");
  saveBtn.textContent = "Save";
  saveBtn.addEventListener("click", () => {
    const next = normalizeServer(hostInput.value);
    if (!next) {
      toast("Enter a valid http(s) URL", true);
      return;
    }
    rawHost = hostInput.value.trim();
    SERVER = next;
    apiToken = tokenInput.value.trim();
    GM_setValue("host", rawHost);
    GM_setValue("apiToken", apiToken);
    roomId = null;
    quality = "";
    toast("Saved");
    refreshStatus();
  });
  cfgRow.appendChild(fields);
  cfgRow.appendChild(saveBtn);
  panel.appendChild(cfgRow);

  function mkRow(labels, handlers) {
    const row = document.createElement("div");
    row.className = "xhrec-row";
    labels.forEach((label, i) => {
      const b = document.createElement("button");
      b.type = "button";
      b.textContent = label;
      actionButtons.push(b);
      b.addEventListener("click", handlers[i]);
      row.appendChild(b);
    });
    return row;
  }

  function locked(fn) {
    return async () => {
      if (busy) return;
      busy = true;
      actionButtons.forEach(b => { b.disabled = true; });
      try {
        await fn();
      } catch (e) {
        toast(errorText(e), true);
      } finally {
        busy = false;
        actionButtons.forEach(b => { b.disabled = false; });
        setTimeout(refreshStatus, 250);
      }
    };
  }

  function requireRoom() {
    if (roomId == null) throw new Error("Room not tracked");
    return roomId;
  }

  // ── latest API actions ────────────────────────────────────────────
  async function actRemove() {
    const id = requireRoom();
    await apiGet("/api/v2/remove", { id });
    roomId = null;
    toast("Removed");
  }
  async function actActivate() {
    await apiGet("/api/v2/activate", { id: requireRoom() });
    toast("Activated");
  }
  async function actDeactivate() {
    await apiGet("/api/v2/deactivate", { id: requireRoom() });
    toast("Deactivated");
  }
  async function actQuality(q) {
    await apiGet("/api/v2/quality", { id: requireRoom(), q });
    quality = q;
    toast("Quality: " + q);
  }
  async function actSend(active) {
    const name = slug;
    const targetPlatform = platform;
    if (!name || !targetPlatform) return;
    const text = await apiGet("/api/v2/add", {
      platform: targetPlatform,
      name,
      active: active ? "true" : "false"
    });
    const newId = /^\d+$/.test(text.trim()) ? text.trim() : null;
    toast(active
      ? (newId ? "Added active: #" + newId : "Added active")
      : (newId ? "Added inactive: #" + newId : "Added inactive"));
  }

  panel.appendChild(mkRow(["Send (inactive)", "Send (active)"], [
    locked(() => actSend(false)),
    locked(() => actSend(true))
  ]));
  panel.appendChild(mkRow(["Remove", "Activate", "Deactivate"], [
    locked(actRemove),
    locked(actActivate),
    locked(actDeactivate)
  ]));
  panel.appendChild(mkRow(["Q:highest", "Q:1080p60", "Q:720p60", "Q:720p"], [
    locked(() => actQuality("highest")),
    locked(() => actQuality("1080p60")),
    locked(() => actQuality("720p60")),
    locked(() => actQuality("720p"))
  ]));
  panel.appendChild(mkRow(["Q:540p", "Q:480p", "Q:240p", "Q:160p"], [
    locked(() => actQuality("540p")),
    locked(() => actQuality("480p")),
    locked(() => actQuality("240p")),
    locked(() => actQuality("160p"))
  ]));

  document.body.appendChild(toggleBtn);
  document.body.appendChild(panel);

  // ── route + visibility (supports SPA navigation) ──────────────────
  function renderVisibility() {
    const hasRoom = slug != null;
    toggleBtn.style.display = hasRoom ? "" : "none";
    panel.style.display = hasRoom ? "flex" : "none";
    panel.classList.toggle("xhrec-hidden", !visible);
    toggleBtn.textContent = visible ? "✕" : "⏺";
    if (hasRoom) toggleBtn.title = "XhRec — " + (PLATFORM_LABELS[platform] || platform) + " / " + slug;
  }

  function syncRoute() {
    const next = routeFromLocation();
    const nextSlug = next ? next.slug : null;
    const nextPlatform = next ? next.platform : null;
    if (nextSlug !== slug || nextPlatform !== platform) {
      slug = nextSlug;
      platform = nextPlatform;
      roomId = null;
      quality = "";
      if (slug != null) {
        setStatus("...", null);
      }
    }
    renderVisibility();
    return next;
  }

  toggleBtn.addEventListener("click", () => {
    visible = !visible;
    GM_setValue("visible", visible);
    renderVisibility();
  });
  document.addEventListener("keydown", e => {
    if (e.key === "Escape" && visible && slug != null) {
      visible = false;
      GM_setValue("visible", visible);
      renderVisibility();
    }
  });
  window.addEventListener("popstate", syncRoute);
  window.addEventListener("hashchange", syncRoute);

  // ── status from /dashboard (rooms + sessions + transfer metrics) ──
  async function refreshStatus() {
    if (refreshing) return;
    const current = syncRoute();
    if (current == null) return;
    refreshing = true;
    try {
      const d = await jsonGet("/dashboard");
      if (!slug || !platform || slug !== current.slug || platform !== current.platform) return;
      const wanted = current.slug.toLowerCase();
      const wantedPlatform = current.platform;
      const room = (d.rooms || []).find(r =>
        r.platform === wantedPlatform &&
        (String(r.name || "").toLowerCase() === wanted ||
          String(r.nativeId || "").toLowerCase() === wanted)
      );
      if (!room) {
        roomId = null;
        quality = "";
        setStatus(current.slug + " — not tracked", null);
        statusEl.title = (PLATFORM_LABELS[wantedPlatform] || wantedPlatform) + " · " + current.slug;
        return;
      }
      roomId = room.id;
      const session = (d.sessions || []).find(s => s.roomId === roomId);
      quality = (session && session.quality) || room.quality || "";
      const state = (session && session.state) || (room.armed ? "Armed" : "Disabled");
      const live = room.status || (session && session.status) || "unknown";
      const metrics = Object.values(d.statuses || {}).find(v => v && v.id === roomId);
      const pay = session && session.payment;

      let text;
      let cls = null;
      if (state === "Recording") {
        cls = "recording";
        text = "⏺ REC";
        if (metrics && metrics.bytesWrite != null) text += " " + fmtBytes(metrics.bytesWrite);
        if (quality) text += " [" + quality + "]";
        if (metrics && metrics.total > 0) text += " | " + (metrics.success || 0) + "/" + metrics.total + " seg";
        const running = metrics && metrics.running ? Object.keys(metrics.running).length : 0;
        if (running > 0) text += " | " + running + "⇣";
      } else if (state === "Preparing" || state === "Stopping") {
        cls = "recording";
        text = "◌ " + state + " — " + live;
      } else if (state === "Failed") {
        cls = "failed";
        text = "⚠ Failed — " + String((session && session.error) || "see XhRec");
      } else if (room.armed) {
        text = "◉ Armed — " + live + (quality ? " [" + quality + "]" : "");
      } else {
        text = "◌ Disabled — " + live;
      }
      if (pay && pay.needsReview) text += " · ⚠ payment needs review";
      if (text.length > 140) text = text.slice(0, 137) + "...";
      setStatus(text, cls);

      const tips = [];
      if (session && session.error) tips.push("Error: " + session.error);
      if (pay) {
        tips.push("Payment: " + (pay.state || "unknown") +
          (pay.operationId ? " (" + pay.operationId + ")" : "") +
          (pay.reasonCode ? " — " + pay.reasonCode : ""));
      }
      if (d.spend) {
        tips.push("24h tokens: " + (d.spend.spent24h || 0) +
          (d.spend.cap ? " / " + d.spend.cap : " / unlimited") +
          (d.spend.unsettled ? " · unsettled " + d.spend.unsettled : ""));
      }
      statusEl.title = [(PLATFORM_LABELS[wantedPlatform] || wantedPlatform) + " · " + current.slug, ...tips].join("\n");
    } catch (e) {
      setStatus("offline — " + errorText(e), "offline");
      statusEl.title = SERVER;
    } finally {
      refreshing = false;
    }
  }

  function fmtBytes(n) {
    if (n == null) return "0 B";
    if (n >= 1e9) return (n / 1e9).toFixed(1) + " GB";
    if (n >= 1e6) return (n / 1e6).toFixed(1) + " MB";
    if (n >= 1e3) return (n / 1e3).toFixed(1) + " KB";
    return n + " B";
  }

  syncRoute();
  refreshStatus();
  setInterval(refreshStatus, 1000);
})();
