// Visor (Meta Quest 3): recibe el WebRTC del PC y lo proyecta en una pantalla virtual WebXR.
import * as THREE from 'three';
import { Signal, $, store, sleep, clamp, fmtMbps } from './common.js';

const cfg = Object.assign(
  { width: 4, distance: 4, curve: 0.35, height: 0, stereo: 'mono', half: true, ambi: true, scale: 1.2 },
  store.get('p.cfg', {}),
);
let saveT = 0;
const saveSoon = () => { clearTimeout(saveT); saveT = setTimeout(() => store.set('p.cfg', cfg), 400); };

if (!window.isSecureContext) $('#insecure').hidden = false;

// ================= WebRTC =================
const sig = new Signal('v-' + Math.random().toString(36).slice(2, 10));
const video = $('#v');
let pc = null, pending = [], lastOfferAt = 0, remote = null;

const pill = $('#connState');
function setConn(text, cls = '') { pill.textContent = text; pill.className = 'pill ' + cls; }
sig.onstatus = (on) => { if (!on) setConn('Sin servidor', 'bad'); };

function resetPeer() {
  if (pc) { try { pc.close(); } catch { /* */ } }
  pc = null; pending = [];
}

sig.onmessage = async (m) => {
  if (m.from !== 'sender') return;
  if (m.type === 'offer') {
    lastOfferAt = performance.now();
    resetPeer();
    pc = new RTCPeerConnection({ iceServers: [], bundlePolicy: 'max-bundle' });
    remote = new MediaStream();
    pc.ontrack = (e) => {
      // Latencia mínima: sin colchón extra en el jitter buffer
      try { e.receiver.jitterBufferTarget = 0; } catch { /* */ }
      try { e.receiver.playoutDelayHint = 0; } catch { /* */ }
      remote.addTrack(e.track);
      if (video.srcObject !== remote) video.srcObject = remote;
      video.play().catch(() => {});
    };
    pc.onicecandidate = (e) => { if (e.candidate) sig.send('sender', 'candidate', e.candidate.toJSON()); };
    pc.onconnectionstatechange = () => {
      const s = pc?.connectionState;
      const map = { connected: ['Conectado', 'ok'], connecting: ['Conectando…', ''], disconnected: ['Reconectando…', 'bad'], failed: ['Fallo de conexión', 'bad'] };
      if (map[s]) setConn(...map[s]);
      $('#wait').hidden = s === 'connected';
    };
    await pc.setRemoteDescription(m.data);
    await pc.setLocalDescription(await pc.createAnswer());
    sig.send('sender', 'answer', { type: 'answer', sdp: pc.localDescription.sdp });
    for (const c of pending) await pc.addIceCandidate(c).catch(() => {});
    pending = [];
  } else if (m.type === 'candidate') {
    if (pc && pc.remoteDescription) await pc.addIceCandidate(m.data).catch(() => {});
    else pending.push(m.data);
  } else if (m.type === 'bye') {
    resetPeer();
    setConn('Reiniciando…');
    $('#wait').hidden = false;
  }
};

// Saluda al emisor hasta que haya conexión (también si el PC recarga la página)
(async () => {
  while (true) {
    const st = pc?.connectionState;
    const healthy = st === 'connected' || (pc && performance.now() - lastOfferAt < 10000 && st !== 'failed');
    if (!healthy && sig.online) {
      setConn('Esperando al emisor…');
      sig.send('sender', 'hello', { ua: navigator.userAgent.slice(0, 120) });
    }
    await sleep(2000);
  }
})();

// ================= Controles 2D =================
const ui = {
  width: [$('#width'), $('#oWidth'), (v) => v.toFixed(1) + ' m'],
  distance: [$('#distance'), $('#oDist'), (v) => v.toFixed(1) + ' m'],
  curve: [$('#curve'), $('#oCurve'), (v) => Math.round(v * 100) + ' %'],
  height: [$('#height'), $('#oHeight'), (v) => (v >= 0 ? '+' : '') + v.toFixed(2) + ' m'],
};
function syncUi() {
  for (const k in ui) { const [inp, out, f] = ui[k]; inp.value = cfg[k]; out.textContent = f(cfg[k]); }
  $('#stereo').value = cfg.stereo; $('#half').checked = cfg.half; $('#ambi').checked = cfg.ambi; $('#scale').value = String(cfg.scale);
}
for (const k in ui) {
  ui[k][0].oninput = () => { cfg[k] = +ui[k][0].value; ui[k][1].textContent = ui[k][2](cfg[k]); rebuild(); saveSoon(); };
}
$('#stereo').onchange = () => { cfg.stereo = $('#stereo').value; rebuild(); saveSoon(); };
$('#half').onchange = () => { cfg.half = $('#half').checked; rebuild(); saveSoon(); };
$('#ambi').onchange = () => { cfg.ambi = $('#ambi').checked; saveSoon(); };
$('#scale').onchange = () => { cfg.scale = +$('#scale').value; saveSoon(); };
syncUi();

$('#btnAudio').onclick = () => { video.muted = false; video.play().catch(() => {}); $('#btnAudio').textContent = 'Audio activado'; };
$('#btnFull').onclick = () => { video.muted = false; (video.requestFullscreen || video.webkitRequestFullscreen)?.call(video); };

// ================= Escena WebXR =================
const renderer = new THREE.WebGLRenderer({ antialias: true, alpha: true, powerPreference: 'high-performance' });
renderer.setPixelRatio(1);
renderer.setSize(2, 2, false);
renderer.outputColorSpace = THREE.SRGBColorSpace;
renderer.xr.enabled = true;
renderer.xr.setReferenceSpaceType('local');
renderer.domElement.className = 'xrcanvas';
document.body.appendChild(renderer.domElement);

const scene = new THREE.Scene();
const camera = new THREE.PerspectiveCamera(70, 1, 0.05, 200);
const bg = new THREE.Color(0x05060a);
scene.background = bg;

const tex = new THREE.Texture(video);
tex.colorSpace = THREE.SRGBColorSpace;
tex.magFilter = THREE.LinearFilter;
function setMipmaps(on) {
  // Para vídeo mayor que la pantalla virtual (p. ej. 4K) los mipmaps evitan el centelleo
  if (tex.generateMipmaps === on && tex.minFilter === (on ? THREE.LinearMipmapLinearFilter : THREE.LinearFilter)) return;
  tex.generateMipmaps = on;
  tex.minFilter = on ? THREE.LinearMipmapLinearFilter : THREE.LinearFilter;
  tex.anisotropy = on ? Math.min(4, renderer.capabilities.getMaxAnisotropy()) : 1;
  tex.dispose();
}
setMipmaps(false);

const mat = new THREE.MeshBasicMaterial({ map: tex, toneMapped: false, side: THREE.DoubleSide });
const group = new THREE.Group();
scene.add(group);
const meshMono = new THREE.Mesh(new THREE.BufferGeometry(), mat);
const meshL = new THREE.Mesh(new THREE.BufferGeometry(), mat);
const meshR = new THREE.Mesh(new THREE.BufferGeometry(), mat);
meshL.layers.set(1); // three.js: capa 1 = ojo izquierdo, capa 2 = ojo derecho
meshR.layers.set(2);
group.add(meshMono, meshL, meshR);

// Panel de estadísticas
const hudCanvas = document.createElement('canvas');
hudCanvas.width = 1024; hudCanvas.height = 144;
const hudCtx = hudCanvas.getContext('2d');
const hudTex = new THREE.CanvasTexture(hudCanvas);
hudTex.colorSpace = THREE.SRGBColorSpace;
const hud = new THREE.Mesh(new THREE.PlaneGeometry(1.4, 1.4 * 144 / 1024),
  new THREE.MeshBasicMaterial({ map: hudTex, transparent: true, toneMapped: false }));
group.add(hud);
let hudOn = true;

function drawHud(l1, l2) {
  const g = hudCtx;
  g.clearRect(0, 0, 1024, 144);
  g.fillStyle = 'rgba(12,14,20,0.82)';
  g.beginPath(); g.roundRect(4, 4, 1016, 136, 28); g.fill();
  g.fillStyle = '#ffb347'; g.font = '600 40px system-ui, sans-serif'; g.fillText(l1, 32, 62);
  g.fillStyle = '#c9cede'; g.font = '400 30px system-ui, sans-serif'; g.fillText(l2, 32, 112);
  hudTex.needsUpdate = true;
}
drawHud('Veyra Quest Stream', 'Esperando vídeo…');

function screenGeom(w, h, curve, dist, uv) {
  const R = curve > 0.01 ? Math.max(dist / curve, w / 5) : Infinity;
  const seg = R === Infinity ? 1 : 96;
  const pos = [], uvs = [], idx = [];
  for (let i = 0; i <= seg; i++) {
    const u = i / seg;
    let x, z;
    if (R === Infinity) { x = (u - 0.5) * w; z = 0; }
    else { const a = ((u - 0.5) * w) / R; x = R * Math.sin(a); z = R * (1 - Math.cos(a)); }
    for (let j = 0; j <= 1; j++) {
      pos.push(x, (j - 0.5) * h, z);
      uvs.push(uv[0] + (uv[2] - uv[0]) * u, uv[1] + (uv[3] - uv[1]) * j);
    }
  }
  for (let i = 0; i < seg; i++) { const a = i * 2; idx.push(a, a + 2, a + 1, a + 1, a + 2, a + 3); }
  const g = new THREE.BufferGeometry();
  g.setIndex(idx);
  g.setAttribute('position', new THREE.Float32BufferAttribute(pos, 3));
  g.setAttribute('uv', new THREE.Float32BufferAttribute(uvs, 2));
  return g;
}

function setGeom(mesh, g) { mesh.geometry.dispose(); mesh.geometry = g; }

function rebuild() {
  const vw = video.videoWidth || 1920, vh = video.videoHeight || 1080;
  let aspect = vw / vh;
  if (cfg.stereo === 'sbs' && !cfg.half) aspect /= 2;
  if (cfg.stereo === 'tb' && !cfg.half) aspect *= 2;
  const w = cfg.width, h = w / aspect;
  const mk = (uv) => screenGeom(w, h, cfg.curve, cfg.distance, uv);
  const mono = cfg.stereo === 'mono';
  meshMono.visible = mono; meshL.visible = meshR.visible = !mono;
  if (mono) setGeom(meshMono, mk([0, 0, 1, 1]));
  else if (cfg.stereo === 'sbs') { setGeom(meshL, mk([0, 0, 0.5, 1])); setGeom(meshR, mk([0.5, 0, 1, 1])); }
  else { setGeom(meshL, mk([0, 0.5, 1, 1])); setGeom(meshR, mk([0, 0, 1, 0.5])); }
  hud.position.set(0, -h / 2 - 0.16, 0.02);
  setMipmaps(vw > 2200);
  placeGroup();
}

// Anclaje: posición/orientación de la cabeza al recentrar
const anchorPos = new THREE.Vector3(0, 0, 0);
const anchorDir = new THREE.Vector3(0, 0, -1);
function placeGroup() {
  group.position.copy(anchorPos).addScaledVector(anchorDir, cfg.distance);
  group.position.y = anchorPos.y + cfg.height;
  group.lookAt(anchorPos.x, group.position.y, anchorPos.z);
}
function recenter() {
  const cam = renderer.xr.getCamera();
  cam.updateMatrixWorld(true);
  cam.getWorldPosition(anchorPos);
  cam.getWorldDirection(anchorDir);
  anchorDir.y = 0;
  if (anchorDir.lengthSq() < 1e-4) anchorDir.set(0, 0, -1);
  anchorDir.normalize();
  placeGroup();
}

video.addEventListener('resize', rebuild);
video.addEventListener('loadedmetadata', rebuild);
rebuild();

// Subida de textura solo cuando hay fotograma nuevo (con respaldo si rVFC no corre dentro de la sesión XR)
let frameReady = false, lastRvfc = 0;
function armRvfc() {
  if (!('requestVideoFrameCallback' in HTMLVideoElement.prototype)) return;
  video.requestVideoFrameCallback(() => { frameReady = true; lastRvfc = performance.now(); armRvfc(); });
}
armRvfc();
function updateTexture() {
  if (video.readyState < 2 || !video.videoWidth) return;
  if (frameReady || performance.now() - lastRvfc > 200) { tex.needsUpdate = true; frameReady = false; }
}

// Luz ambiente: el fondo del cine toma el color medio del vídeo
const ambCanvas = document.createElement('canvas');
ambCanvas.width = ambCanvas.height = 4;
const ambCtx = ambCanvas.getContext('2d', { willReadFrequently: true });
const ambTarget = new THREE.Color(0x05060a);
let ambT = 0;
function updateAmbient(now) {
  if (arMode) return;
  if (cfg.ambi && video.readyState >= 2 && now - ambT > 150) {
    ambT = now;
    try {
      ambCtx.drawImage(video, 0, 0, 4, 4);
      const d = ambCtx.getImageData(0, 0, 4, 4).data;
      let r = 0, g = 0, b = 0;
      for (let i = 0; i < d.length; i += 4) { r += d[i]; g += d[i + 1]; b += d[i + 2]; }
      const n = d.length / 4 * 255;
      ambTarget.setRGB((r / n) * 0.22 + 0.01, (g / n) * 0.22 + 0.01, (b / n) * 0.22 + 0.012, THREE.SRGBColorSpace);
    } catch { /* */ }
  } else if (!cfg.ambi) ambTarget.set(0x05060a);
  bg.lerp(ambTarget, 0.08);
}

// Mandos
const prevBtn = {};
let lastPinch = 0;
const dz = (v) => (Math.abs(v) < 0.18 ? 0 : v);
function handleInput(dt) {
  const s = renderer.xr.getSession();
  if (!s) return;
  let changed = false;
  for (const src of s.inputSources) {
    const gp = src.gamepad;
    if (!gp || src.hand) continue;
    const sx = dz(gp.axes[2] || 0), sy = dz(gp.axes[3] || 0);
    if (src.handedness === 'right') {
      if (sy) { cfg.width = clamp(cfg.width * (1 - sy * dt * 1.2), 0.8, 20); changed = true; }
      if (sx) { cfg.curve = clamp(cfg.curve + sx * dt * 0.6, 0, 1); changed = true; }
    } else if (src.handedness === 'left') {
      if (sy) { cfg.distance = clamp(cfg.distance - sy * dt * 2.5, 0.8, 20); changed = true; }
      if (sx) { cfg.height = clamp(cfg.height + sx * dt * 0.8, -2, 2); changed = true; }
    }
    for (const i of [4, 5]) {
      const key = src.handedness + i;
      const now = !!gp.buttons[i]?.pressed;
      if (now && !prevBtn[key]) onButton(src.handedness, i);
      prevBtn[key] = now;
    }
  }
  if (changed) { rebuild(); syncUi(); saveSoon(); }
}
function onButton(hand, i) {
  if (hand === 'right' && i === 4) recenter();
  else if (hand === 'right' && i === 5) { hudOn = !hudOn; hud.visible = hudOn; }
  else if (hand === 'left' && i === 4) {
    const modes = ['mono', 'sbs', 'tb'];
    cfg.stereo = modes[(modes.indexOf(cfg.stereo) + 1) % 3];
    rebuild(); syncUi(); saveSoon();
  } else if (hand === 'left' && i === 5) { video.muted = !video.muted; }
}

// Sesión XR
let arMode = false, needsRecenter = 0;
const clock = new THREE.Clock();
renderer.setAnimationLoop((t) => {
  if (!renderer.xr.isPresenting) return;
  const dt = Math.min(clock.getDelta(), 0.1);
  if (needsRecenter > 0 && --needsRecenter === 0) recenter();
  handleInput(dt);
  updateTexture();
  updateAmbient(t);
  renderer.render(scene, camera);
});

async function enterXR(mode) {
  video.muted = false;
  video.play().catch(() => {});
  try {
    renderer.xr.setFramebufferScaleFactor(cfg.scale);
    const session = await navigator.xr.requestSession(mode, { optionalFeatures: ['local-floor', 'hand-tracking'] });
    arMode = mode === 'immersive-ar';
    scene.background = arMode ? null : bg;
    renderer.setClearColor(0x000000, arMode ? 0 : 1);
    await renderer.xr.setSession(session);
    renderer.xr.setFoveation(0.3);
    needsRecenter = 4;
    clock.getDelta();
    session.addEventListener('select', () => {
      const now = performance.now();
      if (now - lastPinch < 450) { recenter(); lastPinch = 0; } else lastPinch = now;
    });
  } catch (e) {
    alert('No se pudo iniciar la sesión XR: ' + e.message);
  }
}
$('#btnVR').onclick = () => enterXR('immersive-vr');
$('#btnMR').onclick = () => enterXR('immersive-ar');

if (navigator.xr) {
  navigator.xr.isSessionSupported('immersive-vr').then((ok) => { $('#btnVR').disabled = !ok; }).catch(() => {});
  navigator.xr.isSessionSupported('immersive-ar').then((ok) => { $('#btnMR').disabled = !ok; }).catch(() => {});
}

// ================= Estadísticas =================
let last = null;
setInterval(async () => {
  if (!pc) return;
  try {
    const st = await pc.getStats();
    let iv = null, pair = null;
    st.forEach((r) => {
      if (r.type === 'inbound-rtp' && r.kind === 'video') iv = r;
      if (r.type === 'candidate-pair' && r.nominated && r.state === 'succeeded') pair = r;
    });
    if (!iv) return;
    const bps = last ? ((iv.bytesReceived - last.bytes) * 8) / ((iv.timestamp - last.ts) / 1000) : null;
    const dropped = last ? (iv.framesDropped || 0) - last.dropped : 0;
    last = { bytes: iv.bytesReceived, ts: iv.timestamp, dropped: iv.framesDropped || 0 };
    const codec = iv.codecId && st.get(iv.codecId);
    const jb = iv.jitterBufferEmittedCount ? Math.round((iv.jitterBufferDelay / iv.jitterBufferEmittedCount) * 1000) : null;
    const dec = iv.framesDecoded ? Math.round((iv.totalDecodeTime / iv.framesDecoded) * 1000 * 10) / 10 : null;
    const rtt = pair?.currentRoundTripTime != null ? Math.round(pair.currentRoundTripTime * 1000) : null;
    const res = iv.frameWidth ? `${iv.frameWidth}×${iv.frameHeight}` : '–';
    const fps = iv.framesPerSecond != null ? Math.round(iv.framesPerSecond) : '–';
    const cname = codec ? codec.mimeType.split('/')[1] : '';
    const l1 = `${res} · ${fps} fps · ${fmtMbps(bps)} · ${cname}`;
    const l2 = `RTT ${rtt ?? '–'} ms · búfer ${jb ?? '–'} ms · decodificación ${dec ?? '–'} ms · perdidos ${iv.packetsLost ?? 0} · descartados ${dropped}`;
    $('#stats').textContent = l1 + '  |  ' + l2;
    drawHud(l1, l2);
  } catch { /* */ }
}, 1000);
