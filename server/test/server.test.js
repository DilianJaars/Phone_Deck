import { test } from 'node:test';
import assert from 'node:assert/strict';
import WebSocket from 'ws';
import { createServer } from '../server.js';

async function setup(opts) {
  const server = createServer(opts);
  await new Promise(r => server.listen(0, '127.0.0.1', r));
  const port = server.address().port, clients = [];
  const connect = async origin => {
    const ws = new WebSocket(`ws://127.0.0.1:${port}/ws`, origin ? { origin } : {});
    const queue = [], waiters = [];
    const push = m => (waiters.length ? waiters.shift()(m) : queue.push(m));
    ws.on('message', d => push(JSON.parse(d)));
    ws.on('close', code => push({ type: 'closed', code }));
    await new Promise(r => ws.on('open', r));
    clients.push(ws);
    return {
      ws,
      send: m => ws.send(JSON.stringify(m)),
      next: () => (queue.length ? Promise.resolve(queue.shift()) : new Promise(r => waiters.push(r))),
    };
  };
  const web = `http://127.0.0.1:${port}`;
  const close = () => { clients.forEach(c => c.terminate()); server.close(); };
  const host = async () => { const h = await connect(); h.send({ type: 'host' }); h.code = (await h.next()).code; return h; };
  const join = async code => { const v = await connect(web); v.send({ type: 'join', code }); return v; };
  return { connect, host, join, close };
}

test('allow flow: relay only after Allow, code is single use', async () => {
  const s = await setup();
  const h = await s.host();
  assert.match(h.code, /^[A-HJ-NP-Z2-9]{16}$/);
  const v = await s.join(h.code);
  assert.equal((await v.next()).type, 'waiting');
  assert.equal((await h.next()).type, 'request');
  h.send({ type: 'offer', sdp: 'too-early' });
  h.send({ type: 'allow' });
  assert.equal((await v.next()).type, 'approved');
  assert.equal((await h.next()).type, 'start');
  h.send({ type: 'offer', sdp: 'ok' });
  assert.equal((await v.next()).sdp, 'ok');
  assert.equal((await (await s.join(h.code)).next()).reason, 'bad-code');
  v.ws.close();
  assert.equal((await h.next()).type, 'viewer-left');
  assert.equal((await h.next()).type, 'code');
  s.close();
});

test('one viewer at a time, and Deny gives a new code', async () => {
  const s = await setup();
  const h = await s.host();
  const v = await s.join(h.code);
  await v.next(); await h.next();
  assert.equal((await (await s.join(h.code)).next()).reason, 'busy');
  h.send({ type: 'deny' });
  assert.equal((await v.next()).reason, 'denied');
  assert.notEqual((await h.next()).code, h.code);
  s.close();
});

test('codes expire', async () => {
  const s = await setup({ codeTtlMs: 100 });
  const h = await s.host();
  assert.notEqual((await h.next()).code, h.code);
  assert.equal((await (await s.join(h.code)).next()).reason, 'bad-code');
  s.close();
});

test('bad origin is rejected; browsers cannot pose as a phone', async () => {
  const s = await setup();
  assert.equal((await (await s.connect('https://evil.example')).next()).code, 1008);
  const h = await s.host();
  const wrongRole = await s.connect();
  wrongRole.send({ type: 'join', code: h.code });
  assert.equal((await wrongRole.next()).code, 1008);
  s.close();
});

test('join attempts are rate limited by IP', async () => {
  const s = await setup({ limits: { connect: 100, join: 2, host: 5 } });
  for (const expected of ['bad-code', 'bad-code', 'rate-limited']) {
    assert.equal((await (await s.join('AAAA')).next()).reason, expected);
  }
  s.close();
});
