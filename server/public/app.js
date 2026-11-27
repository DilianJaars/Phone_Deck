const $ = id => document.getElementById(id);
const video = $('video');
let ws, pc, channel, down, pendingIce = [];

const REASONS = {
  'bad-code': 'That code is wrong or has expired.',
  busy: 'Someone else is already connecting to this phone.',
  denied: 'The phone pressed Deny.',
  expired: 'The request timed out. Use the new code.',
  'rate-limited': 'Too many tries. Wait a minute.',
  'phone-stopped': 'The phone stopped sharing.',
};

const setStatus = (text, live = false) => { $('status').textContent = text; $('status').className = live ? 'live' : ''; };

function reset(message = '') {
  const old = ws;
  ws = null;
  old?.close();
  pc?.close();
  pc = channel = down = null;
  pendingIce = [];
  video.srcObject = null;
  $('text').value = $('hint').textContent = '';
  $('connect').hidden = false;
  $('control').hidden = true;
  $('go').disabled = false;
  $('error').textContent = message;
  setStatus('Not connected');
}

$('code').addEventListener('input', e => {
  const clean = e.target.value.toUpperCase().replace(/[^A-Z0-9]/g, '').slice(0, 16);
  e.target.value = clean.match(/.{1,4}/g)?.join('-') ?? '';
});

$('form').addEventListener('submit', e => {
  e.preventDefault();
  reset();
  $('go').disabled = true;
  setStatus('Connecting…');
  const socket = (ws = new WebSocket(`${location.protocol === 'https:' ? 'wss' : 'ws'}://${location.host}/ws`));
  const code = $('code').value;
  $('code').value = '';
  let queue = Promise.resolve(); // handle messages strictly in order
  socket.onopen = () => socket.send(JSON.stringify({ type: 'join', code }));
  socket.onmessage = ev => {
    queue = queue.then(() => socket === ws && handle(JSON.parse(ev.data))).catch(() => reset('Connection setup failed.'));
  };
  socket.onclose = () => { if (socket === ws) reset('Lost connection to the server.'); };
});

async function handle(m) {
  if (m.type === 'waiting') setStatus('Tap Allow on your phone…');
  else if (m.type === 'ended') reset(REASONS[m.reason] ?? 'Session ended.');
  else if (m.type === 'approved') startPeer(m.iceServers);
  else if (m.type === 'offer' && pc) {
    await pc.setRemoteDescription({ type: 'offer', sdp: m.sdp });
    for (const c of pendingIce.splice(0)) await pc.addIceCandidate(c);
    await pc.setLocalDescription(await pc.createAnswer());
    ws.send(JSON.stringify({ type: 'answer', sdp: pc.localDescription.sdp }));
  } else if (m.type === 'ice' && pc) {
    if (pc.remoteDescription) await pc.addIceCandidate(m.candidate);
    else pendingIce.push(m.candidate);
  }
}

function startPeer(iceServers) {
  setStatus('Starting video…');
  pc = new RTCPeerConnection({ iceServers });
  pc.onicecandidate = e => e.candidate && ws?.send(JSON.stringify({ type: 'ice', candidate: e.candidate.toJSON() }));
  pc.ontrack = e => {
    video.srcObject = e.streams[0] ?? new MediaStream([e.track]);
    $('connect').hidden = true;
    $('control').hidden = false;
  };
  pc.ondatachannel = e => {
    channel = e.channel;
    channel.onmessage = ev => {
      $('hint').textContent = {
        'control-off': 'Control is off. Tap Enable control on the phone.',
        'no-field': 'No text field is selected on the phone.',
      }[ev.data] ?? '';
    };
  };
  pc.onconnectionstatechange = () => {
    if (pc?.connectionState === 'connected') setStatus('● Live', true);
    if (pc?.connectionState === 'failed') reset('Could not connect. Check both devices are on the same Wi-Fi (or set up TURN).');
  };
}

// ---- Control ----
function send(msg) {
  if (channel?.readyState !== 'open') return false;
  $('hint').textContent = '';
  channel.send(JSON.stringify(msg));
  return true;
}

// Mouse position -> 0..1 of the phone screen, allowing for black bars.
function point(e) {
  const r = video.getBoundingClientRect();
  const scale = Math.min(r.width / video.videoWidth, r.height / video.videoHeight);
  const w = video.videoWidth * scale, h = video.videoHeight * scale;
  const x = (e.clientX - r.left - (r.width - w) / 2) / w;
  const y = (e.clientY - r.top - (r.height - h) / 2) / h;
  const clamp = v => Math.min(1, Math.max(0, v));
  return { x: clamp(x), y: clamp(y), inside: x >= 0 && x <= 1 && y >= 0 && y <= 1 };
}

video.addEventListener('pointerdown', e => {
  if (e.button !== 0 || !video.videoWidth) return;
  const p = point(e);
  if (!p.inside) return;
  video.setPointerCapture(e.pointerId);
  down = { ...p, px: e.clientX, py: e.clientY, time: performance.now() };
});
video.addEventListener('pointerup', e => {
  if (!down) return;
  const p = point(e), held = Math.round(performance.now() - down.time);
  if (Math.hypot(e.clientX - down.px, e.clientY - down.py) < 8) {
    send(held > 500 ? { t: 'long', x: down.x, y: down.y } : { t: 'tap', x: down.x, y: down.y });
  } else {
    send({ t: 'swipe', x1: down.x, y1: down.y, x2: p.x, y2: p.y, ms: Math.min(2000, Math.max(60, held)) });
  }
  down = null;
});
video.addEventListener('pointercancel', () => (down = null));
video.addEventListener('dragstart', e => e.preventDefault());
video.addEventListener('resize', () => { $('screen').style.aspectRatio = `${video.videoWidth}/${video.videoHeight}`; });

for (const b of document.querySelectorAll('[data-key]')) b.onclick = () => send({ t: 'key', k: b.dataset.key });
$('textform').addEventListener('submit', e => {
  e.preventDefault();
  if ($('text').value && send({ t: 'text', s: $('text').value })) $('text').value = '';
});
$('disconnect').onclick = () => reset();
