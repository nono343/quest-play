// Emisor (PC): captura la salida de Veyra y la envía por WebRTC a uno o varios Quest.
import { Signal, $, store, fmtMbps } from './common.js';

const S = {
  bitrate: store.get('s.bitrate', 50),
  fps: store.get('s.fps', 60),
  codec: store.get('s.codec', 'H264'),
  prio: store.get('s.prio', 'maintain-framerate'),
};
const save = () => { for (const k in S) store.set('s.' + k, S[k]); };

const sig = new Signal('sender');
const outStream = new MediaStream(); // msid común para que el visor reciba vídeo+audio juntos
const peers = new Map(); // id -> { pc, vt, at, created, pending, last, stats }
let vTrack = null, aTrack = null, srcStream = null, testTimer = null;

// ---------- UI ----------
const sigPill = $('#sigState');
sig.onstatus = (on) => { sigPill.textContent = on ? 'Servidor conectado' : 'Sin servidor'; sigPill.className = 'pill ' + (on ? 'ok' : 'bad'); };

const brIn = $('#bitrate'), brOut = $('#brOut');
brIn.value = S.bitrate; brOut.textContent = S.bitrate + ' Mbps';
brIn.oninput = () => { S.bitrate = +brIn.value; brOut.textContent = S.bitrate + ' Mbps'; };
brIn.onchange = () => { save(); peers.forEach(applyParams); };

const fpsSel = $('#fps');
fpsSel.value = String(S.fps);
fpsSel.onchange = async () => {
  S.fps = +fpsSel.value; save();
  if (vTrack && !testTimer) { try { await vTrack.applyConstraints({ frameRate: { ideal: S.fps, max: S.fps } }); } catch { /* no soportado */ } }
  peers.forEach(applyParams);
};

const prioSel = $('#prio');
prioSel.value = S.prio;
prioSel.onchange = () => { S.prio = prioSel.value; save(); setHint(); peers.forEach(applyParams); };

const codecSel = $('#codec');
const caps = (window.RTCRtpSender?.getCapabilities?.('video')?.codecs) || [];
const codecNames = [...new Set(caps.map((c) => c.mimeType.split('/')[1]))]
  .filter((n) => !['rtx', 'red', 'ulpfec', 'flexfec-03'].includes(n.toLowerCase()));
const order = ['H264', 'H265', 'AV1', 'VP9', 'VP8'];
codecNames.sort((a, b) => (order.indexOf(a) + 99) % 99 - (order.indexOf(b) + 99) % 99);
for (const n of codecNames) codecSel.add(new Option(n === 'H265' ? 'H265 (HEVC)' : n, n));
if (!codecNames.includes(S.codec) && codecNames.length) S.codec = codecNames[0];
codecSel.value = S.codec;
codecSel.onchange = () => {
  S.codec = codecSel.value; save();
  // Cambiar de códec exige renegociar: se reinician los visores (vuelven a conectar solos)
  for (const id of [...peers.keys()]) { closePeer(id); sig.send(id, 'bye', {}); }
};

fetch('/api/info').then((r) => r.json()).then((i) => {
  const l = (i.ips || []).map((ip) => `<code>https://${ip}:${i.https}/player.html</code>`).join(' · ');
  if (l) $('#urls').innerHTML = 'En el navegador del Quest abre: ' + l + ' (acepta el aviso del certificado la primera vez).';
}).catch(() => {});

// ---------- Fuentes ----------
function setHint() {
  if (vTrack && 'contentHint' in vTrack) vTrack.contentHint = S.prio === 'maintain-resolution' ? 'detail' : 'motion';
}

function setSource(stream, label) {
  if (srcStream && srcStream !== stream) srcStream.getTracks().forEach((t) => t.stop());
  if (testTimer) { clearInterval(testTimer); testTimer = null; }
  srcStream = stream;
  vTrack = stream.getVideoTracks()[0] || null;
  aTrack = stream.getAudioTracks()[0] || null;
  setHint();
  for (const t of outStream.getTracks()) outStream.removeTrack(t);
  if (vTrack) outStream.addTrack(vTrack);
  if (aTrack) outStream.addTrack(aTrack);
  $('#preview').srcObject = stream;
  if (vTrack) vTrack.onended = () => { $('#srcInfo').textContent = 'La fuente se ha detenido'; };
  for (const p of peers.values()) {
    p.vt.sender.replaceTrack(vTrack).catch(console.warn);
    p.at.sender.replaceTrack(aTrack).catch(console.warn);
  }
  const st = vTrack?.getSettings?.() || {};
  $('#srcInfo').textContent = `${label} · ${st.width || '?'}×${st.height || '?'} @ ${Math.round(st.frameRate || 0) || '?'} fps · audio: ${aTrack ? 'sí' : 'no'}`;
}

$('#btnScreen').onclick = async () => {
  try {
    const s = await navigator.mediaDevices.getDisplayMedia({
      video: { frameRate: { ideal: S.fps, max: S.fps }, width: { max: 3840 }, height: { max: 2160 } },
      audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: false, suppressLocalAudioPlayback: false },
      systemAudio: 'include', windowAudio: 'system', selfBrowserSurface: 'exclude', surfaceSwitching: 'include',
    });
    setSource(s, 'Pantalla/ventana');
  } catch (e) { $('#srcInfo').textContent = 'Captura cancelada: ' + e.message; }
};

$('#btnCams').onclick = async () => {
  $('#camBox').hidden = false;
  try { (await navigator.mediaDevices.getUserMedia({ video: true, audio: true })).getTracks().forEach((t) => t.stop()); }
  catch { /* sin permiso: se listan sin nombre */ }
  const devs = await navigator.mediaDevices.enumerateDevices();
  const camSel = $('#camSel'), micSel = $('#micSel');
  camSel.length = 0; micSel.length = 1;
  for (const d of devs) {
    if (d.kind === 'videoinput') camSel.add(new Option(d.label || 'Cámara', d.deviceId));
    if (d.kind === 'audioinput') micSel.add(new Option(d.label || 'Entrada de audio', d.deviceId));
  }
  const veyra = [...camSel.options].find((o) => /veyra/i.test(o.text));
  if (veyra) camSel.value = veyra.value;
};

$('#btnCamStart').onclick = async () => {
  const mic = $('#micSel').value;
  try {
    const s = await navigator.mediaDevices.getUserMedia({
      video: { deviceId: { exact: $('#camSel').value }, width: { ideal: 3840 }, height: { ideal: 2160 }, frameRate: { ideal: S.fps } },
      audio: mic ? { deviceId: { exact: mic }, echoCancellation: false, noiseSuppression: false, autoGainControl: false, channelCount: 2 } : false,
    });
    setSource(s, $('#camSel').selectedOptions[0]?.text || 'Cámara');
  } catch (e) { $('#srcInfo').textContent = 'No se pudo abrir la cámara: ' + e.message; }
};

// Patrón de prueba: comprueba la conexión con el Quest sin Veyra
$('#btnTest').onclick = () => {
  const c = document.createElement('canvas'); c.width = 1920; c.height = 1080;
  const g = c.getContext('2d');
  const s = c.captureStream(S.fps);
  setSource(s, 'Patrón de prueba');
  let f = 0;
  testTimer = setInterval(() => {
    f++;
    const t = f / S.fps;
    const grd = g.createLinearGradient(0, 0, 1920, 1080);
    grd.addColorStop(0, `hsl(${(t * 40) % 360},70%,35%)`); grd.addColorStop(1, `hsl(${(t * 40 + 120) % 360},70%,20%)`);
    g.fillStyle = grd; g.fillRect(0, 0, 1920, 1080);
    g.fillStyle = '#fff'; g.font = '700 120px system-ui'; g.textAlign = 'center';
    g.fillText('Veyra Quest Stream', 960, 470);
    g.font = '500 64px ui-monospace, monospace';
    g.fillText(new Date().toLocaleTimeString() + '.' + String(Date.now() % 1000).padStart(3, '0'), 960, 590);
    const x = 960 + Math.sin(t * 2) * 800;
    g.beginPath(); g.arc(x, 800, 60, 0, Math.PI * 2); g.fillStyle = '#ffb347'; g.fill();
    for (let i = 0; i < 16; i++) { g.fillStyle = i % 2 ? '#000' : '#fff'; g.fillRect(i * 120, 1040, 120, 40); }
  }, 1000 / S.fps);
};

// ---------- WebRTC ----------
function codecOrder() {
  const want = S.codec.toLowerCase();
  const score = (c) => {
    const n = c.mimeType.split('/')[1].toLowerCase();
    if (n !== want) return 0;
    let s = 10;
    if (n === 'h264') { // High profile + packetization-mode=1 primero
      if (/profile-level-id=64/i.test(c.sdpFmtpLine || '')) s += 3;
      if (/packetization-mode=1/.test(c.sdpFmtpLine || '')) s += 2;
    }
    return s;
  };
  return [...caps].sort((a, b) => score(b) - score(a));
}

function mungeAnswer(sdp) {
  // Arranque rápido del control de congestión en red local
  const kbps = Math.round(S.bitrate * 1000);
  let inVideo = false;
  return sdp.split('\r\n').map((l) => {
    if (l.startsWith('m=')) inVideo = l.startsWith('m=video');
    if (inVideo && l.startsWith('a=fmtp:') && !/apt=/.test(l) && !l.includes('x-google')) {
      return `${l};x-google-start-bitrate=${Math.round(kbps * 0.6)};x-google-min-bitrate=${Math.min(3000, kbps)}`;
    }
    return l;
  }).join('\r\n');
}

async function applyParams(p) {
  const s = p.vt.sender;
  const prm = s.getParameters();
  if (!prm.encodings || !prm.encodings.length) prm.encodings = [{}];
  Object.assign(prm.encodings[0], { maxBitrate: S.bitrate * 1e6, maxFramerate: S.fps, priority: 'high', networkPriority: 'high' });
  prm.degradationPreference = S.prio;
  try { await s.setParameters(prm); }
  catch {
    delete prm.degradationPreference;
    try { await s.setParameters(prm); } catch (e) { console.warn('setParameters', e); }
  }
}

function closePeer(id) {
  const p = peers.get(id);
  if (p) { try { p.pc.close(); } catch { /* ya cerrado */ } peers.delete(id); }
  renderPeers();
}

async function createPeer(id) {
  closePeer(id);
  const pc = new RTCPeerConnection({ iceServers: [], bundlePolicy: 'max-bundle' });
  const vt = pc.addTransceiver(vTrack || 'video', { direction: 'sendonly', streams: [outStream] });
  const at = pc.addTransceiver(aTrack || 'audio', { direction: 'sendonly', streams: [outStream] });
  try { vt.setCodecPreferences(codecOrder()); } catch (e) { console.warn('codecs', e); }
  const p = { id, pc, vt, at, created: performance.now(), pending: [], last: null, stats: {} };
  peers.set(id, p);
  pc.onicecandidate = (e) => { if (e.candidate) sig.send(id, 'candidate', e.candidate.toJSON()); };
  pc.onconnectionstatechange = () => {
    renderPeers();
    if (pc.connectionState === 'failed') closePeer(id);
  };
  await pc.setLocalDescription(await pc.createOffer());
  sig.send(id, 'offer', { type: 'offer', sdp: pc.localDescription.sdp });
  renderPeers();
}

sig.onmessage = async (m) => {
  const p = peers.get(m.from);
  switch (m.type) {
    case 'hello':
      if (p && (p.pc.connectionState === 'connected' || performance.now() - p.created < 10000)) return;
      await createPeer(m.from);
      break;
    case 'answer':
      if (!p) return;
      await p.pc.setRemoteDescription({ type: 'answer', sdp: mungeAnswer(m.data.sdp) });
      for (const c of p.pending) await p.pc.addIceCandidate(c).catch(() => {});
      p.pending = [];
      await applyParams(p);
      break;
    case 'candidate':
      if (!p) return;
      if (!p.pc.remoteDescription) p.pending.push(m.data);
      else await p.pc.addIceCandidate(m.data).catch((e) => console.warn('ice', e));
      break;
    case 'bye':
      closePeer(m.from);
      break;
  }
};

// ---------- Estadísticas ----------
const stateEs = { new: 'nuevo', connecting: 'conectando', connected: 'conectado', disconnected: 'desconectado', failed: 'fallo', closed: 'cerrado' };
const limitEs = { none: '—', bandwidth: 'ancho de banda', cpu: 'CPU/codificador', other: 'otro' };

function renderPeers() {
  const tb = $('#peers');
  if (!peers.size) { tb.innerHTML = '<tr><td colspan="8" class="hint">Nadie conectado todavía</td></tr>'; return; }
  tb.innerHTML = [...peers.values()].map((p) => {
    const s = p.stats;
    return `<tr><td>${p.id}${s.addr ? ' · ' + s.addr : ''}</td><td>${stateEs[p.pc.connectionState] || p.pc.connectionState}</td>
      <td>${s.res || '–'}</td><td>${s.fps ?? '–'}</td><td>${fmtMbps(s.bps)}</td><td>${s.codec || '–'}</td>
      <td>${limitEs[s.limit] || s.limit || '–'}</td><td>${s.rtt != null ? s.rtt + ' ms' : '–'}</td></tr>`;
  }).join('');
}

setInterval(async () => {
  for (const p of peers.values()) {
    try {
      const st = await p.pc.getStats();
      let ov = null, pair = null;
      st.forEach((r) => {
        if (r.type === 'outbound-rtp' && r.kind === 'video') ov = r;
        if (r.type === 'candidate-pair' && r.nominated && r.state === 'succeeded') pair = r;
      });
      if (ov) {
        if (p.last) p.stats.bps = ((ov.bytesSent - p.last.bytes) * 8) / ((ov.timestamp - p.last.ts) / 1000);
        p.last = { bytes: ov.bytesSent, ts: ov.timestamp };
        p.stats.res = ov.frameWidth ? `${ov.frameWidth}×${ov.frameHeight}` : null;
        p.stats.fps = ov.framesPerSecond != null ? Math.round(ov.framesPerSecond) : null;
        p.stats.limit = ov.qualityLimitationReason;
        const c = ov.codecId && st.get(ov.codecId);
        p.stats.codec = (c ? c.mimeType.split('/')[1] : '') + (ov.encoderImplementation ? ' · ' + ov.encoderImplementation : '') +
          (ov.powerEfficientEncoder ? ' (HW)' : '');
      }
      if (pair) {
        p.stats.rtt = pair.currentRoundTripTime != null ? Math.round(pair.currentRoundTripTime * 1000) : null;
        const rc = st.get(pair.remoteCandidateId);
        p.stats.addr = rc?.address || '';
      }
    } catch { /* conexión cerrándose */ }
  }
  renderPeers();
}, 1000);
