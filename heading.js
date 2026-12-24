// Where the bike is pointing: GPS course while moving, the phone's own compass otherwise.

const D = Math.PI / 180;

/**
 * Compass heading (0 = north, clockwise) from a deviceorientationabsolute event.
 * Phone upright in a handlebar mount (screen facing the rider): the back of the phone points forward.
 * Phone lying flat: the top of the screen points forward.
 * Returns null when the phone is held so that no direction is clear.
 */
export function orientationHeading(alpha, beta, gamma, screenAngle = 0) {
  const a = alpha * D, b = beta * D, g = gamma * D;
  const cA = Math.cos(a), sA = Math.sin(a);
  const cB = Math.cos(b), sB = Math.sin(b);
  const cG = Math.cos(g), sG = Math.sin(g);
  // Columns of R = Rz(alpha)·Rx(beta)·Ry(gamma): the device's axes in east / north / up.
  const x = [cA * cG - sA * sB * sG, sA * cG + cA * sB * sG];
  const y = [-sA * cB, cA * cB];
  const z = [cA * sG + sA * sB * cG, sA * sG - cA * sB * cG, cB * cG];
  let f;
  if (Math.abs(z[2]) < 0.7) {
    f = [-z[0], -z[1]];
  } else {
    const k = ((Math.round(screenAngle / 90) % 4) + 4) % 4;
    f = [y, x, [-y[0], -y[1]], [-x[0], -x[1]]][k];
  }
  if (Math.hypot(f[0], f[1]) < 0.2) return null;
  return (Math.atan2(f[0], f[1]) / D + 360) % 360;
}

/** Move `prev` a fraction `k` of the way to `next`, the short way round the circle. */
export function smoothAngle(prev, next, k) {
  if (prev == null) return next;
  const d = ((next - prev + 540) % 360) - 180;
  return (prev + k * d + 360) % 360;
}

/**
 * Pick the heading to use. `h` holds the latest readings:
 * { gps, gpsAt, phone, phoneAt } (degrees and Date.now() stamps).
 * source: 'auto' | 'gps' | 'phone'. Returns { deg, src } or null.
 */
export function pickHeading(h, source, now) {
  const gps = h.gps != null && now - h.gpsAt < 4000 ? { deg: h.gps, src: 'gps' } : null;
  const phone = h.phone != null && now - h.phoneAt < 2000 ? { deg: h.phone, src: 'phone' } : null;
  if (source === 'gps') return gps;
  if (source === 'phone') return phone;
  return gps || phone;
}
