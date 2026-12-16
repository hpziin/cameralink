'use strict';
/**
 * CameraLink — servidor de sinalização.
 *
 * - Serve o site receptor (pasta public/)
 * - GET /config  -> lista de servidores ICE (STUN e TURN com credenciais temporárias)
 * - WebSocket    -> sinalização WebRTC entre o celular (transmissor) e os navegadores (receptores)
 *
 * O vídeo NÃO passa por aqui: vai direto (P2P) ou via TURN, sempre criptografado (DTLS-SRTP).
 */
const http = require('http');
const https = require('https');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { WebSocketServer } = require('ws');

// ---------------------------------------------------------------- configuração
const env = process.env;
const PORT = parseInt(env.PORT || '8080', 10);
const HOST = env.HOST || '0.0.0.0';
const TLS_CERT = env.TLS_CERT || '';
const TLS_KEY = env.TLS_KEY || '';
const CODE_TTL_MS = parseInt(env.CODE_TTL_SECONDS || '600', 10) * 1000; // validade do código para NOVAS conexões
const SESSION_MAX_MS = parseInt(env.SESSION_MAX_HOURS || '12', 10) * 3600 * 1000;
const MAX_VIEWERS = parseInt(env.MAX_VIEWERS || '3', 10);
const STUN_URLS = (env.STUN_URLS || 'stun:stun.l.google.com:19302,stun:stun1.l.google.com:19302')
  .split(',').map((s) => s.trim()).filter(Boolean);
const TURN_URLS = (env.TURN_URLS || '').split(',').map((s) => s.trim()).filter(Boolean);
const TURN_SECRET = env.TURN_SECRET || '';          // mesmo valor de "static-auth-secret" do coturn
const TURN_USERNAME = env.TURN_USERNAME || '';      // alternativa: usuário/senha fixos
const TURN_CREDENTIAL = env.TURN_CREDENTIAL || '';
const TRUST_PROXY = env.TRUST_PROXY === '1';        // atrás de Caddy/Nginx: usar X-Forwarded-For

const PUBLIC_DIR = path.join(__dirname, 'public');
const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json',
};

// ---------------------------------------------------------------- utilidades
const log = (...a) => console.log(new Date().toISOString(), ...a);

function clientIp(req) {
  if (TRUST_PROXY) {
    const xff = req.headers['x-forwarded-for'];
    if (xff) return String(xff).split(',')[0].trim();
  }
  return req.socket.remoteAddress || 'unknown';
}

function iceServers() {
  const servers = [{ urls: STUN_URLS }];
  if (TURN_URLS.length) {
    if (TURN_SECRET) {
      // Credenciais temporárias (TURN REST API / coturn use-auth-secret), válidas por 1 hora.
      const expiry = Math.floor(Date.now() / 1000) + 3600;
      const username = `${expiry}:${crypto.randomBytes(4).toString('hex')}`;
      const credential = crypto.createHmac('sha1', TURN_SECRET).update(username).digest('base64');
      servers.push({ urls: TURN_URLS, username, credential });
    } else if (TURN_USERNAME && TURN_CREDENTIAL) {
      servers.push({ urls: TURN_URLS, username: TURN_USERNAME, credential: TURN_CREDENTIAL });
    }
  }
  return servers;
}

// Limite de tentativas de código errado, por IP (impede adivinhar códigos por força bruta).
const failures = new Map(); // ip -> { count, blockedUntil, windowStart }
const MAX_FAILS = 8;
const FAIL_WINDOW_MS = 60 * 1000;
const BLOCK_MS = 5 * 60 * 1000;

function isBlocked(ip) {
  const f = failures.get(ip);
  return !!f && f.blockedUntil > Date.now();
}
function registerFailure(ip) {
  const now = Date.now();
  let f = failures.get(ip);
  if (!f || now - f.windowStart > FAIL_WINDOW_MS) f = { count: 0, windowStart: now, blockedUntil: 0 };
  f.count += 1;
  if (f.count >= MAX_FAILS) f.blockedUntil = now + BLOCK_MS;
  failures.set(ip, f);
}
setInterval(() => {
  const now = Date.now();
  for (const [ip, f] of failures) {
    if (f.blockedUntil < now && now - f.windowStart > FAIL_WINDOW_MS) failures.delete(ip);
  }
}, 60 * 1000).unref();

// ---------------------------------------------------------------- HTTP
function securityHeaders(res) {
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('X-Frame-Options', 'DENY');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('Permissions-Policy', 'camera=(self), microphone=(), geolocation=()');
  res.setHeader(
    'Content-Security-Policy',
    "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; " +
      "media-src 'self' blob:; connect-src 'self' ws: wss:; frame-ancestors 'none'; base-uri 'none'"
  );
}

function handleHttp(req, res) {
  securityHeaders(res);
  const url = new URL(req.url, 'http://localhost');
  let pathname;
  try { pathname = decodeURIComponent(url.pathname); } catch { pathname = '/'; }

  if (pathname === '/health') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(JSON.stringify({ ok: true, rooms: rooms.size }));
  }
  if (pathname === '/config') {
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    return res.end(JSON.stringify({ iceServers: iceServers(), maxViewers: MAX_VIEWERS }));
  }
  if (req.method !== 'GET' && req.method !== 'HEAD') {
    res.writeHead(405);
    return res.end();
  }
  if (pathname === '/') pathname = '/index.html';
  const file = path.normalize(path.join(PUBLIC_DIR, pathname));
  if (!file.startsWith(PUBLIC_DIR + path.sep)) {
    res.writeHead(403);
    return res.end('Forbidden');
  }
  fs.readFile(file, (err, data) => {
    if (err) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      return res.end('Não encontrado');
    }
    res.writeHead(200, {
      'Content-Type': MIME[path.extname(file)] || 'application/octet-stream',
      'Cache-Control': 'no-cache',
    });
    res.end(req.method === 'HEAD' ? undefined : data);
  });
}

const server =
  TLS_CERT && TLS_KEY
    ? https.createServer({ cert: fs.readFileSync(TLS_CERT), key: fs.readFileSync(TLS_KEY) }, handleHttp)
    : http.createServer(handleHttp);

// ---------------------------------------------------------------- salas
/**
 * room = {
 *   code, broadcaster: ws, viewers: Map<viewerId, ws>, pending: Map<viewerId, ws>,
 *   createdAt, codeExpiresAt, timer
 * }
 */
const rooms = new Map(); // code -> room

function newCode() {
  for (let i = 0; i < 20; i++) {
    const code = String(crypto.randomInt(0, 1000000)).padStart(6, '0');
    if (!rooms.has(code)) return code;
  }
  throw new Error('Sem códigos livres');
}

function send(ws, obj) {
  if (ws && ws.readyState === 1) ws.send(JSON.stringify(obj));
}

function closeRoom(room, reason) {
  if (!rooms.delete(room.code)) return;
  clearTimeout(room.timer);
  for (const v of [...room.viewers.values(), ...room.pending.values()]) {
    send(v, { type: 'ended', reason });
    v.room = null;
    try { v.close(1000, 'ended'); } catch { /* ignore */ }
  }
  room.viewers.clear();
  room.pending.clear();
  if (room.broadcaster) room.broadcaster.room = null;
  log(`sala ${room.code} encerrada (${reason})`);
}

function createRoom(ws) {
  const code = newCode();
  const room = {
    code,
    broadcaster: ws,
    viewers: new Map(),
    pending: new Map(),
    createdAt: Date.now(),
    codeExpiresAt: Date.now() + CODE_TTL_MS,
    timer: null,
  };
  room.timer = setTimeout(() => closeRoom(room, 'session-timeout'), SESSION_MAX_MS);
  rooms.set(code, room);
  ws.room = room;
  ws.role = 'broadcaster';
  log(`sala ${code} criada`);
  return room;
}

function renewCode(room) {
  rooms.delete(room.code);
  room.code = newCode();
  room.codeExpiresAt = Date.now() + CODE_TTL_MS;
  rooms.set(room.code, room);
}

// ---------------------------------------------------------------- WebSocket
const wss = new WebSocketServer({ server, maxPayload: 64 * 1024 });

wss.on('connection', (ws, req) => {
  ws.ip = clientIp(req);
  ws.isAlive = true;
  ws.room = null;
  ws.role = null;
  ws.viewerId = null;
  ws.msgCount = 0;
  ws.msgWindow = Date.now();
  ws.on('pong', () => { ws.isAlive = true; });

  ws.on('message', (raw) => {
    // limite de mensagens por segundo
    const now = Date.now();
    if (now - ws.msgWindow > 1000) { ws.msgWindow = now; ws.msgCount = 0; }
    if (++ws.msgCount > 100) return ws.close(1008, 'rate-limit');

    let msg;
    try { msg = JSON.parse(raw.toString()); } catch { return; }
    if (!msg || typeof msg.type !== 'string') return;

    switch (msg.type) {
      // ------------------------------------------------ transmissor (celular)
      case 'create': {
        if (ws.room) return send(ws, { type: 'error', error: 'already-created' });
        const room = createRoom(ws);
        send(ws, { type: 'created', code: room.code, ttl: Math.round(CODE_TTL_MS / 1000) });
        break;
      }
      case 'renew': {
        if (ws.role !== 'broadcaster' || !ws.room) return;
        renewCode(ws.room);
        send(ws, { type: 'created', code: ws.room.code, ttl: Math.round(CODE_TTL_MS / 1000) });
        break;
      }
      case 'decision': {
        // O celular autoriza (ou nega) cada novo espectador.
        if (ws.role !== 'broadcaster' || !ws.room) return;
        const room = ws.room;
        const viewer = room.pending.get(msg.viewerId);
        if (!viewer) return;
        room.pending.delete(msg.viewerId);
        if (msg.allow === true && room.viewers.size < MAX_VIEWERS) {
          room.viewers.set(msg.viewerId, viewer);
          send(viewer, { type: 'joined' });
          send(ws, { type: 'viewer-accepted', viewerId: msg.viewerId });
        } else {
          send(viewer, { type: 'denied' });
          viewer.room = null;
          try { viewer.close(1000, 'denied'); } catch { /* ignore */ }
        }
        break;
      }
      case 'stop': {
        if (ws.role === 'broadcaster' && ws.room) closeRoom(ws.room, 'stopped-by-broadcaster');
        break;
      }

      // ------------------------------------------------ receptor (navegador)
      case 'join': {
        if (ws.room) return;
        if (isBlocked(ws.ip)) return send(ws, { type: 'error', error: 'too-many-attempts' });
        const code = String(msg.code || '').replace(/\D/g, '');
        const room = rooms.get(code);
        if (!room || Date.now() > room.codeExpiresAt) {
          registerFailure(ws.ip);
          return send(ws, { type: 'error', error: 'invalid-code' });
        }
        if (room.viewers.size + room.pending.size >= MAX_VIEWERS) {
          return send(ws, { type: 'error', error: 'room-full' });
        }
        const viewerId = crypto.randomBytes(6).toString('hex');
        ws.role = 'viewer';
        ws.viewerId = viewerId;
        ws.room = room;
        room.pending.set(viewerId, ws);
        send(ws, { type: 'waiting' });
        send(room.broadcaster, { type: 'viewer-request', viewerId });
        break;
      }
      case 'leave': {
        ws.close(1000, 'leave');
        break;
      }

      // ------------------------------------------------ sinalização WebRTC (SDP / ICE / metadados)
      case 'signal': {
        const room = ws.room;
        if (!room || typeof msg.data !== 'object' || msg.data === null) return;
        if (ws.role === 'broadcaster') {
          const target = room.viewers.get(msg.to);
          if (target) send(target, { type: 'signal', data: msg.data });
        } else if (ws.role === 'viewer' && room.viewers.has(ws.viewerId)) {
          send(room.broadcaster, { type: 'signal', from: ws.viewerId, data: msg.data });
        }
        break;
      }
      default:
        break;
    }
  });

  ws.on('close', () => {
    const room = ws.room;
    if (!room) return;
    if (ws.role === 'broadcaster') {
      closeRoom(room, 'broadcaster-disconnected');
    } else if (ws.role === 'viewer') {
      room.viewers.delete(ws.viewerId);
      room.pending.delete(ws.viewerId);
      send(room.broadcaster, { type: 'viewer-left', viewerId: ws.viewerId });
    }
  });

  ws.on('error', () => { /* tratado em 'close' */ });
});

// Detecta conexões mortas (celular sem rede, aba fechada).
setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) { ws.terminate(); continue; }
    ws.isAlive = false;
    try { ws.ping(); } catch { /* ignore */ }
  }
}, 20 * 1000).unref();

server.listen(PORT, HOST, () => {
  const proto = TLS_CERT && TLS_KEY ? 'https' : 'http';
  log(`CameraLink rodando em ${proto}://${HOST}:${PORT}`);
  if (!(TLS_CERT && TLS_KEY)) {
    log('Aviso: sem TLS. Para uso pela internet, use HTTPS (TLS_CERT/TLS_KEY ou proxy reverso).');
  }
  if (!TURN_URLS.length) {
    log('Aviso: TURN não configurado. Conexões entre redes diferentes podem falhar em alguns roteadores/operadoras.');
  }
});

function shutdown() {
  for (const room of [...rooms.values()]) closeRoom(room, 'server-shutdown');
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 2000).unref();
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
