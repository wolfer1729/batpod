package com.batpod.app;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Tripper Pod Bluetooth packets: the Java twin of protocol.js (same bytes, same tests).
 * Packet layouts come from jnsdias/wazetripper (Apache-2.0); see NOTICE.md.
 */
final class Protocol {
    private Protocol() {
    }

    static final UUID SERVICE = UUID.fromString("01FF0100-BA5E-F4EE-5CA1-EB1E5E4B1CE0");
    static final UUID CHAR = UUID.fromString("01FF0101-BA5E-F4EE-5CA1-EB1E5E4B1CE0");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    static final String DEVICE_NAME = "RE_DISP";

    static final String[] DIR_NAMES = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
    private static final int[] DIR_CODES = {0x10, 0x50, 0x20, 0x70, 0x40, 0x80, 0x30, 0x60};

    /** CRC-16/CCITT-FALSE over the first 18 bytes. */
    static int crc16(byte[] b, int len) {
        int crc = 0xFFFF;
        for (int k = 0; k < len; k++) {
            crc ^= (b[k] & 0xFF) << 8;
            for (int i = 0; i < 8; i++) {
                crc = (crc & 0x8000) != 0 ? ((crc << 1) ^ 0x1021) & 0xFFFF : (crc << 1) & 0xFFFF;
            }
        }
        return crc;
    }

    private static byte[] finish(byte[] p18) {
        byte[] out = new byte[20];
        System.arraycopy(p18, 0, out, 0, 18);
        int c = crc16(p18, 18);
        out[18] = (byte) (c >> 8);
        out[19] = (byte) c;
        return out;
    }

    private static byte[] packet(int... head) {
        byte[] b = new byte[18];
        for (int i = 0; i < head.length; i++) b[i] = (byte) head[i];
        return finish(b);
    }

    static final byte[] HANDSHAKE_SHOW_PIN = packet(0x21, 0x01);
    static final byte[] HANDSHAKE_RESUME = packet(0x21);
    static final byte[] PING_FW = packet(0x03);

    static byte[] pin(String pin) {
        byte[] b = new byte[18];
        b[0] = 0x20;
        byte[] t = pin.trim().getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(t, 0, b, 1, Math.min(6, t.length));
        return finish(b);
    }

    static byte[] setTime(int hour24, int minute, boolean is12h) {
        byte[] b = new byte[18];
        b[0] = 0x50;
        if (is12h) {
            int h12 = hour24 % 12 == 0 ? 12 : hour24 % 12;
            b[1] = (byte) (h12 | (hour24 < 12 ? 0x40 : 0));
        } else {
            b[1] = (byte) hour24;
        }
        b[2] = (byte) minute;
        return finish(b);
    }

    private static double norm(double d) {
        return ((d % 360) + 360) % 360;
    }

    static int sectorOf(double bearing) {
        int s = (int) Math.floor(norm(norm(bearing) + 22.5) / 45);
        return Math.max(0, Math.min(7, s));
    }

    /** Only move to a neighbouring direction once the heading is 30.5° past the current one's centre. */
    static int sectorWithHysteresis(double bearing, int current) {
        double b = norm(bearing);
        int raw = sectorOf(b);
        if (current < 0 || raw == current) return raw;
        double diff = Math.abs(b - current * 45) % 360;
        if (diff > 180) diff = 360 - diff;
        return diff > 30.5 ? raw : current;
    }

    /** Bottom-line clock bytes, in the scheme the Pod uses for arrival time. */
    static int[] clockBottom(int hour24, int minute, boolean is12h) {
        if (!is12h) return new int[]{hour24, minute, 0};
        return new int[]{(hour24 % 12) | (hour24 < 12 ? 0x40 : 0x80), minute, 0};
    }

    /** Compass screen; bottom == null and b10 == 0 is the form confirmed on the Pod. */
    static byte[] compass(int sector, boolean night, int[] bottom, int b10) {
        byte[] b = new byte[18];
        b[0] = 0x10;
        b[1] = 0x11;
        b[2] = 0x41;
        b[6] = (byte) (night ? 1 : 0);
        b[7] = (byte) 0xFF;
        b[10] = (byte) b10;
        int[] bt = bottom != null ? bottom : new int[]{0xFF, 0xFF, 0xFF};
        b[11] = (byte) bt[0];
        b[12] = (byte) bt[1];
        b[13] = (byte) bt[2];
        b[14] = (byte) DIR_CODES[sector];
        return finish(b);
    }

    // ---------- navigation screen ----------

    // Icon codes the Pod draws (byte [2] big icon, [7] small next icon); see wazetripper docs/PROTOCOL.md.
    static final int ICON_DESTINATION = 0x00, ICON_DEST_LEFT = 0x01, ICON_DEST_RIGHT = 0x02;
    static final int ICON_FORK_RIGHT = 0x05, ICON_FORK_LEFT = 0x06, ICON_STRAIGHT = 0x09;
    static final int ICON_ROUNDABOUT_CW = 0x0A, ICON_ROUNDABOUT_CCW = 0x31;
    static final int ICON_LEFT = 0x14, ICON_RIGHT = 0x15, ICON_SHARP_LEFT = 0x16, ICON_SHARP_RIGHT = 0x17;
    static final int ICON_SLIGHT_LEFT = 0x18, ICON_SLIGHT_RIGHT = 0x19, ICON_UTURN_CW = 0x1A, ICON_MERGE = 0x1B;
    static final int ICON_KEEP_RIGHT = 0x27, ICON_KEEP_LEFT = 0x28, ICON_EXIT_RIGHT = 0x2D, ICON_EXIT_LEFT = 0x2E;
    static final int ICON_UTURN_CCW = 0x3D, ICON_FERRY = 0x3E, ICON_NONE = 0xFF;

    /** Up to 999 m in metres (unit 1), above that in "km × 10" (unit 2). */
    static int[] encodeDistance(int meters) {
        int v, unit;
        if (meters <= 999) {
            v = meters;
            unit = 1;
        } else {
            v = meters / 100;
            unit = 2;
        }
        v = Math.max(0, Math.min(v, 0xFFFF));
        return new int[]{(v >> 8) & 0xFF, v & 0xFF, unit};
    }

    /** Byte [6]: brighter as the turn gets close, plus 1 at night. */
    static int distanceIntensity(int meters, boolean night) {
        int v;
        if (meters < 0) v = 0;
        else if (meters <= 10) v = 0x50;
        else if (meters <= 20) v = 0x40;
        else if (meters <= 45) v = 0x30;
        else if (meters <= 70) v = 0x20;
        else if (meters <= 95) v = 0x10;
        else v = 0;
        return v + (night ? 1 : 0);
    }

    /** Navigation screen: big icon, distance to it, small next icon (0xFF none), bottom line [11-13]. */
    static byte[] nav(int icon, int distanceM, int next, int[] bottom, int byte6) {
        int[] d = encodeDistance(Math.max(0, distanceM));
        int[] bt = bottom != null ? bottom : new int[]{0xFF, 0xFF, 0xFF};
        byte[] b = new byte[18];
        b[0] = 0x10;
        b[1] = 0x11;
        b[2] = (byte) icon;
        b[3] = (byte) d[0];
        b[4] = (byte) d[1];
        b[5] = (byte) d[2];
        b[6] = (byte) byte6;
        b[7] = (byte) next;
        b[8] = (byte) 0xFF;
        b[9] = (byte) 0xFF;
        b[10] = 0x41;
        b[11] = (byte) bt[0];
        b[12] = (byte) bt[1];
        b[13] = (byte) bt[2];
        return finish(b);
    }

    /** "Re-routing" screen: only [2] = 0x1C and the night flag (as wazetripper sends it). */
    static byte[] rerouting(boolean night) {
        byte[] b = new byte[18];
        b[0] = 0x10;
        b[1] = 0x11;
        b[2] = (byte) ICON_REROUTE;
        b[6] = (byte) (night ? 1 : 0);
        return finish(b);
    }

    static final int ICON_REROUTE = 0x1C;

    /** Roundabout with a numbered exit (1-9); exit <= 0 gives the plain roundabout. Left-hand traffic turns clockwise. */
    static int roundabout(int exit, boolean driveOnLeft) {
        if (exit <= 0) return driveOnLeft ? ICON_ROUNDABOUT_CW : ICON_ROUNDABOUT_CCW;
        int e = Math.max(1, Math.min(9, exit));
        return (driveOnLeft ? 0x0B : 0x32) + e - 1;
    }

    /** Words for an icon code, for the app screen and the log. */
    static String iconName(int icon) {
        if (icon >= 0x0B && icon <= 0x13) return "roundabout, exit " + (icon - 0x0A);
        if (icon >= 0x32 && icon <= 0x3A) return "roundabout, exit " + (icon - 0x31);
        switch (icon) {
            case ICON_DESTINATION: return "destination";
            case ICON_DEST_LEFT: return "destination on the left";
            case ICON_DEST_RIGHT: return "destination on the right";
            case ICON_FORK_RIGHT: return "fork right";
            case ICON_FORK_LEFT: return "fork left";
            case ICON_STRAIGHT: return "straight on";
            case ICON_ROUNDABOUT_CW:
            case ICON_ROUNDABOUT_CCW: return "roundabout";
            case ICON_LEFT: return "turn left";
            case ICON_RIGHT: return "turn right";
            case ICON_SHARP_LEFT: return "sharp left";
            case ICON_SHARP_RIGHT: return "sharp right";
            case ICON_SLIGHT_LEFT: return "slight left";
            case ICON_SLIGHT_RIGHT: return "slight right";
            case ICON_UTURN_CW:
            case ICON_UTURN_CCW: return "U-turn";
            case ICON_MERGE: return "merge";
            case ICON_REROUTE: return "re-routing";
            case ICON_KEEP_RIGHT: return "keep right";
            case ICON_KEEP_LEFT: return "keep left";
            case ICON_EXIT_RIGHT: return "exit right";
            case ICON_EXIT_LEFT: return "exit left";
            case ICON_FERRY: return "ferry";
            case ICON_NONE: return "no arrow";
            default: return "icon 0x" + Integer.toHexString(icon);
        }
    }

    /** Turn arrow for a direction relative to where you are riding (0 = ahead, 90 = to the right). */
    static int arrowFor(int relSector, boolean driveOnLeft) {
        switch (relSector) {
            case 0: return ICON_STRAIGHT;
            case 1: return ICON_SLIGHT_RIGHT;
            case 2: return ICON_RIGHT;
            case 3: return ICON_SHARP_RIGHT;
            case 4: return driveOnLeft ? ICON_UTURN_CW : ICON_UTURN_CCW;
            case 5: return ICON_SHARP_LEFT;
            case 6: return ICON_LEFT;
            default: return ICON_SLIGHT_LEFT;
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 3);
        for (byte x : bytes) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(String.format("%02X", x & 0xFF));
        }
        return sb.toString();
    }
}
