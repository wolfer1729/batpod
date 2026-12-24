// Royal Enfield Tripper Pod BLE protocol (the small round navigation pod, BLE name "RE_DISP").
// Packet layouts, the CRC and the compass sector rules follow jnsdias/wazetripper
// (docs/PROTOCOL.md, TripperProtocol.java, CompassManager.java), licensed Apache-2.0.
// Not an official specification; not affiliated with Royal Enfield.

export const SERVICE_UUID = '01ff0100-ba5e-f4ee-5ca1-eb1e5e4b1ce0';
export const CHAR_UUID = '01ff0101-ba5e-f4ee-5ca1-eb1e5e4b1ce0';
export const DEVICE_NAME = 'RE_DISP';

/** CRC-16/CCITT-FALSE: poly 0x1021, init 0xFFFF, MSB first, no final XOR. */
export function crc16(bytes) {
  let crc = 0xffff;
  for (const b of bytes) {
    crc ^= (b & 0xff) << 8;
    for (let i = 0; i < 8; i++) {
      crc = crc & 0x8000 ? ((crc << 1) ^ 0x1021) & 0xffff : (crc << 1) & 0xffff;
    }
  }
  return crc;
}

/** Every packet is 20 bytes: 18 bytes of payload, then the CRC of those 18, big-endian. */
export function withCrc(first18) {
  if (first18.length !== 18) throw new Error(`expected 18 bytes, got ${first18.length}`);
  const out = new Uint8Array(20);
  out.set(first18);
  const c = crc16(first18);
  out[18] = c >> 8;
  out[19] = c & 0xff;
  return out;
}

function packet(fill) {
  const b = new Uint8Array(18);
  fill(b);
  return withCrc(b);
}

/** New phone: the Pod shows a PIN that the rider types into the app. */
export const HANDSHAKE_SHOW_PIN = packet((b) => { b[0] = 0x21; b[1] = 0x01; });
/** Phone already paired: resume without a PIN. */
export const HANDSHAKE_RESUME = packet((b) => { b[0] = 0x21; });
/** Keepalive: the Pod drops the link about 5 s after the last packet. */
export const PING_FW = packet((b) => { b[0] = 0x03; });

/** PIN confirmation: [0]=0x20, [1..6] = PIN as ASCII (at most 6 characters). */
export function pinPacket(pin) {
  return packet((b) => {
    b[0] = 0x20;
    b.set(new TextEncoder().encode(String(pin).trim()).slice(0, 6), 1);
  });
}

/** SET_TIME: [0]=0x50, [1]=hour, [2]=minute. 12 h: hour 1-12, plus 0x40 for AM. */
export function setTimePacket(hour24, minute, is12h) {
  return packet((b) => {
    b[0] = 0x50;
    if (is12h) {
      const h12 = hour24 % 12 || 12;
      b[1] = h12 | (hour24 < 12 ? 0x40 : 0);
    } else {
      b[1] = hour24;
    }
    b[2] = minute;
  });
}

/** The Pod's 8 compass directions (byte [14] of the compass screen), in 45° sectors from north. */
export const DIRECTIONS = [
  { name: 'N', code: 0x10 },
  { name: 'NE', code: 0x50 },
  { name: 'E', code: 0x20 },
  { name: 'SE', code: 0x70 },
  { name: 'S', code: 0x40 },
  { name: 'SW', code: 0x80 },
  { name: 'W', code: 0x30 },
  { name: 'NW', code: 0x60 },
];

const norm = (deg) => ((deg % 360) + 360) % 360;

/** Sector 0-7 (N, NE, E, ... NW) for a heading in degrees, 0 = north. */
export function sectorOf(bearing) {
  return Math.max(0, Math.min(7, Math.floor(norm(norm(bearing) + 22.5) / 45)));
}

/**
 * Sector with a dead zone, so the arrow does not flicker between two neighbours:
 * it only moves once the heading is more than `hysteresis` degrees from the current sector's centre.
 */
export function sectorWithHysteresis(bearing, current, hysteresis = 30.5) {
  const b = norm(bearing);
  const raw = sectorOf(b);
  if (current == null || current < 0 || raw === current) return raw;
  let diff = Math.abs(b - current * 45) % 360;
  if (diff > 180) diff = 360 - diff;
  return diff > hysteresis ? raw : current;
}

/**
 * Bottom-line clock bytes [11-13], in the scheme the Pod uses for arrival time:
 * 24 h: [hour, minute, 0]; 12 h: [hour 0-11 | 0x40 AM or 0x80 PM, minute, 0].
 */
export function clockBottomBytes(hour24, minute, is12h) {
  if (!is12h) return [hour24, minute, 0];
  return [(hour24 % 12) | (hour24 < 12 ? 0x40 : 0x80), minute, 0];
}

/**
 * Compass screen: CMD_NAVIGATE (10 11) with screen 0x41 in [2] and the direction in [14].
 * The confirmed form has [10]=00 and the bottom line [11-13] = FF FF FF.
 * `bottom` and `b10` are for the untested "time under the compass" styles.
 */
export function compassPacket(dirCode, night, bottom = null, b10 = 0) {
  return packet((b) => {
    b[0] = 0x10;
    b[1] = 0x11;
    b[2] = 0x41;
    b[6] = night ? 1 : 0;
    b[7] = 0xff;
    b[10] = b10;
    const [b11, b12, b13] = bottom || [0xff, 0xff, 0xff];
    b[11] = b11;
    b[12] = b12;
    b[13] = b13;
    b[14] = dirCode;
  });
}

/** Distance as the Pod wants it: up to 999 m in metres (unit 1), above that km × 10 (unit 2). */
export function encodeDistance(meters) {
  let v, unit;
  if (meters <= 999) { v = meters; unit = 1; } else { v = Math.floor(meters / 100); unit = 2; }
  v = Math.max(0, Math.min(Math.round(v), 0xffff));
  return [(v >> 8) & 0xff, v & 0xff, unit];
}

/** Byte [6] of a navigation screen: brighter as the turn gets close, plus 1 at night. */
export function distanceIntensity(meters, night) {
  let v = 0;
  if (meters >= 0) {
    if (meters <= 10) v = 0x50;
    else if (meters <= 20) v = 0x40;
    else if (meters <= 45) v = 0x30;
    else if (meters <= 70) v = 0x20;
    else if (meters <= 95) v = 0x10;
  }
  return v + (night ? 1 : 0);
}

/** Navigation screen: big icon [2], distance [3-5], small next icon [7] (0xFF none), bottom line [11-13]. */
export function navPacket(icon, distanceM, next, bottom, byte6) {
  return packet((b) => {
    const d = encodeDistance(Math.max(0, distanceM));
    b[0] = 0x10;
    b[1] = 0x11;
    b[2] = icon;
    [b[3], b[4], b[5]] = d;
    b[6] = byte6;
    b[7] = next;
    b[8] = 0xff;
    b[9] = 0xff;
    b[10] = 0x41;
    [b[11], b[12], b[13]] = bottom || [0xff, 0xff, 0xff];
  });
}

export function toHex(bytes) {
  return Array.from(bytes, (x) => x.toString(16).padStart(2, '0').toUpperCase()).join(' ');
}
