// Run with: node test/protocol.test.js
// Expected bytes are the captured/verified packets from wazetripper's PacketsCheck.java.
import * as P from '../protocol.js';
import { orientationHeading, smoothAngle, pickHeading } from '../heading.js';

let fails = 0, checks = 0;
const eq = (name, got, want) => {
  checks++;
  if (got !== want) { fails++; console.log(`FAIL ${name}\n  got  ${got}\n  want ${want}`); }
};
const yes = (name, ok) => eq(name, ok ? 'yes' : 'no', 'yes');
const hex = (s) => withCrc18(s.trim().split(/\s+/).map((x) => parseInt(x, 16)));
const withCrc18 = (arr) => P.toHex(P.withCrc(Uint8Array.from(arr)));
const near = (a, b) => Math.abs(((a - b + 540) % 360) - 180) < 0.5;

// CRC
eq('crc16("123456789")', P.crc16(new TextEncoder().encode('123456789')), 0x29b1);
eq('STOP_NAV CRC', hex('10 11 1C 00 00 01 00 FF 00 00 00 00 00 00 00 00 00 00'),
  '10 11 1C 00 00 01 00 FF 00 00 00 00 00 00 00 00 00 00 F7 82');
eq('idle screen CRC', hex('10 11 3C 00 00 04 40 15 00 00 41 00 04 03 00 00 00 00'),
  '10 11 3C 00 00 04 40 15 00 00 41 00 04 03 00 00 00 00 10 50');

// Fixed packets
eq('PING_FW', P.toHex(P.PING_FW), '03 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 45 D9');
eq('HANDSHAKE_RESUME', P.toHex(P.HANDSHAKE_RESUME), '21 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 40 45');
eq('HANDSHAKE_SHOW_PIN', P.toHex(P.HANDSHAKE_SHOW_PIN), '21 01 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 50 A7');

// PIN
eq('PIN 1234', P.toHex(P.pinPacket('1234').slice(0, 7)), '20 31 32 33 34 00 00');
eq('PIN truncated to 6', P.toHex(P.pinPacket('12345678').slice(0, 8)), '20 31 32 33 34 35 36 00');

// SET_TIME
eq('SET_TIME 13:55 12h', P.toHex(P.setTimePacket(13, 55, true)), '50 01 37 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 51 A8');
eq('SET_TIME 13:54 12h', P.toHex(P.setTimePacket(13, 54, true)), '50 01 36 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 F9 8C');
eq('SET_TIME 24h raw hour', P.setTimePacket(13, 55, false)[1], 13);
eq('SET_TIME 09:05 AM', P.setTimePacket(9, 5, true)[1], 0x49);
eq('SET_TIME midnight', P.setTimePacket(0, 0, true)[1], 0x4c);
eq('SET_TIME noon', P.setTimePacket(12, 0, true)[1], 0x0c);

// Compass screen (captured on the Pod)
const code = (n) => P.DIRECTIONS.find((d) => d.name === n).code;
eq('compass SE night', P.toHex(P.compassPacket(code('SE'), true)), '10 11 41 00 00 00 01 FF 00 00 00 FF FF FF 70 00 00 00 CE D1');
eq('compass SW night', P.toHex(P.compassPacket(code('SW'), true)), '10 11 41 00 00 00 01 FF 00 00 00 FF FF FF 80 00 00 00 51 9C');
eq('compass NE night', P.toHex(P.compassPacket(code('NE'), true)), '10 11 41 00 00 00 01 FF 00 00 00 FF FF FF 50 00 00 00 F9 9F');
eq('compass N night', P.toHex(P.compassPacket(code('N'), true)), '10 11 41 00 00 00 01 FF 00 00 00 FF FF FF 10 00 00 00 97 03');
eq('compass N day', P.toHex(P.compassPacket(code('N'), false)), '10 11 41 00 00 00 00 FF 00 00 00 FF FF FF 10 00 00 00 94 76');

// Experimental: time in the bottom line
const t = P.compassPacket(code('E'), false, P.clockBottomBytes(14, 5, false), 0x41);
eq('compass + time bytes', P.toHex(t.slice(0, 18)), '10 11 41 00 00 00 00 FF 00 00 41 0E 05 00 20 00 00 00');
eq('bottom clock 12h PM', P.clockBottomBytes(13, 7, true).join(), [0x81, 7, 0].join());
eq('bottom clock 12h AM', P.clockBottomBytes(9, 30, true).join(), [0x49, 30, 0].join());

// Navigation screen (real packets from a wazetripper ride log)
eq('distance 0', P.encodeDistance(0).join(), '0,0,1');
eq('distance 999 m', P.encodeDistance(999).join(), [3, 0xe7, 1].join());
eq('distance 1000 -> 1.0 km', P.encodeDistance(1000).join(), [0, 10, 2].join());
eq('distance 2942 -> 2.9 km', P.encodeDistance(2942).join(), [0, 0x1d, 2].join());
eq('distance capped', P.encodeDistance(99999999).join(), [0xff, 0xff, 2].join());
const tot = [0x00, 0x19, 0x02];
eq('nav left 167 m night', P.toHex(P.navPacket(0x14, 167, 0xff, tot, 0x01)), '10 11 14 00 A7 01 01 FF FF FF 41 00 19 02 00 00 00 00 19 1A');
eq('nav left 0 m', P.toHex(P.navPacket(0x14, 0, 0xff, tot, 0x01)), '10 11 14 00 00 01 01 FF FF FF 41 00 19 02 00 00 00 00 A3 AD');
eq('nav time left 8 min', P.toHex(P.navPacket(0x14, 166, 0xff, [0, 8, 0], 0x01)), '10 11 14 00 A6 01 01 FF FF FF 41 00 08 00 00 00 00 00 79 DC');
eq('nav arrival 24h 17:28', P.toHex(P.navPacket(0x00, 68, 0xff, P.clockBottomBytes(17, 28, false), 0x21)), '10 11 00 00 44 01 21 FF FF FF 41 11 1C 00 00 00 00 00 30 57');
eq('nav arrival 12h 5:28 PM', P.toHex(P.navPacket(0x00, 68, 0xff, P.clockBottomBytes(17, 28, true), 0x21)), '10 11 00 00 44 01 21 FF FF FF 41 85 1C 00 00 00 00 00 6D 13');
eq('intensity 68 m night', P.distanceIntensity(68, true), 0x21);
eq('intensity far day', P.distanceIntensity(500, false), 0);
eq('intensity 8 m', P.distanceIntensity(8, false), 0x50);

// Sectors
const dir =(b) => P.DIRECTIONS[P.sectorOf(b)].name;
for (const [b, n] of [[141, 'SE'], [235, 'SW'], [51, 'NE'], [10, 'N'], [22.4, 'N'], [22.6, 'NE'],
  [359.9, 'N'], [90, 'E'], [180, 'S'], [270, 'W'], [315, 'NW'], [-10, 'N'], [370, 'N']]) {
  eq(`heading ${b} -> ${n}`, dir(b), n);
}
eq('hysteresis holds N at 30', P.sectorWithHysteresis(30, 0), 0);
eq('hysteresis moves to NE at 31', P.sectorWithHysteresis(31, 0), 1);
eq('hysteresis holds N at 330', P.sectorWithHysteresis(330, 0), 0);
eq('hysteresis moves to NW at 329', P.sectorWithHysteresis(329, 0), 7);
eq('hysteresis first reading', P.sectorWithHysteresis(100, -1), 2);

// Phone orientation -> heading
yes('flat, top north', near(orientationHeading(0, 0, 0), 0));
yes('flat, top east (alpha 270)', near(orientationHeading(270, 0, 0), 90));
yes('flat, landscape screen', near(orientationHeading(270, 0, 0, 90), 180));
yes('upright mount, back east', near(orientationHeading(270, 90, 0), 90));
yes('upright mount, back south-west', near(orientationHeading(135, 90, 0), 225));
yes('smooth across north', near(smoothAngle(350, 10, 0.5), 0));
eq('auto prefers fresh GPS', pickHeading({ gps: 90, gpsAt: 1000, phone: 10, phoneAt: 1000 }, 'auto', 2000).src, 'gps');
eq('auto falls back to phone', pickHeading({ gps: 90, gpsAt: 0, phone: 10, phoneAt: 9000 }, 'auto', 10000).src, 'phone');
eq('gps only, stale', pickHeading({ gps: 90, gpsAt: 0, phone: 10, phoneAt: 9000 }, 'gps', 10000), null);

console.log(fails ? `\n${fails} of ${checks} checks FAILED` : `All ${checks} checks passed`);
process.exit(fails ? 1 : 0);
