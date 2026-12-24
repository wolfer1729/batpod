// Draws the app icon (a compass needle on a dark dial) as PNG files. Run: node tools/make-icons.js
import fs from 'node:fs';
import zlib from 'node:zlib';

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

const BG = [11, 31, 38], RING = [44, 89, 102], NORTH = [255, 106, 61], SOUTH = [233, 241, 243];
// Point inside triangle (a, b, c)?
const inTri = (px, py, [ax, ay], [bx, by], [cx, cy]) => {
  const d1 = (px - bx) * (ay - by) - (ax - bx) * (py - by);
  const d2 = (px - cx) * (by - cy) - (bx - cx) * (py - cy);
  const d3 = (px - ax) * (cy - ay) - (cx - ax) * (py - ay);
  return !((d1 < 0 || d2 < 0 || d3 < 0) && (d1 > 0 || d2 > 0 || d3 > 0));
};
// Colour at a point, in units where the icon spans -1..1 (kept inside the maskable safe zone).
function colourAt(x, y) {
  const r = Math.hypot(x, y);
  const top = [0, -0.62], bottom = [0, 0.62], left = [-0.17, 0], right = [0.17, 0];
  if (inTri(x, y, top, left, right)) return NORTH;
  if (inTri(x, y, bottom, left, right)) return SOUTH;
  if (r > 0.66 && r < 0.74) return RING;
  return BG;
}

function icon(size) {
  const buf = Buffer.alloc(size * size * 4);
  const ss = 4;
  for (let py = 0; py < size; py++) {
    for (let px = 0; px < size; px++) {
      let rr = 0, gg = 0, bb = 0;
      for (let sy = 0; sy < ss; sy++) {
        for (let sx = 0; sx < ss; sx++) {
          const x = ((px + (sx + 0.5) / ss) / size) * 2 - 1;
          const y = ((py + (sy + 0.5) / ss) / size) * 2 - 1;
          const [r, g, b] = colourAt(x, y);
          rr += r; gg += g; bb += b;
        }
      }
      const i = (py * size + px) * 4, n = ss * ss;
      buf[i] = rr / n; buf[i + 1] = gg / n; buf[i + 2] = bb / n; buf[i + 3] = 255;
    }
  }
  return png(size, size, buf);
}

const out = new URL('../icons/', import.meta.url);
fs.mkdirSync(out, { recursive: true });
for (const size of [192, 512]) fs.writeFileSync(new URL(`icon-${size}.png`, out), icon(size));
console.log('Wrote icons/icon-192.png and icons/icon-512.png');
