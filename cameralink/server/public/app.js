'use strict';
/**
 * CameraLink — receptor WebRTC (navegador).
 * Fluxo: GET /config -> WebSocket -> "join" com o código -> celular autoriza ->
 * celular envia a oferta (SDP) -> respondemos -> vídeo chega via ontrack.
 */
(() => {
  const $ = (id) => document.getElementById(id);
  const screens = { home: $('home'), waiting: $('waiting'), viewer: $('viewer') };

  const els = {
    form: $('connect-form'), code: $('code-input'), error: $('home-error'),
    connectBtn: $('connect-btn'), scanBtn: $('scan-btn'),
    waitingTitle: $('waiting-title'), waitingText: $('waiting-text'), waitingCancel: $('waiting-cancel'),
    status: $('status'), statusText: $('status-text'), tabs: $('tabs'),
    stage: $('stage'), stageMsg: $('stage-msg'), live: $('live-badge'),
    tileMain: $('tile-main'), tileSecond: $('tile-second'),
    vMain: $('video-main'), vSecond: $('video-second'), tagMain: $('tag-main'), tagSecond: $('tag-second'),
    quality: $('stat-quality'), bitrate: $('stat-bitrate'), latency: $('stat-latency'),
    mute: $('mute-btn'), volume: $('volume'), fs: $('fs-btn'), disconnect: $('disconnect-btn'),
    audio: $('audio-out'),
    scanner: $('scanner'), scanVideo: $('scan-video'), scanMsg: $('scan-msg'), scanClose: $('scan-close'),
  };

  const LABELS = { front: 'Câmera frontal', back: 'Câmera traseira', main: 'Câmera' };
  const ERRORS = {
    'invalid-code': 'Código inválido ou expirado. Confira o código no app.',
    'too-many-attempts': 'Muitas tentativas. Aguarde alguns minutos e tente de novo.',
    'room-full': 'Esse dispositivo já atingiu o limite de espectadores.',
  };

  let ws = null;
  let pc = null;
  let iceServers = [{ urls: 'stun:stun.l.google.com:19302' }];
  let pendingCandidates = [];
  let streams = {};            // label -> MediaStream
  let view = 'front';          // visão atual (front | back | split)
  let statsTimer = null;
  let lastBytes = 0, lastBytesAt = 0;
  let intentionalClose = false;

  // ------------------------------------------------------------ telas
  function show(name) {
    for (const [key, el] of Object.entries(screens)) el.classList.toggle('active', key === name);
  }
  function showError(text) {
    els.error.textContent = text;
    els.error.hidden = !text;
  }
  function setStatus(state, text) {
    els.status.dataset.state = state;
    els.statusText.textContent = text;
  }

  // ------------------------------------------------------------ conexão
  async function connect(rawCode) {
    const code = String(rawCode || '').replace(/\D/g, '');
    if (code.length !== 6) return showError('Digite o código de 6 dígitos exibido no app.');
    showError('');
    intentionalClose = false;
    els.connectBtn.disabled = true;

    try {
      const res = await fetch('/config', { cache: 'no-store' });
      if (res.ok) iceServers = (await res.json()).iceServers || iceServers;
    } catch { /* usa o STUN padrão */ }

    const proto = location.protocol === 'https:' ? 'wss' : 'ws';
    ws = new WebSocket(`${proto}://${location.host}`);
    show('waiting');
    els.waitingTitle.textContent = 'Conectando…';
    els.waitingText.textContent = 'Procurando o dispositivo.';

    ws.onopen = () => ws.send(JSON.stringify({ type: 'join', code }));
    ws.onmessage = (ev) => onServerMessage(JSON.parse(ev.data));
    ws.onerror = () => fail('Não foi possível falar com o servidor.');
    ws.onclose = () => {
      if (intentionalClose) return;
      if (screens.viewer.classList.contains('active')) {
        setStatus('error', 'Desconectado');
        els.stageMsg.textContent = 'A conexão com o servidor foi perdida.';
        els.stageMsg.classList.remove('hidden');
      } else if (screens.waiting.classList.contains('active')) {
        fail('A conexão com o servidor foi encerrada.');
      }
    };
  }

  function fail(text) {
    cleanup();
    show('home');
    showError(text);
    els.connectBtn.disabled = false;
  }

  function onServerMessage(msg) {
    switch (msg.type) {
      case 'waiting':
        els.waitingTitle.textContent = 'Aguardando autorização';
        els.waitingText.textContent = 'Toque em “Permitir” no celular para liberar a transmissão.';
        break;
      case 'joined':
        enterViewer();
        break;
      case 'denied':
        fail('O celular negou a conexão.');
        break;
      case 'ended':
        if (screens.viewer.classList.contains('active')) {
          setStatus('error', 'Transmissão encerrada');
          resetMedia();
          els.stageMsg.textContent = 'O celular encerrou a transmissão.';
          els.stageMsg.classList.remove('hidden');
        } else {
          fail('A transmissão foi encerrada.');
        }
        break;
      case 'error':
        fail(ERRORS[msg.error] || 'Erro de conexão.');
        break;
      case 'signal':
        onSignal(msg.data);
        break;
      default:
        break;
    }
  }

  function sendSignal(data) {
    if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({ type: 'signal', data }));
  }

  // ------------------------------------------------------------ WebRTC
  function newPeer() {
    if (pc) { try { pc.close(); } catch { /* ignore */ } }
    pendingCandidates = [];
    streams = {};
    pc = new RTCPeerConnection({ iceServers });

    pc.onicecandidate = (e) => {
      if (e.candidate) {
        sendSignal({
          kind: 'candidate',
          candidate: e.candidate.candidate,
          sdpMid: e.candidate.sdpMid,
          sdpMLineIndex: e.candidate.sdpMLineIndex,
        });
      }
    };
    pc.ontrack = (e) => {
      const label = (e.streams[0] && e.streams[0].id) || 'main';
      if (e.track.kind === 'audio') {
        els.audio.srcObject = new MediaStream([e.track]);
        els.audio.volume = Number(els.volume.value);
        els.audio.play().catch(() => {});
        return;
      }
      streams[label] = new MediaStream([e.track]);
      renderStreams();
    };
    pc.onconnectionstatechange = () => {
      const s = pc.connectionState;
      if (s === 'connected') setStatus('connected', 'Conectado');
      else if (s === 'connecting') setStatus('connecting', 'Conectando');
      else if (s === 'disconnected') setStatus('connecting', 'Reconectando…');
      else if (s === 'failed') {
        setStatus('error', 'Falha na conexão');
        els.stageMsg.textContent = 'Não foi possível estabelecer a conexão de vídeo. Se estiverem em redes diferentes, o servidor precisa de TURN.';
        els.stageMsg.classList.remove('hidden');
      }
    };
  }

  async function onSignal(data) {
    if (!data || typeof data.kind !== 'string') return;
    try {
      if (data.kind === 'reset') {                 // o celular vai refazer a conexão (mudou o modo de câmera)
        resetMedia();
        newPeer();
      } else if (data.kind === 'meta') {           // câmera ativa em modo único (frontal/traseira)
        LABELS.main = data.active === 'front' ? LABELS.front : LABELS.back;
        if (els.tileSecond.hidden) els.tagMain.textContent = LABELS.main;
      } else if (data.kind === 'offer') {
        if (!pc) newPeer();
        await pc.setRemoteDescription({ type: 'offer', sdp: data.sdp });
        for (const c of pendingCandidates) await pc.addIceCandidate(c).catch(() => {});
        pendingCandidates = [];
        const answer = await pc.createAnswer();
        await pc.setLocalDescription(answer);
        sendSignal({ kind: 'answer', sdp: answer.sdp });
      } else if (data.kind === 'candidate') {
        const cand = { candidate: data.candidate, sdpMid: data.sdpMid, sdpMLineIndex: data.sdpMLineIndex };
        if (pc && pc.remoteDescription) await pc.addIceCandidate(cand).catch(() => {});
        else pendingCandidates.push(cand);
      }
    } catch (err) {
      console.error('Erro de sinalização', err);
    }
  }

  function enterViewer() {
    show('viewer');
    setStatus('connecting', 'Conectando');
    els.stageMsg.textContent = 'Aguardando vídeo…';
    els.stageMsg.classList.remove('hidden');
    els.live.hidden = true;
    els.tabs.hidden = true;
    view = 'front';
    newPeer();
    startStats();
  }

  // ------------------------------------------------------------ exibição do vídeo
  function renderStreams() {
    const labels = Object.keys(streams);
    if (!labels.length) return;
    els.stageMsg.classList.add('hidden');
    els.live.hidden = false;

    const hasBoth = streams.front && streams.back;
    els.tabs.hidden = !hasBoth;

    if (!hasBoth) {
      const only = labels[0];
      attach(els.vMain, streams[only]);
      els.tagMain.textContent = LABELS[only] || LABELS.main;
      els.tileSecond.hidden = true;
      els.stage.dataset.view = 'single';
      return;
    }
    if (view !== 'front' && view !== 'back' && view !== 'split') view = 'split';
    applyView();
  }

  function applyView() {
    for (const b of els.tabs.querySelectorAll('button')) b.classList.toggle('active', b.dataset.view === view);
    if (view === 'split') {
      attach(els.vMain, streams.front); els.tagMain.textContent = LABELS.front;
      attach(els.vSecond, streams.back); els.tagSecond.textContent = LABELS.back;
      els.tileSecond.hidden = false;
      els.stage.dataset.view = 'split';
    } else {
      attach(els.vMain, streams[view]); els.tagMain.textContent = LABELS[view];
      els.tileSecond.hidden = true;
      els.stage.dataset.view = 'single';
    }
  }

  function attach(video, stream) {
    if (video.srcObject !== stream) video.srcObject = stream;
    video.play().catch(() => {});
  }

  function resetMedia() {
    streams = {};
    for (const v of [els.vMain, els.vSecond]) v.srcObject = null;
    els.audio.srcObject = null;
    els.tileSecond.hidden = true;
    els.tabs.hidden = true;
    els.live.hidden = true;
    els.quality.textContent = els.bitrate.textContent = els.latency.textContent = '—';
  }

  els.tabs.addEventListener('click', (e) => {
    const b = e.target.closest('button[data-view]');
    if (!b) return;
    view = b.dataset.view;
    applyView();
  });

  // ------------------------------------------------------------ estatísticas
  function startStats() {
    stopStats();
    lastBytes = 0; lastBytesAt = 0;
    statsTimer = setInterval(readStats, 1000);
  }
  function stopStats() { if (statsTimer) clearInterval(statsTimer); statsTimer = null; }

  async function readStats() {
    if (!pc || pc.connectionState !== 'connected') return;
    let report;
    try { report = await pc.getStats(); } catch { return; }
    let inbound = null, rtt = null, selectedPairId = null;
    const pairs = new Map();
    report.forEach((r) => {
      if (r.type === 'inbound-rtp' && r.kind === 'video' && !r.isRemote) {
        if (!inbound || (r.frameWidth || 0) > (inbound.frameWidth || 0)) inbound = r;
      }
      if (r.type === 'transport' && r.selectedCandidatePairId) selectedPairId = r.selectedCandidatePairId;
      if (r.type === 'candidate-pair') pairs.set(r.id, r);
    });
    const pair = (selectedPairId && pairs.get(selectedPairId)) ||
      [...pairs.values()].find((p) => p.nominated && p.state === 'succeeded');
    if (pair && typeof pair.currentRoundTripTime === 'number') rtt = pair.currentRoundTripTime * 1000;

    if (inbound) {
      const h = inbound.frameHeight, fps = Math.round(inbound.framesPerSecond || 0);
      els.quality.textContent = h ? `${h}p · ${fps} fps` : '—';

      const now = performance.now();
      if (lastBytesAt) {
        const mbps = ((inbound.bytesReceived - lastBytes) * 8) / ((now - lastBytesAt) / 1000) / 1e6;
        els.bitrate.textContent = `${mbps.toFixed(1)} Mbps`;
      }
      lastBytes = inbound.bytesReceived; lastBytesAt = now;

      // latência aproximada = metade do RTT + atraso médio do buffer de jitter
      let buffer = 0;
      if (inbound.jitterBufferEmittedCount > 0) {
        buffer = (inbound.jitterBufferDelay / inbound.jitterBufferEmittedCount) * 1000;
      }
      if (rtt !== null) els.latency.textContent = `~${Math.round(rtt / 2 + buffer)} ms`;
    }
  }

  // ------------------------------------------------------------ controles
  els.volume.addEventListener('input', () => {
    els.audio.volume = Number(els.volume.value);
    els.audio.muted = els.audio.volume === 0;
    els.mute.classList.toggle('off', els.audio.muted);
  });
  els.mute.addEventListener('click', () => {
    els.audio.muted = !els.audio.muted;
    els.mute.classList.toggle('off', els.audio.muted);
  });
  els.fs.addEventListener('click', () => {
    if (document.fullscreenElement) document.exitFullscreen();
    else els.stage.requestFullscreen?.().catch(() => {});
  });
  els.disconnect.addEventListener('click', () => disconnect());
  els.waitingCancel.addEventListener('click', () => disconnect());

  function cleanup() {
    intentionalClose = true;
    stopStats();
    if (ws) {
      try { ws.send(JSON.stringify({ type: 'leave' })); } catch { /* ignore */ }
      try { ws.close(); } catch { /* ignore */ }
      ws = null;
    }
    if (pc) { try { pc.close(); } catch { /* ignore */ } pc = null; }
    resetMedia();
    if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
  }
  function disconnect() {
    cleanup();
    show('home');
    els.connectBtn.disabled = false;
    history.replaceState(null, '', location.pathname);
  }

  // ------------------------------------------------------------ formulário
  els.code.addEventListener('input', () => {
    const digits = els.code.value.replace(/\D/g, '').slice(0, 6);
    els.code.value = digits.length > 3 ? `${digits.slice(0, 3)} ${digits.slice(3)}` : digits;
  });
  els.form.addEventListener('submit', (e) => {
    e.preventDefault();
    connect(els.code.value);
  });

  // ------------------------------------------------------------ leitor de QR Code
  let scanStream = null, scanRaf = 0;

  function extractCode(text) {
    try {
      const u = new URL(text);
      const c = u.searchParams.get('code');
      if (c) return c;
    } catch { /* não é URL */ }
    const m = String(text).match(/\b(\d{6})\b/);
    return m ? m[1] : null;
  }

  async function openScanner() {
    showError('');
    if (!('BarcodeDetector' in window)) {
      return showError('Este navegador não lê QR Code. Use o Chrome/Edge, ou aponte a câmera do celular para o QR Code (ele abre este site já com o código).');
    }
    if (!window.isSecureContext) {
      return showError('A câmera só pode ser usada em páginas HTTPS. Digite o código manualmente.');
    }
    try {
      scanStream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: 'environment' }, audio: false });
    } catch {
      return showError('Não foi possível acessar a câmera deste dispositivo.');
    }
    const detector = new BarcodeDetector({ formats: ['qr_code'] });
    els.scanVideo.srcObject = scanStream;
    await els.scanVideo.play().catch(() => {});
    els.scanner.hidden = false;
    els.scanMsg.textContent = 'Aponte para o QR Code exibido no app.';

    const tick = async () => {
      if (els.scanner.hidden) return;
      try {
        const codes = await detector.detect(els.scanVideo);
        for (const c of codes) {
          const code = extractCode(c.rawValue);
          if (code) {
            closeScanner();
            els.code.value = code.slice(0, 3) + ' ' + code.slice(3);
            return connect(code);
          }
        }
      } catch { /* quadro ainda não pronto */ }
      scanRaf = requestAnimationFrame(tick);
    };
    scanRaf = requestAnimationFrame(tick);
  }

  function closeScanner() {
    cancelAnimationFrame(scanRaf);
    els.scanner.hidden = true;
    if (scanStream) { scanStream.getTracks().forEach((t) => t.stop()); scanStream = null; }
    els.scanVideo.srcObject = null;
  }
  els.scanBtn.addEventListener('click', openScanner);
  els.scanClose.addEventListener('click', closeScanner);

  // ------------------------------------------------------------ início
  window.addEventListener('beforeunload', () => { if (ws) cleanup(); });
  const initial = new URLSearchParams(location.search).get('code');
  if (initial && /^\d{6}$/.test(initial)) {
    els.code.value = `${initial.slice(0, 3)} ${initial.slice(3)}`;
    connect(initial);                 // QR Code aberto pela câmera do celular: já conecta
  }
})();
