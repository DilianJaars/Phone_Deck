// PhoneDeck signalling server. Introduces phone and laptop; video never passes through here.
// RULE: never log codes, message bodies, or anything a user typed.
import http from 'node:http';
import { readFile } from 'node:fs/promises';
import { randomBytes } from 'node:crypto';
import { pathToFileURL } from 'node:url';
import { WebSocketServer } from 'ws';

const ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'; // 32 symbols, no 0/O/1/I
const FILES = {
  '/': ['index.html', 'text/html'],
  '/style.css': ['style.css', 'text/css'],
  '/app.js': ['app.js', 'text/javascript'],
};
const makeCode = () => [...randomBytes(16)].map(b => ALPHABET[b & 31]).join(''); // 80 bits
const normalise = c => String(c ?? '').toUpperCase().replace(/[^A-Z0-9]/g, '');

export function createServer({
  codeTtlMs = 5 * 60_000,
  allowedOrigins = [],
  trustProxy = false,
  iceServers = [{ urls: 'stun:stun.l.google.com:19302' }],
  limits = { connect: 30, join: 8, host: 20 }, // per IP per minute
} = {}) {
  const rooms = new Map();   // code -> room
  const buckets = new Map(); // "kind:ip" -> {count, reset}

  function allow(kind, ip) {
    const key = `${kind}:${ip}`, now = Date.now();
    let b = buckets.get(key);
    if (!b || now > b.reset) buckets.set(key, (b = { count: 0, reset: now + 60_000 }));
    return ++b.count <= limits[kind];
  }

  const send = (ws, msg) => ws?.readyState === 1 && ws.send(JSON.stringify(msg));

  function dropViewer(room, reason) {
    const v = room.viewer;
    if (!v) return;
    room.viewer = null;
    room.approved = false;
    v.room = null;
    send(v, { type: 'ended', reason });
    v.close(1000);
  }

  function closeCode(room) {
    clearTimeout(room.timer);
    if (room.code) rooms.delete(room.code);
    room.code = null;
  }

  function issueCode(room) {
    closeCode(room);
    room.code = makeCode();
    rooms.set(room.code, room);
    send(room.host, { type: 'code', code: room.code, expiresIn: Math.round(codeTtlMs / 1000) });
    room.timer = setTimeout(() => {
      if (room.viewer) send(room.host, { type: 'request-cancelled' });
      dropViewer(room, 'expired');
      issueCode(room);
    }, codeTtlMs);
  }

  const server = http.createServer(async (req, res) => {
    const file = FILES[req.url.split('?')[0]];
    if (req.method !== 'GET' || !file) return res.writeHead(404).end('Not found');
    res.writeHead(200, {
      'Content-Type': `${file[1]}; charset=utf-8`,
      'Content-Security-Policy': "default-src 'self'; connect-src 'self' ws: wss:; frame-ancestors 'none'",
      'X-Content-Type-Options': 'nosniff',
      'Referrer-Policy': 'no-referrer',
      'Cache-Control': 'no-store',
    });
    res.end(await readFile(new URL(`./public/${file[0]}`, import.meta.url)));
  });

  const wss = new WebSocketServer({ server, path: '/ws', maxPayload: 64 * 1024 });

  wss.on('connection', (ws, req) => {
    // Behind a hosting proxy the last X-Forwarded-For entry is the one the proxy added.
    const ip = (trustProxy && req.headers['x-forwarded-for']?.split(',').pop().trim()) || req.socket.remoteAddress;
    const origin = req.headers.origin;
    ws.on('error', () => {});
    if (!allow('connect', ip)) return ws.close(1008, 'rate limited');

    // Browsers always send Origin. The Android app sends none.
    if (origin !== undefined) {
      let ok = false;
      try {
        ok = allowedOrigins.length ? allowedOrigins.includes(origin) : new URL(origin).host === req.headers.host;
      } catch {}
      if (!ok) return ws.close(1008, 'bad origin');
    }

    ws.alive = true;
    ws.on('pong', () => (ws.alive = true));
    let count = 0;
    const resetCount = setInterval(() => (count = 0), 10_000);

    ws.on('message', data => {
      if (++count > 200) return ws.close(1008, 'too many messages');
      let m;
      try { m = JSON.parse(data); } catch { return ws.close(1003, 'bad message'); }
      if (!m || typeof m.type !== 'string') return;

      if (!ws.role) {
        if (m.type === 'host' && origin === undefined) {
          if (!allow('host', ip)) return ws.close(1008, 'rate limited');
          ws.role = 'host';
          ws.room = { host: ws, viewer: null, approved: false, code: null };
          return issueCode(ws.room);
        }
        if (m.type === 'join' && origin !== undefined) {
          if (!allow('join', ip)) { send(ws, { type: 'ended', reason: 'rate-limited' }); return ws.close(1008); }
          const room = rooms.get(normalise(m.code));
          const reason = !room ? 'bad-code' : room.viewer ? 'busy' : null;
          if (reason) { send(ws, { type: 'ended', reason }); return ws.close(1000); }
          ws.role = 'viewer';
          ws.room = room;
          room.viewer = ws;
          send(ws, { type: 'waiting' });
          return send(room.host, { type: 'request' });
        }
        return ws.close(1008, 'not allowed');
      }

      const room = ws.room;
      if (!room) return;
      if (ws.role === 'host') {
        if (m.type === 'allow' && room.viewer && !room.approved) {
          room.approved = true;
          closeCode(room); // single use
          send(room.viewer, { type: 'approved', iceServers });
          return send(ws, { type: 'start', iceServers });
        }
        if ((m.type === 'deny' && !room.approved && room.viewer) || (m.type === 'kick' && room.viewer)) {
          dropViewer(room, m.type === 'deny' ? 'denied' : 'phone-stopped');
          return issueCode(room);
        }
      }
      // Relay WebRTC setup only after the phone has pressed Allow.
      const relayable = ws.role === 'host' ? ['offer', 'ice'] : ['answer', 'ice'];
      if (room.approved && relayable.includes(m.type)) {
        send(ws.role === 'host' ? room.viewer : room.host, { type: m.type, sdp: m.sdp, candidate: m.candidate });
      }
    });

    ws.on('close', () => {
      clearInterval(resetCount);
      const room = ws.room;
      if (!room) return;
      if (ws.role === 'host') {
        closeCode(room);
        dropViewer(room, 'phone-stopped');
      } else if (room.viewer === ws) {
        room.viewer = null;
        send(room.host, { type: room.approved ? 'viewer-left' : 'request-cancelled' });
        if (room.approved) { room.approved = false; issueCode(room); }
      }
    });
  });

  const heartbeat = setInterval(() => {
    for (const ws of wss.clients) {
      if (!ws.alive) { ws.terminate(); continue; }
      ws.alive = false;
      ws.ping();
    }
    for (const [k, b] of buckets) if (Date.now() > b.reset) buckets.delete(k);
  }, 30_000);
  server.on('close', () => {
    clearInterval(heartbeat);
    for (const r of rooms.values()) clearTimeout(r.timer);
  });
  return server;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
  const e = process.env;
  const iceServers = [{ urls: 'stun:stun.l.google.com:19302' }];
  if (e.TURN_URL) iceServers.push({ urls: e.TURN_URL, username: e.TURN_USER, credential: e.TURN_PASS });
  const port = Number(e.PORT || 8080);
  createServer({
    allowedOrigins: (e.ALLOWED_ORIGINS || '').split(',').map(s => s.trim()).filter(Boolean),
    trustProxy: e.TRUST_PROXY === '1',
    iceServers,
  }).listen(port, () => console.log(`PhoneDeck running on port ${port}`));
}
