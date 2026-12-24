// Draws the app icon (an angular gunmetal-grey bat on a dark steel background) as PNG files.
// Run: node tools/make-icons.js
import fs from 'node:fs';
import zlib from 'node:zlib';

// ---------- PNG writer ----------

const crcTable = Array.from({ length: 256 }, (_, n) => {
  let c = n;
  for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
  return c >>> 0;
});
const crc32 = (buf) => {
  let c = 0xffffffff;
  for (const b of buf) c = crcTable[(c ^ b) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
};
const chunk = (type, data) => {
  const len = Buffer.alloc(4); len.writeUInt32BE(data.length);
  const td = Buffer.concat([Buffer.from(type), data]);
  const crc = Buffer.alloc(4); crc.writeUInt32BE(crc32(td));
  return Buffer.concat([len, td, crc]);
};
function png(w, h, rgba) {
  const raw = Buffer.alloc((w * 4 + 1) * h);
  for (let y = 0; y < h; y++) rgba.copy(raw, y * (w * 4 + 1) + 1, y * w * 4, (y + 1) * w * 4);
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(w, 0); ihdr.writeUInt32BE(h, 4); ihdr[8] = 8; ihdr[9] = 6;
  return Buffer.concat([Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', ihdr),
    chunk('IDAT', zlib.deflateSync(raw)), chunk('IEND', Buffer.alloc(0))]);
}

// ---------- the bat ----------

// Right half of the bat, in units where the wings span x = -1..1. Each step is a line to a
// point ([x, y]) or a curve through a control point to a point ([cx, cy, x, y]).
const RIGHT_HALF = [
  [0, -0.14],
  [0.045, -0.14],
  [0.09, -0.38],           // ear tip
  [0.145, -0.1],
  [0.62, -0.2, 1, -0.44],  // upper wing sweeping out to the wing tip
  [0.9, -0.16],
  [0.84, 0.1],             // first point under the wing
  [0.7, 0, 0.54, 0.22],    // two long scallops
  [0.36, 0.1, 0.2, 0.3],
  [0.1, 0.2, 0, 0.47],     // tail point
];

function flatten(steps) {
  const pts = [];
  for (const s of steps) {
    if (s.length === 2 || !pts.length) { pts.push(s.slice(-2)); continue; }
    const [x0, y0] = pts[pts.length - 1];
    const [cx, cy, x1, y1] = s;
    for (let i = 1; i <= 16; i++) {
      const t = i / 16, u = 1 - t;
      pts.push([u * u * x0 + 2 * u * t * cx + t * t * x1, u * u * y0 + 2 * u * t * cy + t * t * y1]);
    }
  }
  return pts;
}

// Whole outline in bat units, centred vertically.
const SHIFT_Y = -0.02;
const right = flatten(RIGHT_HALF);
const left = right.slice(1, -1).reverse().map(([x, y]) => [-x, y]);
const OUTLINE = [...right, ...left].map(([x, y]) => [x, y + SHIFT_Y]);

// ---------- colours ----------

const mix = (a, b, t) => a.map((v, i) => v + (b[i] - v) * Math.max(0, Math.min(1, t)));
const BG_LIGHT = [62, 66, 70], BG_DARK = [14, 15, 16];
const BAT_TOP = [226, 229, 232], BAT_BOTTOM = [120, 126, 132];

function background(x, y) {
  // A soft light from above, like a lamp on brushed steel.
  return mix(BG_LIGHT, BG_DARK, Math.hypot(x, y + 0.35) / 1.35);
}
// (x, y) in bat units.
function batColour(x, y) {
  const t = (y + 0.44) / 0.94;
  const sheen = Math.max(0, 1 - Math.abs(x) / 0.35) * 0.12; // brighter down the body
  return mix(mix(BAT_TOP, BAT_BOTTOM, t), [255, 255, 255], sheen);
}

// ---------- rasteriser: scanline coverage with 4×4 supersampling ----------

// scale: bat size in icon units (-1..1). withBg false leaves the rest transparent; withBat false draws only the background.
function icon(size, { scale = 0.72, withBg = true, withBat = true } = {}) {
  const ss = 4, n = size * ss;
  const cover = new Float32Array(size * size);
  const BAT = withBat ? OUTLINE.map(([x, y]) => [x * scale, y * scale]) : [];
  const edges = BAT.map((p, i) => [p, BAT[(i + 1) % BAT.length]]);
  for (let sy = 0; sy < n; sy++) {
    const y = ((sy + 0.5) / n) * 2 - 1;
    const xs = [];
    for (const [[x0, y0], [x1, y1]] of edges) {
      if ((y0 <= y) !== (y1 <= y)) xs.push(x0 + ((y - y0) / (y1 - y0)) * (x1 - x0));
    }
    xs.sort((a, b) => a - b);
    const row = Math.floor(sy / ss) * size;
    for (let k = 0; k + 1 < xs.length; k += 2) {
      const from = Math.max(0, Math.ceil(((xs[k] + 1) / 2) * n - 0.5));
      const to = Math.min(n - 1, Math.floor(((xs[k + 1] + 1) / 2) * n - 0.5));
      for (let sx = from; sx <= to; sx++) cover[row + Math.floor(sx / ss)] += 1 / (ss * ss);
    }
  }
  const buf = Buffer.alloc(size * size * 4);
  for (let py = 0; py < size; py++) {
    for (let px = 0; px < size; px++) {
      const x = ((px + 0.5) / size) * 2 - 1, y = ((py + 0.5) / size) * 2 - 1;
      const a = Math.min(1, cover[py * size + px]);
      const bat = batColour(x / scale, y / scale);
      const c = withBg ? mix(background(x, y), bat, a) : bat;
      const i = (py * size + px) * 4;
      buf[i] = c[0]; buf[i + 1] = c[1]; buf[i + 2] = c[2]; buf[i + 3] = withBg ? 255 : Math.round(a * 255);
    }
  }
  return png(size, size, buf);
}

/** Android vector drawable of the bat in white, for the notification bar. */
function vectorDrawable() {
  const p = OUTLINE.map(([x, y]) => `${(12 + x * 11).toFixed(2)},${(12 + y * 11).toFixed(2)}`);
  return `<?xml version="1.0" encoding="utf-8"?>
<!-- Generated by tools/make-icons.js -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24">
  <path android:fillColor="#FFFFFFFF" android:pathData="M${p.join(' L')} Z"/>
</vector>
`;
}

const write = (rel, data) => {
  const url = new URL(rel, new URL('../', import.meta.url));
  fs.mkdirSync(new URL('./', url), { recursive: true });
  fs.writeFileSync(url, data);
  console.log('Wrote', rel);
};

// Web app icons: the bat kept inside the maskable safe zone (radius 0.8).
for (const size of [192, 512]) write(`icons/bat-${size}.png`, icon(size));

// Android adaptive icon: 108 dp layers at xxxhdpi (432 px); the bat fits the 66 dp safe circle.
const RES = 'android/app/src/main/res/';
write(`${RES}mipmap-xxxhdpi/ic_launcher_background.png`, icon(432, { withBat: false }));
write(`${RES}mipmap-xxxhdpi/ic_launcher_foreground.png`, icon(432, { scale: 0.54, withBg: false }));
write(`${RES}drawable/ic_stat_bat.xml`, vectorDrawable());
