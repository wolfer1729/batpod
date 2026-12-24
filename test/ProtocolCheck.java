package com.batpod.app;

import java.util.ArrayList;
import java.util.List;

/**
 * Checks the Android app's Protocol.java and NavParser.java on a computer (no phone needed).
 * Run with: npm run test:java   (needs a JDK; see package.json)
 */
public final class ProtocolCheck {
    private static int checks, fails;

    private static void eq(String name, Object got, Object want) {
        checks++;
        if (!String.valueOf(got).equals(String.valueOf(want))) {
            fails++;
            System.out.println("FAIL " + name + "\n  got  " + got + "\n  want " + want);
        }
    }

    private static List<String[]> notif(String... keyText) {
        List<String[]> l = new ArrayList<>();
        for (int i = 0; i + 1 < keyText.length; i += 2) l.add(new String[]{keyText[i], keyText[i + 1]});
        return l;
    }

    public static void main(String[] args) {
        // ---------- packets (same vectors as test/protocol.test.js) ----------
        eq("PING_FW", Protocol.hex(Protocol.PING_FW), "03 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 45 D9");
        eq("HANDSHAKE_RESUME", Protocol.hex(Protocol.HANDSHAKE_RESUME), "21 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 40 45");
        eq("SET_TIME 13:55 12h", Protocol.hex(Protocol.setTime(13, 55, true)), "50 01 37 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 51 A8");
        eq("compass SE night", Protocol.hex(Protocol.compass(3, true, null, 0)), "10 11 41 00 00 00 01 FF 00 00 00 FF FF FF 70 00 00 00 CE D1");
        eq("compass N day", Protocol.hex(Protocol.compass(0, false, null, 0)), "10 11 41 00 00 00 00 FF 00 00 00 FF FF FF 10 00 00 00 94 76");
        int[] tot = {0x00, 0x19, 0x02};
        eq("nav left 167 m", Protocol.hex(Protocol.nav(0x14, 167, 0xFF, tot, 0x01)), "10 11 14 00 A7 01 01 FF FF FF 41 00 19 02 00 00 00 00 19 1A");
        eq("nav left 0 m", Protocol.hex(Protocol.nav(0x14, 0, 0xFF, tot, 0x01)), "10 11 14 00 00 01 01 FF FF FF 41 00 19 02 00 00 00 00 A3 AD");
        eq("nav 8 min left", Protocol.hex(Protocol.nav(0x14, 166, 0xFF, new int[]{0, 8, 0}, 0x01)), "10 11 14 00 A6 01 01 FF FF FF 41 00 08 00 00 00 00 00 79 DC");
        eq("nav 2942 m left", Protocol.hex(Protocol.nav(0x14, 166, 0xFF, Protocol.encodeDistance(2942), 0x01)), "10 11 14 00 A6 01 01 FF FF FF 41 00 1D 02 00 00 00 00 64 DA");
        eq("nav arrival 17:28", Protocol.hex(Protocol.nav(0x00, 68, 0xFF, Protocol.clockBottom(17, 28, false), Protocol.distanceIntensity(68, true))),
                "10 11 00 00 44 01 21 FF FF FF 41 11 1C 00 00 00 00 00 30 57");
        eq("nav arrival 5:28 PM", Protocol.hex(Protocol.nav(0x00, 68, 0xFF, Protocol.clockBottom(17, 28, true), 0x21)),
                "10 11 00 00 44 01 21 FF FF FF 41 85 1C 00 00 00 00 00 6D 13");
        eq("re-routing day", Protocol.hex(Protocol.rerouting(false)).substring(0, 53), "10 11 1C 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00");
        eq("roundabout exit 2, right-hand traffic", Protocol.roundabout(2, false), 0x33);
        eq("roundabout exit 3, left-hand traffic", Protocol.roundabout(3, true), 0x0D);
        eq("roundabout, no exit, left", Protocol.roundabout(0, true), 0x0A);
        eq("north to the right", Protocol.arrowFor(2, true), Protocol.ICON_RIGHT);

        // ---------- Google Maps notification text ----------
        NavParser.Nav n = NavParser.parse(notif(
                "android.title", "200 m",
                "android.text", "Turn left onto MG Road",
                "android.subText", "15 min · 6.1 km · 10:45 ETA"), true);
        eq("basic: icon", n.icon, Protocol.ICON_LEFT);
        eq("basic: distance", n.distM, 200);
        eq("basic: time left", n.leftMin, 15);
        eq("basic: distance left", n.leftM, 6100);
        eq("basic: arrival", n.etaH + ":" + n.etaMin, "10:45");
        eq("basic: text", n.instruction, "Turn left onto MG Road");

        n = NavParser.parse(notif("nav_title", "1.2\u00a0km", "nav_description", "Slight right toward Hosur Road",
                "nav_time", "1 hr 5 min · 48 km · 6:30\u202fpm"), true);
        eq("km + nbsp", n.distM, 1200);
        eq("slight right", n.icon, Protocol.ICON_SLIGHT_RIGHT);
        eq("1 hr 5 min", n.leftMin, 65);
        eq("pm arrival", n.etaH + ":" + n.etaMin, "18:30");

        n = NavParser.parse(notif("title", "350 m · At the roundabout, take the 2nd exit onto NH 48"), true);
        eq("roundabout 2nd exit, left traffic", n.icon, 0x0C);
        eq("roundabout distance from the same line", n.distM, 350);
        eq("roundabout third exit words", NavParser.parse(notif("t", "Enter the roundabout and take the third exit"), false).icon, 0x34);

        eq("turn right onto Left St", NavParser.parse(notif("t", "Turn right onto Left Street"), true).icon, Protocol.ICON_RIGHT);
        eq("keep left", NavParser.parse(notif("t", "Keep left to continue on ORR"), true).icon, Protocol.ICON_KEEP_LEFT);
        eq("take the exit (left traffic)", NavParser.parse(notif("t", "Take the exit toward Electronic City"), true).icon, Protocol.ICON_EXIT_LEFT);
        eq("u-turn left traffic", NavParser.parse(notif("t", "Make a U-turn"), true).icon, Protocol.ICON_UTURN_CW);
        eq("u-turn right traffic", NavParser.parse(notif("t", "Make a U-turn"), false).icon, Protocol.ICON_UTURN_CCW);
        eq("destination on the right", NavParser.parse(notif("t", "Your destination is on the right"), true).icon, Protocol.ICON_DEST_RIGHT);
        eq("head north", NavParser.parse(notif("t", "Head north on Brigade Rd"), true).icon, Protocol.ICON_STRAIGHT);
        eq("sharp left", NavParser.parse(notif("t", "Sharp left onto 5th Cross"), true).icon, Protocol.ICON_SHARP_LEFT);
        NavParser.Nav rr = NavParser.parse(notif("t", "Rerouting…"), true);
        eq("rerouting", rr.rerouting, true);
        eq("unknown words: no icon", NavParser.parse(notif("t", "Koramangala 5th Block"), true).icon, -1);
        eq("miles", NavParser.parse(notif("a", "0.5 mi", "b", "Turn right"), false).distM, 805);
        eq("feet", NavParser.parse(notif("a", "500 ft", "b", "Turn right"), false).distM, 152);
        eq("in-text distance", NavParser.parse(notif("t", "In 300 m, turn right"), false).distM, 300);
        eq("15 min is not 15 m", NavParser.parse(notif("a", "15 min · 6 km", "b", "Turn left"), false).distM, -1);
        eq("ETA with dot clock", NavParser.parse(notif("a", "20 min · 7 km · 17.05"), false).etaH, 17);
        eq("12 am", NavParser.parse(notif("a", "2 hr · 120 km · 12:10 AM"), false).etaH, 0);

        System.out.println(fails > 0 ? "\n" + fails + " of " + checks + " Java checks FAILED" : "All " + checks + " Java checks passed");
        System.exit(fails > 0 ? 1 : 0);
    }
}
