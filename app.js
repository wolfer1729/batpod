import * as P from './protocol.js';
import { orientationHeading, smoothAngle, pickHeading } from './heading.js';

const $ = (id) => document.getElementById(id);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// Inside the Android app, Bluetooth and sensors are done natively and this page is only the screen.
const NATIVE = window.BatpodNative || null;

const COMPASS_MS = 50000;   // "Swap to clock": compass for 50 s...
const CLOCK_MS = 10000;     // ...then the Tripper's own clock for 10 s
const REFRESH_MS = 1500;    // the compass screen must be re-sent well inside the Pod's ~5 s watchdog
const PING_MS = 2000;       // keepalive after 2 s without any packet

// ---------- settings (kept on this phone) ----------

const KEY = 'tripperCompass.settings';
const PAIRED_KEY = 'tripperCompass.paired';
const S = {
  time: 'off', source: 'auto', clock: '24', night: 'auto', allDevices: false, logPackets: false,
  pod: 'compass', nav: true, navBottom: 'eta', drive: 'auto', dial: 'dial', levelRoll: 0, levelPitch: 0,
};
try { Object.assign(S, JSON.parse(localStorage.getItem(KEY) || '{}')); } catch { /* storage unavailable */ }
const save = () => { try { localStorage.setItem(KEY, JSON.stringify(S)); } catch { /* ignore */ } };
const isPaired = () => { try { return localStorage.getItem(PAIRED_KEY) === '1'; } catch { return false; } };
const setPaired = (v) => {
  try { if (v) localStorage.setItem(PAIRED_KEY, '1'); else localStorage.removeItem(PAIRED_KEY); } catch { /* ignore */ }
};

const TIME_NOTES = {
  off: 'The Tripper shows only the compass while the app is connected. Its own clock comes back when you stop.',
  under1: 'Untested: asks the Tripper to print the time under the compass. If no time appears after a few seconds, try 2.',
  under2: 'Untested: a second way of asking for the time under the compass. If neither try works, use "Swap to clock".',
  switch: 'Shows the compass for 50 s, then the Tripper\'s own clock for about 10 s. To get its clock back, the Tripper has to drop the Bluetooth link and reconnect, so expect a short gap each minute.',
};

const POD_NOTES = {
  compass: 'The compass picture is built into the Tripper, so its look cannot be changed. The styles below draw with the Tripper\'s turn arrows instead.',
  north: 'A turn arrow points to north, the number is your heading in degrees (the Tripper prints "m" after it) and the bottom line is the clock.',
  home: 'An arrow points the way to the home you saved, with the straight-line distance and the clock. Within 30 m it shows the destination flag.',
};

const DIAL_NOTES = {
  dial: 'A classic compass card.',
  cockpit: 'Like an aircraft instrument: lean angle and pitch above a heading tape. Mount the phone upright, stop on level ground and tap "Set level here". Lean is approximate in long turns.',
  digital: 'Big heading, speed and clock.',
};

// Extra state that only the Android app sends.
const N = { gps: null, pod: '', navOn: false, navAccess: false, nav: '', navIcon: '', home: '', driveLeft: false, roll: null, pitch: null };

// ---------- log ----------

const logLines = [];
function log(msg, stamped = false) {
  const ts = new Date().toTimeString().slice(0, 8);
  logLines.push(stamped ? msg : `${ts}  ${msg}`);
  if (logLines.length > 400) logLines.shift();
  const el = $('log');
  el.textContent = logLines.join('\n');
  el.scrollTop = el.scrollHeight;
}

// ---------- heading ----------

const H = { gps: null, gpsAt: 0, speed: null, fixAt: 0, gpsErr: '', phone: null, phoneAt: 0, deg: null, src: '', sector: -1, rot: 0 };
const screenAngle = () => (screen.orientation && screen.orientation.angle) || window.orientation || 0;

function startSensors() {
  if ('geolocation' in navigator) {
    navigator.geolocation.watchPosition((p) => {
      const { heading, speed } = p.coords;
      H.speed = speed;
      H.fixAt = Date.now();
      H.gpsErr = '';
      if (heading != null && !Number.isNaN(heading) && (speed ?? 0) >= 2) { // about 7 km/h
        H.gps = heading;
        H.gpsAt = Date.now();
      }
      updateHeading();
    }, (e) => {
      H.gpsErr = e.code === 1 ? 'Location permission was refused.' : e.message;
      log('GPS: ' + H.gpsErr);
      updateHeading();
    }, { enableHighAccuracy: true, maximumAge: 0, timeout: 30000 });
  } else {
    H.gpsErr = 'This browser has no GPS access.';
  }

  const onOrientation = (e) => {
    if (e.alpha == null) return;
    const h = orientationHeading(e.alpha, e.beta || 0, e.gamma || 0, screenAngle());
    if (h == null) return;
    H.phone = smoothAngle(H.phone, h, 0.2);
    H.phoneAt = Date.now();
    updateHeading();
  };
  if ('ondeviceorientationabsolute' in window) window.addEventListener('deviceorientationabsolute', onOrientation);
  else window.addEventListener('deviceorientation', (e) => { if (e.absolute) onOrientation(e); });
}

function updateHeading() {
  const pick = pickHeading(H, S.source, Date.now());
  if (pick) {
    H.deg = pick.deg;
    H.src = pick.src;
    const sector = P.sectorWithHysteresis(pick.deg, H.sector);
    if (sector !== H.sector) {
      if (L.state === 'on') log(`Heading ${Math.round(pick.deg)}° → ${P.DIRECTIONS[sector].name}`);
      H.sector = sector;
      L.wantScreen = true;
    }
  } else {
    H.src = '';
  }
  drawSoon();
}

// ---------- dial ----------

function buildDial() {
  const parts = [];
  for (let d = 0; d < 360; d += 15) {
    const big = d % 45 === 0;
    parts.push(`<line class="tick${big ? ' big' : ''}" x1="0" y1="${big ? -146 : -144}" x2="0" y2="${big ? -126 : -134}" transform="rotate(${d})"/>`);
  }
  P.DIRECTIONS.forEach((dir, i) => {
    const a = i * 45 * Math.PI / 180;
    const r = 108;
    parts.push(`<text class="${dir.name === 'N' ? 'n' : ''}" x="${(Math.sin(a) * r).toFixed(1)}" y="${(-Math.cos(a) * r).toFixed(1)}">${dir.name}</text>`);
  });
  $('card').innerHTML = parts.join('');
}

const CK_PX = 3;   // pixels per degree of pitch
const TAPE_PX = 3; // pixels per degree of heading

function buildCockpit() {
  const h = ['<rect class="ck-sky" x="-400" y="-400" width="800" height="400"/>',
    '<rect class="ck-ground" x="-400" y="0" width="800" height="400"/>',
    '<line class="ck-line" x1="-400" x2="400" y1="0" y2="0"/>'];
  for (const p of [-20, -10, 10, 20]) {
    const y = -p * CK_PX, w = 26;
    h.push(`<line class="ck-ladder" x1="${-w}" x2="${w}" y1="${y}" y2="${y}"/>`);
    h.push(`<text class="ck-ladder-t" x="${w + 14}" y="${y}">${Math.abs(p)}</text>`);
  }
  for (const p of [-5, 5, -15, 15]) {
    h.push(`<line class="ck-ladder" x1="-10" x2="10" y1="${-p * CK_PX}" y2="${-p * CK_PX}"/>`);
  }
  $('ckHorizon').innerHTML = h.join('');

  const b = [];
  for (const a of [-60, -45, -30, -20, -10, 0, 10, 20, 30, 45, 60]) {
    const big = a % 30 === 0;
    b.push(`<line class="ck-bank" x1="0" x2="0" y1="-148" y2="${big ? -134 : -140}" transform="rotate(${a})"/>`);
  }
  $('ckBankScale').innerHTML = b.join('');

  const t = [];
  const names = { 0: 'N', 90: 'E', 180: 'S', 270: 'W' };
  for (let d = -180; d <= 540; d += 5) {
    const x = d * TAPE_PX, big = d % 10 === 0;
    t.push(`<line class="ck-tick${big ? ' big' : ''}" x1="${x}" x2="${x}" y1="100" y2="${big ? 112 : 106}"/>`);
    if (d % 30 === 0) {
      const n = ((d % 360) + 360) % 360;
      t.push(`<text class="ck-lab" x="${x}" y="130">${names[n] || String(n / 10).padStart(2, '0')}</text>`);
    }
  }
  $('ckTape').innerHTML = t.join('');
}

// Lean and pitch of a phone mounted upright, from the page's own sensor events (smooth),
// or from the Android app's numbers when this WebView gets no sensor events.
const ATT = { roll: null, pitch: null, at: 0 };
function onAttitude(e) {
  if (e.beta == null || e.gamma == null) return;
  const r = Math.PI / 180, b = e.beta * r, g = e.gamma * r;
  const ux = -Math.cos(b) * Math.sin(g), uy = Math.sin(b), uz = Math.cos(b) * Math.cos(g); // "up" in phone axes
  const roll = Math.atan2(-ux, uy) / r;
  const pitch = Math.atan2(-uz, Math.hypot(ux, uy)) / r;
  ATT.roll = ATT.roll == null ? roll : ATT.roll + 0.25 * (((roll - ATT.roll + 540) % 360) - 180);
  ATT.pitch = ATT.pitch == null ? pitch : ATT.pitch + 0.25 * (pitch - ATT.pitch);
  ATT.at = Date.now();
  if (S.dial === 'cockpit') drawSoon();
}
function attitude() {
  if (ATT.roll != null && Date.now() - ATT.at < 2000) return ATT;
  if (N.roll != null) return { roll: N.roll, pitch: N.pitch };
  return null;
}

function applyDialStyle() {
  for (const [id, name] of [['styleDial', 'dial'], ['styleCockpit', 'cockpit'], ['styleDigital', 'digital']]) {
    $(id).toggleAttribute('hidden', S.dial !== name);
  }
  $('dialNote').textContent = DIAL_NOTES[S.dial] || '';
  $('levelRow').hidden = S.dial !== 'cockpit';
  window.removeEventListener('deviceorientation', onAttitude);
  if (S.dial === 'cockpit') window.addEventListener('deviceorientation', onAttitude);
  drawSoon();
}

let drawQueued = false;
function drawSoon() {
  if (drawQueued) return;
  drawQueued = true;
  requestAnimationFrame(() => { drawQueued = false; draw(); });
}

function fmtTime(d) {
  const m = String(d.getMinutes()).padStart(2, '0');
  if (S.clock === '12') return `${d.getHours() % 12 || 12}:${m} ${d.getHours() < 12 ? 'AM' : 'PM'}`;
  return `${String(d.getHours()).padStart(2, '0')}:${m}`;
}

const signed = (v) => (v > 0 ? '+' : v < 0 ? '−' : '') + Math.abs(v);

function drawCockpit() {
  if (S.dial !== 'cockpit') return;
  const deg = H.deg != null ? ((H.deg % 360) + 360) % 360 : null;
  $('ckTape').setAttribute('transform', `translate(${deg != null ? -deg * TAPE_PX : 0},0)`);
  $('ckHdg').textContent = deg != null ? String(Math.round(deg) % 360).padStart(3, '0') : '---';
  const a = attitude();
  if (!a) {
    $('ckLean').textContent = 'LEAN --';
    $('ckPitch').textContent = 'PITCH --';
    return;
  }
  const roll = a.roll - S.levelRoll, pitch = Math.max(-40, Math.min(40, a.pitch - S.levelPitch));
  $('ckHorizon').setAttribute('transform', `rotate(${-roll}) translate(0,${pitch * CK_PX})`);
  $('ckBankPtr').setAttribute('transform', `rotate(${-roll})`);
  const lean = Math.round(Math.abs(roll));
  $('ckLean').textContent = lean === 0 ? 'LEAN 0°' : `LEAN ${lean}° ${roll > 0 ? 'R' : 'L'}`;
  $('ckPitch').textContent = `PITCH ${signed(Math.round(pitch))}°`;
}

function drawDigital() {
  if (S.dial !== 'digital') return;
  $('dgDir').textContent = H.sector >= 0 ? P.DIRECTIONS[H.sector].name : '--';
  $('dgDeg').textContent = H.deg != null ? `${Math.round(H.deg) % 360}°` : '---';
  $('dgNorth').setAttribute('transform', `rotate(${H.deg != null ? -H.deg : 0})`);
  $('dgSpeed').textContent = H.speed != null && H.speed >= 0 ? `${Math.round(H.speed * 3.6)} km/h` : '';
  $('dgTime').textContent = fmtTime(new Date());
}

function draw() {
  if (H.deg != null) {
    // Turn the card the short way round so it never spins through 360°.
    const target = -H.deg;
    H.rot += ((target - H.rot + 540) % 360) - 180;
    $('card').style.transform = `rotate(${H.rot}deg)`;
  }
  $('dirText').textContent = H.sector >= 0 ? P.DIRECTIONS[H.sector].name : '--';
  $('degText').textContent = H.deg != null
    ? `${Math.round(H.deg)}°${H.src ? (H.src === 'gps' ? ' · GPS' : ' · phone compass') : ' · last known'}`
    : 'waiting for heading';
  const showTime = S.time !== 'off' || S.pod !== 'compass';
  $('timeText').textContent = showTime ? fmtTime(new Date()) : '';
  drawCockpit();
  drawDigital();
  $('timeText').style.opacity = L.phase === 'clock' ? '1' : (S.time === 'switch' ? '0.35' : '1');

  let src;
  const kmh = H.speed != null ? Math.round(H.speed * 3.6) : null;
  if (H.src === 'gps') src = `Using GPS course · ${kmh} km/h`;
  else if (H.src === 'phone') src = S.source === 'auto' ? 'Using the phone compass until you are moving' : 'Using the phone compass';
  else if (S.source === 'gps' || (S.source === 'auto' && H.phone == null)) {
    src = H.gpsErr || (H.fixAt ? 'GPS ready · the course appears once you ride faster than 7 km/h' : 'Waiting for a GPS fix…');
  } else src = 'Waiting for the phone compass…';
  $('srcLine').textContent = src;
}

// ---------- Bluetooth link ----------

const L = {
  device: null, ch: null, state: 'idle', queue: [], busy: false, lastWrite: 0, lastScreen: 0, lastMinute: -1,
  wantScreen: false, stopping: false, reconnecting: false, phase: 'compass', phaseUntil: 0, afterReconnect: 'compass',
};

const STATUS = {
  idle: ['Not connected', ''],
  scanning: ['Looking for the Tripper…', 'busy'],
  connecting: ['Connecting…', 'busy'],
  pin: ['Enter the PIN', 'busy'],
  on: ['Connected', 'on'],
  reconnecting: ['Reconnecting…', 'busy'],
  stopping: ['Disconnecting…', 'busy'],
};

function setState(s) {
  L.state = s;
  const [text, cls] = STATUS[s] || STATUS.idle;
  const pill = $('status');
  const showing = N.navOn ? 'Showing directions'
    : ({ north: 'Showing north arrow', home: 'Showing home arrow' }[S.pod] || 'Showing compass');
  pill.textContent = s === 'on' ? (L.phase === 'compass' ? (H.sector >= 0 || N.navOn ? showing : 'Connected · waiting for heading') : 'Showing clock') : text;
  pill.className = 'pill ' + cls;
  const btn = $('connectBtn');
  btn.disabled = s === 'connecting' || s === 'stopping' || !supportOk;
  btn.textContent = s === 'idle' || s === 'connecting' ? (s === 'connecting' ? 'Connecting…' : 'Connect to Tripper') : 'Stop';
  btn.classList.toggle('stop', s !== 'idle' && s !== 'connecting');
  if (NATIVE) {
    $('hint').textContent = s === 'idle'
      ? 'Close the Royal Enfield app, turn the ignition on, then tap Connect within 30 seconds.'
      : 'Batpod keeps running with the screen off. Tap Stop to give the Tripper its clock back.';
  } else {
    $('hint').textContent = s === 'idle'
      ? 'Turn the ignition on, then tap Connect within 30 seconds and choose RE_DISP.'
      : 'Keep this app open with the screen on. If you switch apps, Chrome pauses it and the Tripper goes back to its clock.';
  }
  $('pinForm').hidden = s !== 'pin';
}

const withTimeout = (p, ms, what) => Promise.race([
  p, new Promise((_, rej) => setTimeout(() => rej(new Error(`${what} timed out`)), ms)),
]);

async function writeRaw(ch, pkt) {
  if (ch.properties.writeWithoutResponse && ch.writeValueWithoutResponse) return ch.writeValueWithoutResponse(pkt);
  if (ch.writeValueWithResponse) return ch.writeValueWithResponse(pkt);
  return ch.writeValue(pkt);
}

/** Queue a packet; writes go out one at a time, as the Pod needs. */
function send(pkt, what) {
  return new Promise((resolve, reject) => {
    L.queue.push({ pkt, what, resolve, reject });
    pump();
  });
}

async function pump() {
  if (L.busy) return;
  L.busy = true;
  while (L.queue.length) {
    const item = L.queue.shift();
    if (!L.ch) { item.reject(new Error('not connected')); continue; }
    try {
      await withTimeout(writeRaw(L.ch, item.pkt), 4000, 'write');
      L.lastWrite = Date.now();
      if (S.logPackets) log(`→ ${item.what}: ${P.toHex(item.pkt)}`);
      item.resolve();
    } catch (e) {
      log(`Could not send ${item.what}: ${e.message}`);
      item.reject(e);
    }
  }
  L.busy = false;
}

const quiet = (p) => p.catch(() => {});
const idleLink = () => !L.busy && !L.queue.length;

function clockPacket() {
  const d = new Date();
  return P.setTimePacket(d.getHours(), d.getMinutes(), S.clock === '12');
}

function compassPacketNow() {
  const d = new Date();
  const h = d.getHours();
  const night = S.night === 'night' || (S.night === 'auto' && (h >= 18 || h < 6));
  let bottom = null, b10 = 0;
  if (S.time === 'under1' || S.time === 'under2') {
    bottom = P.clockBottomBytes(h, d.getMinutes(), S.clock === '12');
    b10 = S.time === 'under2' ? 0x41 : 0;
  }
  return P.compassPacket(P.DIRECTIONS[H.sector].code, night, bottom, b10);
}

async function connect() {
  hideWarn();
  const opts = S.allDevices
    ? { acceptAllDevices: true, optionalServices: [P.SERVICE_UUID] }
    : { filters: [{ namePrefix: P.DEVICE_NAME }], optionalServices: [P.SERVICE_UUID] };
  let device;
  try {
    device = await navigator.bluetooth.requestDevice(opts);
  } catch (e) {
    if (e.name !== 'NotFoundError') showWarn('Bluetooth: ' + e.message);
    else log('No Tripper chosen. Is the ignition on? The Tripper is only visible for about 30 seconds after.');
    return;
  }
  if (L.device) L.device.removeEventListener('gattserverdisconnected', onDisconnected);
  L.device = device;
  device.addEventListener('gattserverdisconnected', onDisconnected);
  L.stopping = false;
  L.afterReconnect = 'compass';
  setState('connecting');
  log(`Connecting to ${device.name || 'device'}…`);
  try {
    await openLink();
    await handshake();
  } catch (e) {
    log('Connection failed: ' + e.message);
    showWarn('Could not connect: ' + e.message + '. Turn the ignition off and on, then try again within 30 seconds. Make sure the Royal Enfield app is not connected to the Tripper.');
    try { if (device.gatt.connected) device.gatt.disconnect(); } catch { /* ignore */ }
    L.ch = null;
    setState('idle');
  }
}

async function openLink() {
  const server = await withTimeout(L.device.gatt.connect(), 15000, 'connect');
  const service = await withTimeout(server.getPrimaryService(P.SERVICE_UUID), 8000, 'finding the Tripper service');
  L.ch = await service.getCharacteristic(P.CHAR_UUID);
  L.queue = [];
  L.lastWrite = Date.now();
  await sleep(200); // writing sooner makes the Pod drop the link
}

async function handshake() {
  if (isPaired()) {
    log('Handshake: this phone is paired, resuming.');
    await send(P.HANDSHAKE_RESUME, 'handshake (resume)');
    await sleep(200);
    await send(clockPacket(), 'set time');
    await sleep(150);
    await send(P.PING_FW, 'ping');
    await send(P.PING_FW, 'ping');
    await sleep(300);
    becomeOn();
  } else {
    log('Handshake: new phone, the Tripper should now show a PIN.');
    await send(P.HANDSHAKE_SHOW_PIN, 'handshake (show PIN)');
    setState('pin');
    $('pin').value = '';
    $('pin').focus();
  }
}

async function submitPin(pin) {
  try {
    await send(P.pinPacket(pin), 'PIN');
    setPaired(true);
    log('PIN sent. This phone is now remembered by the app.');
    await sleep(200);
    await send(clockPacket(), 'set time');
    becomeOn();
  } catch (e) {
    showWarn('Could not send the PIN: ' + e.message);
  }
}

function becomeOn() {
  const now = Date.now();
  if (S.time === 'switch' && L.afterReconnect === 'clock') {
    L.phase = 'clock';
    L.phaseUntil = now + CLOCK_MS;
    log('Tripper clock showing.');
  } else {
    L.phase = 'compass';
    L.phaseUntil = now + COMPASS_MS;
  }
  L.afterReconnect = 'compass';
  L.lastScreen = 0;
  L.wantScreen = true;
  setState('on');
  log(H.sector >= 0 ? 'Connected. Sending the compass.' : 'Connected. The compass starts as soon as there is a heading.');
  acquireWakeLock();
}

function onDisconnected() {
  L.ch = null;
  for (const q of L.queue) q.reject(new Error('disconnected'));
  L.queue = [];
  if (L.reconnecting) return; // the reconnect loop handles it
  if (L.stopping || L.state === 'idle' || L.state === 'connecting') {
    if (L.stopping) log('Disconnected. The Tripper is back on its own clock.');
    L.stopping = false;
    setState('idle');
    releaseWakeLock();
    return;
  }
  if (L.phase === 'drop') {
    log('The Tripper reset as planned. Reconnecting to show its clock.');
    L.afterReconnect = 'clock';
  } else {
    log('Lost the Tripper. Reconnecting…');
    L.afterReconnect = 'compass';
  }
  reconnect();
}

async function reconnect() {
  L.reconnecting = true;
  setState('reconnecting');
  const until = Date.now() + 90000;
  await sleep(1000);
  while (!L.stopping && Date.now() < until) {
    try {
      await openLink();
      if (L.stopping) break;
      await handshake();
      L.reconnecting = false;
      return;
    } catch (e) {
      log('Reconnect attempt failed: ' + e.message);
      L.ch = null;
      await sleep(2500);
    }
  }
  L.reconnecting = false;
  if (L.stopping && L.device && L.device.gatt.connected) {
    L.device.gatt.disconnect();
    L.ch = null;
  } else if (!L.stopping) {
    log('Gave up reconnecting. Turn the ignition off and on, then tap Connect.');
    showWarn('Lost the Tripper. Turn the ignition off and on, then tap Connect within 30 seconds.');
  }
  L.stopping = false;
  setState('idle');
  releaseWakeLock();
}

function stop() {
  if (L.state === 'idle') return;
  L.stopping = true;
  L.queue = [];
  setState('stopping');
  log('Stopping. Sending nothing more, so the Tripper drops the link and returns to its clock in about 5 s.');
  // Letting the Pod drop the link itself keeps it discoverable; closing from the phone can hide it until the next ignition.
  setTimeout(() => {
    if (!L.stopping || L.reconnecting) return; // the reconnect loop finishes the stop itself
    if (L.device && L.device.gatt.connected) {
      log('Closing the link from the phone.');
      L.device.gatt.disconnect();
    } else {
      L.stopping = false;
      setState('idle');
    }
  }, 9000);
}

// Runs 4 times a second: re-sends the screen, handles "swap to clock" and keeps the link alive.
function tick() {
  const now = Date.now();
  if (L.stopping || !L.ch) return;

  if (L.state === 'on') {
    if (S.time === 'switch') {
      if (L.phase === 'compass' && now >= L.phaseUntil && H.sector >= 0) {
        L.phase = 'drop';
        L.phaseUntil = now + 12000;
        log('Swapping to the Tripper clock: pausing the compass so the Tripper resets (about 5 s).');
        setState('on');
      } else if (L.phase === 'drop' && now >= L.phaseUntil) {
        log('The Tripper did not reset. Back to the compass.');
        L.phase = 'compass';
        L.phaseUntil = now + COMPASS_MS;
        setState('on');
      } else if (L.phase === 'clock' && now >= L.phaseUntil) {
        L.phase = 'compass';
        L.phaseUntil = now + COMPASS_MS;
        L.wantScreen = true;
        setState('on');
      }
    } else if (L.phase !== 'compass') {
      L.phase = 'compass';
      L.wantScreen = true;
      setState('on');
    }

    if (L.phase === 'compass' && H.sector >= 0 && idleLink()) {
      const minute = new Date().getMinutes();
      const timeChanged = S.time.startsWith('under') && minute !== L.lastMinute;
      if (L.wantScreen || timeChanged || now - L.lastScreen >= REFRESH_MS) {
        const first = L.lastScreen === 0;
        L.wantScreen = false;
        L.lastScreen = now;
        L.lastMinute = minute;
        quiet(send(compassPacketNow(), 'compass ' + P.DIRECTIONS[H.sector].name));
        if (first) setState('on');
      }
    }
  }

  if ((L.state === 'on' || L.state === 'pin') && idleLink() && now - L.lastWrite >= PING_MS) {
    quiet(send(P.PING_FW, 'ping'));
  }
}

// ---------- screen stay-on ----------

let wakeLock = null;
async function acquireWakeLock() {
  if (!('wakeLock' in navigator) || wakeLock || document.visibilityState !== 'visible') return;
  try {
    wakeLock = await navigator.wakeLock.request('screen');
    wakeLock.addEventListener('release', () => { wakeLock = null; });
  } catch (e) {
    log('Could not keep the screen on: ' + e.message);
  }
}
function releaseWakeLock() {
  if (wakeLock) quiet(wakeLock.release());
  wakeLock = null;
}
document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'visible') {
    if (L.state !== 'idle') acquireWakeLock();
    drawSoon();
  } else if (L.state === 'on') {
    log('App went to the background. Chrome may pause it and the Tripper would fall back to its clock.');
  }
});

// ---------- page ----------

let supportOk = true;
function showWarn(msg) { const w = $('warn'); w.textContent = msg; w.hidden = false; }
function hideWarn() { $('warn').hidden = true; }

async function checkSupport() {
  if (!window.isSecureContext) {
    supportOk = false;
    showWarn('Open this page from an https:// address. Chrome only allows Bluetooth and GPS on secure pages.');
  } else if (!navigator.bluetooth) {
    supportOk = false;
    showWarn('This browser cannot use Bluetooth. Open the page in Chrome on Android. (No iPhone browser allows Bluetooth from a web page.)');
  } else if (navigator.bluetooth.getAvailability && !(await navigator.bluetooth.getAvailability())) {
    showWarn('Bluetooth looks switched off or missing on this device. Turn it on, then reload.');
  }
  setState(L.state);
}

function bindSettings() {
  for (const name of ['time', 'source', 'clock', 'night', 'pod', 'navBottom', 'drive', 'dial']) {
    for (const r of document.querySelectorAll(`input[name="${name}"]`)) {
      r.checked = r.value === S[name];
      r.addEventListener('change', () => {
        if (!r.checked) return;
        S[name] = r.value;
        save();
        onSettingChange(name);
      });
    }
  }
  for (const id of ['allDevices', 'logPackets', 'nav']) {
    const c = $(id);
    c.checked = !!S[id];
    c.addEventListener('change', () => {
      S[id] = c.checked;
      save();
      if (NATIVE) NATIVE.setSettings(JSON.stringify(S));
    });
  }
  $('timeNote').textContent = TIME_NOTES[S.time] || '';
  $('podNote').textContent = POD_NOTES[S.pod] || '';
  $('homeRow').hidden = S.pod !== 'home';
}

function onSettingChange(name) {
  if (name === 'pod') {
    $('podNote').textContent = POD_NOTES[S.pod] || '';
    $('homeRow').hidden = S.pod !== 'home';
    setState(L.state);
  }
  if (name === 'dial') applyDialStyle();
  if (name === 'time') {
    $('timeNote').textContent = TIME_NOTES[S.time] || '';
    L.phaseUntil = Date.now() + COMPASS_MS;
    log('Time on the Tripper: ' + document.querySelector('input[name="time"]:checked + span').textContent);
  }
  if (NATIVE) {
    NATIVE.setSettings(JSON.stringify(S));
    drawSoon();
    return;
  }
  if (name === 'clock' && L.state === 'on') quiet(send(clockPacket(), 'set time'));
  if (name === 'source') updateHeading();
  L.wantScreen = true;
  drawSoon();
}

$('connectBtn').addEventListener('click', () => {
  if (NATIVE) {
    if (L.state === 'idle') NATIVE.connect();
    else NATIVE.stop();
    return;
  }
  if (L.state === 'idle') connect();
  else stop();
});

$('pinForm').addEventListener('submit', (e) => {
  e.preventDefault();
  const pin = $('pin').value.trim();
  if (!pin) return;
  if (NATIVE) NATIVE.submitPin(pin);
  else submitPin(pin);
});

$('repairBtn').addEventListener('click', async () => {
  if (NATIVE) {
    NATIVE.forgetPairing();
    return;
  }
  setPaired(false);
  log('Pairing forgotten. The next connection asks the Tripper for a new PIN.');
  if (L.state === 'on' && L.ch) {
    try {
      await send(P.HANDSHAKE_SHOW_PIN, 'handshake (show PIN)');
      setState('pin');
      $('pin').value = '';
      $('pin').focus();
    } catch (e) { log('Could not start pairing: ' + e.message); }
  }
});

$('homeBtn').addEventListener('click', () => { if (NATIVE) NATIVE.setHome(); });
$('gpsBtn').addEventListener('click', () => { if (NATIVE) NATIVE.openSettings($('gpsBtn').dataset.kind || 'app'); });
$('navAccessBtn').addEventListener('click', () => { if (NATIVE) NATIVE.openSettings('notifications'); });
$('appInfoBtn').addEventListener('click', () => { if (NATIVE) NATIVE.openSettings('app'); });
$('levelBtn').addEventListener('click', () => {
  const a = attitude();
  if (!a) { log('No tilt reading yet from this phone.'); return; }
  S.levelRoll = Math.round(a.roll * 10) / 10;
  S.levelPitch = Math.round(a.pitch * 10) / 10;
  save();
  log(`Level set (mount tilted ${signed(Math.round(S.levelPitch))}° back/forward, ${signed(Math.round(S.levelRoll))}° sideways).`);
  drawSoon();
});

$('copyLog').addEventListener('click', async () => {
  try {
    if (NATIVE) NATIVE.copyText(logLines.join('\n'));
    else await navigator.clipboard.writeText(logLines.join('\n'));
    $('copyLog').textContent = 'Copied';
  } catch {
    $('copyLog').textContent = 'Copy failed';
  }
  setTimeout(() => { $('copyLog').textContent = 'Copy log'; }, 1500);
});

// Native app: Core sends its state about 4 times a second and every log line.
function applyNative(u) {
  if (u.state === 'pin' && L.state !== 'pin') {
    $('pin').value = '';
    setTimeout(() => $('pin').focus(), 0);
  }
  H.deg = u.deg;
  H.src = u.src || '';
  H.speed = u.speed;
  H.gpsErr = u.gpsErr || '';
  H.fixAt = u.fix ? 1 : 0;
  H.phone = u.phoneSeen ? 1 : null;
  H.sector = u.sector;
  L.phase = u.phase;
  Object.assign(N, {
    gps: u.gps || null, pod: u.pod || '', navOn: !!u.navOn, navAccess: !!u.navAccess, nav: u.nav || '',
    navIcon: u.navIcon || '', home: u.home || '', driveLeft: !!u.driveLeft,
    roll: u.roll ?? null, pitch: u.pitch ?? null,
  });
  showNativeExtras();
  setState(u.state);
  if (u.btOff && u.state === 'idle') showWarn('Bluetooth is off. Turn it on, then tap Connect.');
  else hideWarn();
  drawSoon();
}

function gpsStatus(g) {
  if (!g) return ['', null];
  if (g.perm === 'none') return ['GPS: Batpod is not allowed to use location.', 'Allow location'];
  if (g.perm === 'approx') return ['GPS: Batpod only has approximate location, which never uses GPS. In Permissions > Location, turn on "Use precise location".', 'Fix in Settings'];
  if (!g.on) return ['GPS: location is switched off on this phone.', 'Turn on location'];
  if (g.age < 0 || g.age > 5) {
    const sats = g.seen > 0 ? ` ${Math.max(g.used, 0)} of ${g.seen} satellites in use.` : '';
    const last = g.age > 5 ? ` (last fix ${g.age < 120 ? g.age + ' s' : Math.round(g.age / 60) + ' min'} ago)` : '';
    return [`GPS: searching${last}…${sats} Needs open sky: it rarely works indoors.`, null];
  }
  const kmh = H.speed != null && H.speed >= 0 ? Math.round(H.speed * 3.6) : null;
  let t = `GPS: fix, accurate to ${g.acc >= 0 ? g.acc : '?'} m`;
  if (g.used > 0) t += ` · ${g.used} satellites`;
  if (kmh != null) t += ` · ${kmh} km/h`;
  if (kmh == null || kmh < 7) t += ' · the GPS course starts above 7 km/h';
  return [t, null];
}

function showNativeExtras() {
  const [gText, gBtn] = gpsStatus(N.gps);
  $('gpsRow').hidden = !gText;
  $('gpsRow').classList.toggle('bad', !!gBtn);
  $('gpsLine').textContent = gText;
  $('gpsBtn').hidden = !gBtn;
  if (gBtn) {
    $('gpsBtn').textContent = gBtn;
    $('gpsBtn').dataset.kind = gBtn === 'Turn on location' ? 'location' : 'app';
  }

  const pl = $('podLine');
  pl.textContent = N.pod ? 'On the Tripper: ' + N.pod : 'Preview of the heading. The Tripper draws its own pictures.';
  pl.classList.toggle('live', !!N.pod);

  $('navAccessText').textContent = N.navAccess
    ? 'Notification access: allowed.'
    : 'Notification access: not allowed yet. Batpod needs it to see Google Maps\' directions.';
  $('navAccessBtn').hidden = N.navAccess;
  $('appInfoBtn').hidden = N.navAccess;
  $('navAccessNote').hidden = N.navAccess;
  $('navNow').textContent = !S.nav ? 'Off.'
    : N.nav ? `Google Maps now: ${N.nav} → Tripper arrow: ${N.navIcon}`
      : N.navAccess ? 'No Google Maps navigation running right now.' : '';
  $('driveNote').textContent = `Sets which way roundabout and U-turn arrows go. Auto picks ${N.driveLeft ? 'left' : 'right'}-hand traffic from the phone's country.`;
  $('homeText').textContent = N.home ? (N.home === 'set' ? 'Home is saved.' : `Home is ${N.home}.`) : 'No home saved yet.';
}

buildDial();
buildCockpit();
bindSettings();
applyDialStyle();
setState('idle');
setInterval(drawSoon, 15000); // keep the preview clock current

if (NATIVE) {
  $('allDevicesRow').hidden = true;
  $('podSection').hidden = false;
  $('navSection').hidden = false;
  window.batpodLog = (line) => log(line, true);
  window.batpodUpdate = applyNative;
  try { JSON.parse(NATIVE.logHistory()).forEach((line) => log(line, true)); } catch { /* none yet */ }
  NATIVE.setSettings(JSON.stringify(S));
  try { applyNative(JSON.parse(NATIVE.snapshot())); } catch { draw(); }
} else {
  $('getApp').hidden = false;
  checkSupport();
  startSensors();
  draw();
  setInterval(tick, 250);
  log('Ready. Paired before: ' + (isPaired() ? 'yes' : 'no') + '.');
  if ('serviceWorker' in navigator && window.isSecureContext) {
    navigator.serviceWorker.register('sw.js').catch((e) => log('Offline mode unavailable: ' + e.message));
  }
}
