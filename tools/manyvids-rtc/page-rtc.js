// Agora gateway / ORTC receiver implemented without loading Agora's JS SDK.
// Runs in a Chrome page; uses only the browser's native WebSocket and WebRTC APIs.
async function startManyVidsRtc(config) {
  const t0 = Date.now();
  const events = [];
  const state = {
    phase: 'init',
    events,
    errors: [],
    pc: null,
    ws: null,
    localOffer: null,
    remoteOrtc: null,
    remoteSdp: null,
    tracks: {},
    receivers: [],
    published: {},
    subscriptions: {},
    renegotiations: 0,
    recording: null,
    closed: false,
  };
  window.__manyVidsRtc = state;
  const note = (type, data = {}) => {
    events.push({ t: Date.now() - t0, type, ...data });
    if (events.length > 500) events.shift();
  };
  const randomHex = (length) => {
    const bytes = new Uint8Array(Math.ceil(length / 2));
    crypto.getRandomValues(bytes);
    return [...bytes].map((b) => b.toString(16).padStart(2, '0')).join('').slice(0, length);
  };
  const emptyCaps = () => ({ audioCodecs: [], audioExtensions: [], videoCodecs: [], videoExtensions: [] });

  function splitSections(sdp) {
    const sections = [];
    let current = null;
    for (const line of sdp.split(/\r?\n/)) {
      if (line.startsWith('m=')) {
        current = { media: line.split(' ')[0].slice(2), lines: [line] };
        sections.push(current);
      } else if (current) current.lines.push(line);
    }
    return sections;
  }

  function parseOfferCapabilities(sdp) {
    const caps = emptyCaps();
    for (const section of splitSections(sdp)) {
      const kind = section.media;
      if (kind !== 'video' && kind !== 'audio') continue;
      const payloadTypes = section.lines[0].split(' ').slice(3);
      const maps = new Map();
      const fmtps = new Map();
      const feedback = new Map();
      const extmaps = [];
      for (const line of section.lines) {
        let m;
        if ((m = /^a=rtpmap:(\d+) ([^/]+)\/(\d+)(?:\/(\d+))?/.exec(line))) {
          maps.set(m[1], { name: m[2], clock: Number(m[3]), channels: m[4] ? Number(m[4]) : null });
        } else if ((m = /^a=fmtp:(\d+) (.*)$/.exec(line))) {
          const params = {};
          for (const item of m[2].split(';')) {
            const idx = item.indexOf('=');
            if (idx < 0) params[item.trim()] = null;
            else params[item.slice(0, idx).trim()] = item.slice(idx + 1).trim();
          }
          fmtps.set(m[1], params);
        } else if ((m = /^a=rtcp-fb:(\d+|\*) (.+)$/.exec(line))) {
          if (!feedback.has(m[1])) feedback.set(m[1], []);
          const parts = m[2].trim().split(/\s+/);
          feedback.get(m[1]).push(parts.length > 1 ? { type: parts[0], parameter: parts[1] } : { type: parts[0] });
        } else if ((m = /^a=extmap:(\d+)(?: [^ ]+)? ([^ ]+)$/.exec(line))) {
          extmaps.push({ entry: Number(m[1]), extensionName: m[2] });
        }
      }
      for (const pt of payloadTypes) {
        const map = maps.get(pt);
        if (!map) continue;
        if (map.name.toLowerCase() === 'rtx') continue;
        const codec = {
          payloadType: Number(pt),
          rtpMap: { encodingName: map.name, clockRate: map.clock },
          rtcpFeedbacks: [...(feedback.get(pt) || []), ...(feedback.get('*') || [])],
        };
        if (map.channels && map.channels > 1) codec.rtpMap.encodingParameters = map.channels;
        if (fmtps.has(pt)) codec.fmtp = { parameters: fmtps.get(pt) };
        if (kind === 'video') caps.videoCodecs.push(codec);
        else caps.audioCodecs.push(codec);
      }
      if (kind === 'video') caps.videoExtensions = extmaps;
      else caps.audioExtensions = extmaps;
    }
    return caps;
  }

  function extractLocalParameters(sdp) {
    const iceUfrag = /^a=ice-ufrag:(.+)$/m.exec(sdp)?.[1]?.trim();
    const icePwd = /^a=ice-pwd:(.+)$/m.exec(sdp)?.[1]?.trim();
    const m = /^a=fingerprint:(\S+) (.+)$/m.exec(sdp);
    if (!iceUfrag || !icePwd || !m) throw new Error('local offer missing ICE/DTLS parameters');
    return {
      iceParameters: { iceUfrag, icePwd },
      dtlsParameters: { fingerprints: [{ hashFunction: m[1], fingerprint: m[2].trim() }] },
    };
  }

  function normalizeRtpCapabilities(raw) {
    if (!raw) return { send: emptyCaps(), recv: emptyCaps() };
    const sendrecv = raw.sendrecv;
    if (!sendrecv) return { send: raw.send || emptyCaps(), recv: raw.recv || emptyCaps() };
    const merge = (a) => {
      if (!a) return sendrecv;
      return {
        audioCodecs: [...a.audioCodecs, ...sendrecv.audioCodecs],
        videoCodecs: [...a.videoCodecs, ...sendrecv.videoCodecs],
        audioExtensions: [...a.audioExtensions, ...sendrecv.audioExtensions],
        videoExtensions: [...a.videoExtensions, ...sendrecv.videoExtensions],
      };
    };
    return { send: merge(raw.send), recv: merge(raw.recv) };
  }

  function codecLineParams(params) {
    if (!params) return '';
    return Object.entries(params).map(([key, value]) => value === null || value === undefined ? key : `${key}=${value}`).join(';');
  }

  function buildRemoteSdp(ortc, { offer = false, ssrcs = {}, cname = '' } = {}) {
    const fpObj = ortc.dtlsParameters?.fingerprints?.[0];
    if (!fpObj) throw new Error('gateway ORTC missing DTLS fingerprint');
    const candidates = ortc.iceParameters?.candidates || [];
    const setup = ortc.dtlsParameters.role === 'client' ? 'active' : ortc.dtlsParameters.role === 'server' ? 'passive' : 'actpass';
    const remoteCaps = normalizeRtpCapabilities(ortc.rtpCapabilities).send;
    const lines = [
      'v=0',
      'o=- 0 0 IN IP4 127.0.0.1',
      's=AgoraGateway',
      't=0 0',
      'a=group:BUNDLE 0 1',
      'a=msid-semantic:WMS',
      'a=ice-lite',
      `a=fingerprint:${fpObj.hashFunction || 'sha-256'} ${fpObj.fingerprint}`,
      `a=setup:${setup}`,
    ];
    for (const [kind, mid] of [['video', 0], ['audio', 1]]) {
      const codecs = kind === 'video' ? remoteCaps.videoCodecs : remoteCaps.audioCodecs;
      const extensions = kind === 'video' ? remoteCaps.videoExtensions : remoteCaps.audioExtensions;
      lines.push(`m=${kind} 9 UDP/TLS/RTP/SAVPF ${codecs.map((c) => c.payloadType).join(' ')}`);
      lines.push('c=IN IP4 127.0.0.1');
      lines.push('a=rtcp:9 IN IP4 0.0.0.0');
      lines.push(`a=ice-ufrag:${ortc.iceParameters.iceUfrag}`);
      lines.push(`a=ice-pwd:${ortc.iceParameters.icePwd}`);
      for (const candidate of candidates) {
        lines.push(`a=candidate:${candidate.foundation || 'udpcandidate'} 1 ${candidate.protocol || 'udp'} ${candidate.priority} ${candidate.ip} ${candidate.port} typ ${candidate.type || 'host'}`);
      }
      lines.push(`a=fingerprint:${fpObj.hashFunction || 'sha-256'} ${fpObj.fingerprint}`);
      lines.push(`a=setup:${setup}`);
      lines.push(`a=mid:${mid}`);
      for (const ext of extensions) lines.push(`a=extmap:${ext.entry} ${ext.extensionName}`);
      for (const codec of codecs) {
        const pt = codec.payloadType;
        const map = codec.rtpMap;
        let rtpmap = `${pt} ${map.encodingName}/${map.clockRate}`;
        if (map.encodingParameters && map.encodingParameters > 1) rtpmap += `/${map.encodingParameters}`;
        lines.push(`a=rtpmap:${rtpmap}`);
        if (codec.fmtp?.parameters && Object.keys(codec.fmtp.parameters).length) {
          lines.push(`a=fmtp:${pt} ${codecLineParams(codec.fmtp.parameters)}`);
        }
        for (const fb of codec.rtcpFeedbacks || []) {
          lines.push(`a=rtcp-fb:${pt} ${fb.type}${fb.parameter ? ` ${fb.parameter}` : ''}`);
        }
      }
      lines.push('a=sendonly');
      const ssrc = offer ? ssrcs[kind] : null;
      if (ssrc !== undefined && ssrc !== null) {
        const label = `track-${randomHex(8)}`;
        lines.push(`a=ssrc:${ssrc.ssrcId} label:${label}`);
        lines.push(`a=ssrc:${ssrc.ssrcId} mslabel:${ssrc.uid}`);
        lines.push(`a=ssrc:${ssrc.ssrcId} msid:${ssrc.uid} ${label}`);
        lines.push(`a=ssrc:${ssrc.ssrcId} cname:${cname}`);
      }
      lines.push('a=rtcp-mux');
      lines.push('a=rtcp-rsize');
    }
    return lines.join('\r\n') + '\r\n';
  }

  function chooseApBuffer(apResponse) {
    const buffers = (apResponse.response_body || []).map((x) => x.buffer).filter(Boolean);
    return buffers.find((b) => b.flag === 4096)
      || buffers.find((b) => (b.edges_services || []).some((e) => e.port !== 443));
  }

  function openWebSocket(urls) {
    return new Promise((resolve, reject) => {
      let index = 0;
      const tryNext = () => {
        if (index >= urls.length) return reject(new Error('all gateway websocket URLs failed'));
        const url = urls[index++];
        const ws = new WebSocket(url);
        let opened = false;
        let settled = false;
        const timer = setTimeout(() => {
          if (opened || settled) return;
          settled = true;
          try { ws.close(); } catch { /* ignore */ }
          tryNext();
        }, 5000);
        ws.onopen = () => { opened = true; clearTimeout(timer); note('ws-open', { url }); resolve(ws); };
        ws.onerror = () => {
          if (opened || settled) return;
          settled = true;
          clearTimeout(timer);
          tryNext();
        };
        ws.onclose = (e) => {
          if (!opened) {
            if (!settled) { settled = true; clearTimeout(timer); tryNext(); }
            return;
          }
          note('ws-close', { code: e.code, reason: e.reason });
          state.closed = true;
          state.errors.push(`gateway websocket closed: ${e.code} ${e.reason}`);
        };
      };
      tryNext();
    });
  }

  try {
    state.phase = 'creating-offer';
    const pc = new RTCPeerConnection({ iceServers: [] });
    state.pc = pc;
    pc.ontrack = (event) => {
      const track = event.track;
      state.tracks[track.kind] = track;
      note('ontrack', { kind: track.kind, id: track.id, streams: event.streams.map((s) => s.id), muted: track.muted });
      // A receiver's frames feed MediaRecorder reliably only after the track has
      // an active sink. Keep a tiny muted <video> and an <audio> element alive.
      state.sinks = state.sinks || {};
      try {
        state.sinks[track.kind]?.remove();
        const sink = document.createElement(track.kind === 'video' ? 'video' : 'audio');
        sink.autoplay = true;
        sink.playsInline = true;
        sink.muted = track.kind === 'video';
        sink.srcObject = new MediaStream([track]);
        if (track.kind === 'video') {
          sink.style.cssText = 'position:fixed;left:0;bottom:0;width:2px;height:2px;opacity:0.01;pointer-events:none;';
        }
        document.documentElement.appendChild(sink);
        state.sinks[track.kind] = sink;
        sink.play().catch((error) => note('sink-play-error', { kind: track.kind, message: String(error) }));
      } catch (error) {
        note('sink-error', { kind: track.kind, message: String(error) });
      }
    };
    pc.oniceconnectionstatechange = () => note('ice-state', { state: pc.iceConnectionState });
    pc.onconnectionstatechange = () => {
      note('pc-state', { state: pc.connectionState });
      if (pc.connectionState === 'failed') {
        state.closed = true;
        state.errors.push('peer connection failed');
      }
    };
    pc.onsignalingstatechange = () => note('signaling-state', { state: pc.signalingState });
    pc.addTransceiver('video', { direction: 'recvonly' });
    pc.addTransceiver('audio', { direction: 'recvonly' });
    const offer = await pc.createOffer();
    state.localOffer = offer;
    const localCaps = parseOfferCapabilities(offer.sdp);
    const localParams = extractLocalParameters(offer.sdp);
    const rtpCapabilities = {
      send: emptyCaps(),
      recv: localCaps,
      sendrecv: emptyCaps(),
    };
    note('offer-created', { sdpLength: offer.sdp.length, localVideo: localCaps.videoCodecs.length, localAudio: localCaps.audioCodecs.length });

    const buffer = chooseApBuffer(config.apResponse);
    if (!buffer) throw new Error('AP response did not include a gateway buffer');
    const channelKey = buffer.detail?.['10'];
    if (!channelKey) throw new Error('AP response missing channel key');
    const addresses = buffer.edges_services || [];
    if (!addresses.length) throw new Error('AP response has no gateway addresses');
    const gatewayUrls = [];
    for (const address of addresses) {
      const label = address.ip.replace(/[^0-9]/g, '-');
      gatewayUrls.push(`wss://${label}.edge.sd-rtn.com:${address.port}/`);
      gatewayUrls.push(`wss://${label}.edge.agora.io:${address.port}/`);
    }
    const apResponse =
      {
        code: buffer.code,
        server_ts: config.apResponse.enter_ts,
        uid: buffer.uid,
        cid: buffer.cid,
        cname: buffer.cname,
        detail: { ...buffer.detail, 502: config.apResponse.detail?.['502'] },
        flag: buffer.flag,
        opid: config.apResponse.opid,
        cert: buffer.cert,
        ticket: buffer.cert,
      };
    const joinMessage = {
      p2p_id: 1,
      session_id: config.sid,
      app_id: config.appId,
      channel_key: channelKey,
      channel_name: buffer.cname,
      sdk_version: '4.16.1',
      browser: navigator.userAgent,
      process_id: `process-${randomHex(8)}-${randomHex(4)}-${randomHex(4)}-${randomHex(4)}-${randomHex(12)}`,
      mode: 'live',
      codec: 'vp8',
      role: 'audience',
      has_changed_gateway: false,
      ap_response: apResponse,
      extend: '',
      details: {},
      features: { rejoin: true },
      attributes: { userAttributes: { enablePublishedUserList: true, maxSubscription: 50, enableUserLicenseCheck: true } },
      join_ts: Date.now(),
      ortc: { ...localParams, rtpCapabilities, version: '2' },
    };

    state.phase = 'connecting-gateway';
    let markRtcReady;
    let negotiationChain = new Promise((resolve) => { markRtcReady = resolve; });
    const ws = await openWebSocket(gatewayUrls);
    state.ws = ws;
    const pending = new Map();
    const send = (type, message, wait = true) => {
      const id = randomHex(6);
      ws.send(JSON.stringify({ _id: id, _type: type, _message: message }));
      if (!wait) return Promise.resolve(null);
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => { pending.delete(id); reject(new Error(`gateway ${type} timed out`)); }, 15000);
        pending.set(id, { resolve, reject, timer, type });
      });
    };
    ws.onmessage = (event) => {
      let msg;
      try { msg = JSON.parse(String(event.data)); } catch { note('bad-gateway-frame'); return; }
      if (msg._id && pending.has(msg._id)) {
        const p = pending.get(msg._id);
        pending.delete(msg._id);
        clearTimeout(p.timer);
        if (msg._result === 'success') p.resolve(msg._message || {});
        else p.reject(new Error(`gateway ${p.type} failed: ${JSON.stringify(msg._message || msg).slice(0, 500)}`));
        return;
      }
      if (msg._type) {
        const type = msg._type, data = msg._message || {};
        if (type === 'on_add_audio_stream' || type === 'on_add_video_stream') {
          const kind = type.includes('video') ? 'video' : 'audio';
          note('add-stream', { kind, uid: data.uid, ssrcId: data.ssrcId, pt: data.pt });
          state.published[`${data.uid}:${kind}`] = { kind, uid: data.uid, ssrcId: data.ssrcId, pt: data.pt, cname: data.cname };
          scheduleSubscribe(data.uid, kind);
        } else if (type === 'on_user_online') note('user-online', { uid: data.uid });
        else if (type === 'on_user_offline') note('user-offline', { uid: data.uid });
        else if (type === 'on_rtp_capability_change') note('rtp-capability-change', { keys: Object.keys(data) });
        else if (type === 'on_p2p_ok') note('p2p-ok', { uid: data.uid });
        else note('gateway-event', { gatewayType: type });
      }
    };
    ws.onclose = (e) => {
      state.closed = true;
      if (!state.stopping) state.errors.push(`gateway websocket closed: ${e.code} ${e.reason}`);
      note('ws-closed', { code: e.code, reason: e.reason });
      for (const p of pending.values()) { clearTimeout(p.timer); p.reject(new Error('gateway websocket closed')); }
      pending.clear();
    };

    state.phase = 'joining';
    const joinResponse = await send('join_v3', joinMessage, true);
    state.remoteOrtc = joinResponse.ortc;
    note('joined', { keys: Object.keys(joinResponse), ortlcKeys: Object.keys(joinResponse.ortc || {}) });

    await pc.setLocalDescription(offer);
    const initialAnswer = buildRemoteSdp(state.remoteOrtc, { offer: false });
    state.remoteSdp = initialAnswer;
    await pc.setRemoteDescription({ type: 'answer', sdp: initialAnswer });
    note('initial-answer-set');
    state.phase = 'connected-waiting-publish';
    markRtcReady();

    async function renegotiate(reason) {
      const ssrcs = {};
      for (const p of Object.values(state.published)) {
        if (state.subscriptions[`${p.uid}:${p.kind}`]) ssrcs[p.kind] = { ssrcId: p.ssrcId, uid: p.uid };
      }
      if (!ssrcs.video && !ssrcs.audio) return;
      const sdp = buildRemoteSdp(state.remoteOrtc, { offer: true, ssrcs, cname: state.remoteOrtc.cname });
      await pc.setRemoteDescription({ type: 'offer', sdp });
      const answer = await pc.createAnswer();
      await pc.setLocalDescription(answer);
      state.renegotiations++;
      state.remoteSdp = sdp;
      note('renegotiated', { reason, videoSsrc: ssrcs.video?.ssrcId || null, audioSsrc: ssrcs.audio?.ssrcId || null, signaling: pc.signalingState });
    }
    function scheduleSubscribe(uid, kind) {
      const key = `${uid}:${kind}`;
      if (state.subscriptions[key] === 'pending' || state.subscriptions[key] === 'done') return;
      state.subscriptions[key] = 'pending';
      const p = state.published[key];
      negotiationChain = negotiationChain.then(async () => {
        try {
          const r = await send('subscribe', { stream_id: uid, stream_type: kind, mode: 'live', codec: 'vp8', p2p_id: 1, tcc: true, extend: '', ssrcId: p.ssrcId }, true);
          state.subscriptions[key] = 'done';
          note('subscribed', { kind, uid, ssrcId: p.ssrcId });
          await renegotiate('subscribe-' + kind);
        } catch (e) {
          state.subscriptions[key] = 'failed';
          state.errors.push(`subscribe ${key}: ${String(e)}`);
          note('subscribe-error', { kind, uid, message: String(e) });
        }
      });
    }

    // Handle media that was announced before the gateway join response was fully processed.
    for (const p of Object.values(state.published)) {
      if (state.subscriptions[`${p.uid}:${p.kind}`] !== 'pending' && state.subscriptions[`${p.uid}:${p.kind}`] !== 'done') scheduleSubscribe(p.uid, p.kind);
    }
    const ping = setInterval(() => { if (ws.readyState === WebSocket.OPEN) send('ping', undefined, false).catch(() => {}); }, 12000);
    state.pingTimer = ping;
    state.phase = 'active';
    state.send = send;
    state.getSnapshot = snapshot;
    state.startRecording = startRecording;
    state.stopRecording = stopRecording;
    return snapshot();
  } catch (error) {
    state.errors.push(String(error));
    state.phase = 'error';
    note('fatal', { message: String(error) });
    throw error;
  }

  function snapshot() {
    const pc = state.pc;
    return {
      phase: state.phase,
      events: state.events.slice(-80),
      errors: state.errors,
      pcState: pc ? pc.connectionState : null,
      iceState: pc ? pc.iceConnectionState : null,
      signalingState: pc ? pc.signalingState : null,
      renegotiations: state.renegotiations,
      subscriptions: { ...state.subscriptions },
      published: Object.values(state.published).map((p) => ({ kind: p.kind, uid: p.uid, ssrcId: p.ssrcId, pt: p.pt })),
      tracks: Object.fromEntries(Object.entries(state.tracks).map(([kind, track]) => [kind, { id: track.id, readyState: track.readyState, muted: track.muted, settings: track.getSettings?.() || {} }])),
      receivers: pc ? pc.getReceivers().map((r) => ({ kind: r.track?.kind, id: r.track?.id, readyState: r.track?.readyState, muted: r.track?.muted })) : [],
      closed: state.closed,
      recording: state.recording ? {
        state: state.recording.recorder.state,
        hasAudio: state.recording.hasAudio,
        startedAt: state.recording.startedAt,
        endedAt: state.recording.endedAt,
        bytes: state.recording.bytes,
        chunks: state.recording.chunks,
        mimeType: state.recording.mimeType,
      } : null,
    };
  }

  function blobToBase64(blob) {
    return new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => {
        const result = String(reader.result || '');
        const marker = ';base64,';
        const index = result.indexOf(marker);
        resolve(index >= 0 ? result.slice(index + marker.length) : result);
      };
      reader.onerror = () => reject(reader.error || new Error('failed to read MediaRecorder blob'));
      reader.readAsDataURL(blob);
    });
  }

  async function startRecording(recordingConfig) {
    if (state.recording && state.recording.recorder.state !== 'inactive') {
      return { alreadyStarted: true };
    }
    const bindingName = recordingConfig.bindingName;
    if (!bindingName || typeof window[bindingName] !== 'function') {
      throw new Error('recording data binding is not installed');
    }
    const emit = (message) => window[bindingName](JSON.stringify(message));
    const deadline = Date.now() + (recordingConfig.startTimeoutMs || 30000);
    let videoReadyAt = 0;
    let videoTrack = null;
    let audioTrack = null;
    while (Date.now() < deadline) {
      const v = state.tracks.video;
      const a = state.tracks.audio;
      const vReady = v && v.readyState === 'live' && !v.muted && (v.getSettings?.().width || 0) > 0;
      if (vReady) {
        if (!videoReadyAt) videoReadyAt = Date.now();
        if (!videoTrack || state.tracks.video !== videoTrack) videoTrack = v;
        const audioReady = a && a.readyState === 'live' && !a.muted;
        if (audioReady) { audioTrack = a; break; }
        if (Date.now() - videoReadyAt >= (recordingConfig.audioGraceMs || 900)) break;
      }
      if (state.closed) throw new Error('RTC session closed before media was ready');
      await new Promise((resolve) => setTimeout(resolve, 100));
    }
    if (!videoTrack) throw new Error('timed out waiting for remote video');
    const tracks = [videoTrack];
    if (audioTrack) tracks.push(audioTrack);
    const candidates = ['video/webm;codecs=vp8,opus', 'video/webm;codecs=vp9,opus', 'video/webm'];
    const mimeType = candidates.find((type) => MediaRecorder.isTypeSupported(type));
    if (!mimeType) throw new Error('this Chrome does not support recording WebM');
    const options = {
      mimeType,
      videoBitsPerSecond: recordingConfig.videoBitsPerSecond || 4000000,
    };
    if (audioTrack) options.audioBitsPerSecond = recordingConfig.audioBitsPerSecond || 128000;
    let stoppedResolve;
    const recording = {
      recorder: null,
      mimeType,
      hasAudio: Boolean(audioTrack),
      startedAt: Date.now(),
      endedAt: null,
      bytes: 0,
      chunks: 0,
      sequence: 0,
      queue: Promise.resolve(),
      stopReason: null,
      stopRequested: false,
      done: null,
    };
    recording.done = new Promise((resolve) => { stoppedResolve = resolve; });
    recording._resolveDone = stoppedResolve;
    const recorder = new MediaRecorder(new MediaStream(tracks), options);
    recording.recorder = recorder;
    state.recording = recording;
    recorder.ondataavailable = (event) => {
      const blob = event.data;
      if (!blob || !blob.size) return;
      const sequence = recording.sequence++;
      recording.chunks++;
      recording.bytes += blob.size;
      recording.queue = recording.queue.then(async () => {
        const b64 = await blobToBase64(blob);
        emit({ type: 'chunk', sequence, size: blob.size, b64 });
      }).catch((error) => {
        state.errors.push('chunk encode failed: ' + String(error));
        emit({ type: 'recorder-error', message: String(error) });
      });
    };
    recorder.onerror = (event) => {
      const message = String(event.error?.message || event.error || 'MediaRecorder error');
      state.errors.push(message);
      try { emit({ type: 'recorder-error', message }); } catch { /* ignore */ }
    };
    recorder.onstop = async () => {
      recording.endedAt = Date.now();
      await recording.queue;
      emit({
        type: 'recording-stopped',
        reason: recording.stopReason || 'stop',
        startedAt: recording.startedAt,
        endedAt: recording.endedAt,
        bytes: recording.bytes,
        chunks: recording.chunks,
        hasAudio: recording.hasAudio,
      });
      recording._resolveDone(recording);
    };
    recorder.start(recordingConfig.timesliceMs || 1000);
    emit({
      type: 'recording-started',
      startedAt: recording.startedAt,
      hasAudio: recording.hasAudio,
      mimeType,
      width: videoTrack.getSettings?.().width || null,
      height: videoTrack.getSettings?.().height || null,
    });
    note('recording-started', { hasAudio: recording.hasAudio, mimeType });
    return { started: true, hasAudio: recording.hasAudio, mimeType };
  }

  async function stopRecording(reason = 'stop') {
    state.stopping = true;
    const recording = state.recording;
    if (!recording) return null;
    if (recording.recorder.state !== 'inactive') {
      recording.stopReason = reason;
      recording.recorder.stop();
    }
    await recording.done;
    clearInterval(state.pingTimer);
    try { state.ws?.close(); } catch { /* ignore */ }
    return snapshot();
  }
}
