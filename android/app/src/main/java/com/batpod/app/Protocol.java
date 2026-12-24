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

    static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 3);
        for (byte x : bytes) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(String.format("%02X", x & 0xFF));
        }
        return sb.toString();
    }
}
