package com.batpod.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the text of Google Maps' navigation notification into what the Tripper can draw.
 * Plain Java (no Android classes), so it can be checked on a computer: see test/ProtocolCheck.java.
 *
 * Maps shows lines such as "200 m", "Turn left onto MG Road" and "15 min · 6.1 km · 10:45 ETA".
 * Which line is which is worked out from the text itself, so the layout can change without breaking it.
 * Maneuver words are English: with the phone in another language the distance still shows, without an arrow.
 */
final class NavParser {
    private NavParser() {
    }

    static final class Nav {
        int icon = -1;            // Protocol icon code, -1 = not understood
        int distM = -1;           // to the next maneuver
        String instruction = "";
        int leftMin = -1;         // time remaining
        int leftM = -1;           // distance remaining
        int etaH = -1, etaMin = -1; // arrival time, 24 h
        boolean rerouting;

        /** Anything worth showing? */
        boolean useful() {
            return rerouting || distM >= 0 || icon >= 0;
        }

        boolean sameScreen(Nav o) {
            return o != null && icon == o.icon && distM == o.distM && rerouting == o.rerouting
                    && leftMin == o.leftMin && leftM == o.leftM && etaH == o.etaH && etaMin == o.etaMin;
        }

        String describe() {
            if (rerouting) return "Re-routing…";
            StringBuilder s = new StringBuilder();
            s.append(instruction.isEmpty() ? (icon >= 0 ? Protocol.iconName(icon) : "Directions") : instruction);
            if (distM >= 0) s.append(" · ").append(distText(distM));
            return s.toString();
        }
    }

    static String distText(int m) {
        if (m < 1000) return m + " m";
        return String.format(Locale.US, "%.1f km", m / 1000.0);
    }

    private static final int CI = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    private static final Pattern SEP = Pattern.compile("\\s+[·•|]\\s+|\\s+[-–—]\\s+");
    private static final String NUM = "(\\d{1,3}(?:,\\d{3})+|\\d+(?:[.,]\\d+)?)";
    private static final String UNIT = "(km|m|mi|ft|yd)";
    private static final Pattern DIST_ONLY = Pattern.compile("^(?:in\\s+)?" + NUM + "\\s*" + UNIT + "\\.?$", CI);
    private static final Pattern DIST_IN = Pattern.compile("(?<![\\w.,])" + NUM + "\\s*" + UNIT + "\\b", CI);
    private static final Pattern DURATION = Pattern.compile(
            "^(?:(\\d+)\\s*(?:d|day|days)\\s*)?(?:(\\d+)\\s*(?:h|hr|hrs|hour|hours)\\s*)?(?:(\\d+)\\s*(?:min|mins|minute|minutes))?$", CI);
    private static final Pattern CLOCK = Pattern.compile("(?<![\\d:])(\\d{1,2})[:.](\\d{2})(?![\\d:])\\s*(?:([ap])\\.?\\s*m\\b\\.?)?", CI);

    /** items: {where it came from, text}, e.g. {"android.title", "200 m"} or {"nav_description", "Turn left"}. */
    static Nav parse(List<String[]> items, boolean driveOnLeft) {
        Nav n = new Nav();
        List<String> said = new ArrayList<>();
        for (String[] it : items) {
            String text = clean(it[1]);
            if (text.isEmpty()) continue;
            String[] parts = SEP.split(text);
            boolean tripLine = false;
            for (String p : parts) {
                p = p.trim();
                if (durationMin(p) >= 0 || looksLikeEta(p)) tripLine = true;
            }
            for (String p : parts) {
                p = p.trim();
                if (p.isEmpty()) continue;
                Matcher d = DIST_ONLY.matcher(p);
                if (d.matches()) {
                    int m = meters(d.group(1), d.group(2));
                    if (tripLine) {
                        if (n.leftM < 0) n.leftM = m;
                    } else if (n.distM < 0) {
                        n.distM = m;
                    }
                    continue;
                }
                int dur = durationMin(p);
                if (dur >= 0) {
                    if (n.leftMin < 0) n.leftMin = dur;
                    continue;
                }
                if (tripLine && eta(p, n)) continue;
                if (hasLetters(p) && !said.contains(p)) said.add(p);
            }
        }
        for (String s : said) {
            int icon = maneuver(s, driveOnLeft, n);
            if (icon >= 0) {
                n.instruction = s;
                n.icon = icon;
                break;
            }
        }
        if (n.instruction.isEmpty() && !said.isEmpty()) n.instruction = said.get(0);
        if (n.distM < 0) {
            Matcher m = DIST_IN.matcher(n.instruction);
            if (m.find()) n.distM = meters(m.group(1), m.group(2));
        }
        return n;
    }

    static String clean(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\u00A0\\u2007\\u2009\\u202F]", " ").replaceAll("\\s+", " ").trim();
    }

    private static boolean hasLetters(String s) {
        int letters = 0;
        for (int i = 0; i < s.length(); i++) if (Character.isLetter(s.charAt(i))) letters++;
        return letters >= 2;
    }

    static int meters(String num, String unit) {
        String n = num;
        if (n.matches("\\d{1,3}(?:,\\d{3})+")) n = n.replace(",", "");
        else n = n.replace(',', '.');
        double v;
        try {
            v = Double.parseDouble(n);
        } catch (NumberFormatException e) {
            return -1;
        }
        switch (unit.toLowerCase(Locale.ROOT)) {
            case "km": v *= 1000; break;
            case "mi": v *= 1609.344; break;
            case "ft": v *= 0.3048; break;
            case "yd": v *= 0.9144; break;
            default: break;
        }
        return (int) Math.round(v);
    }

    /** "1 hr 5 min" -> 65; -1 when the text is not a duration. */
    static int durationMin(String p) {
        if (p.isEmpty()) return -1;
        Matcher m = DURATION.matcher(p);
        if (!m.matches() || (m.group(1) == null && m.group(2) == null && m.group(3) == null)) return -1;
        int d = m.group(1) == null ? 0 : Integer.parseInt(m.group(1));
        int h = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
        int mi = m.group(3) == null ? 0 : Integer.parseInt(m.group(3));
        return d * 1440 + h * 60 + mi;
    }

    private static boolean looksLikeEta(String p) {
        if (DIST_ONLY.matcher(p).matches() || !CLOCK.matcher(p).find()) return false;
        String t = p.toLowerCase(Locale.ROOT);
        return p.length() <= 16 || t.contains("eta") || t.contains("arriv");
    }

    private static boolean eta(String p, Nav n) {
        if (!looksLikeEta(p)) return false;
        Matcher m = CLOCK.matcher(p);
        if (!m.find()) return false;
        int h = Integer.parseInt(m.group(1));
        int mi = Integer.parseInt(m.group(2));
        String ap = m.group(3);
        if (ap != null) {
            boolean pm = ap.equalsIgnoreCase("p");
            if (h < 1 || h > 12) return false;
            if (pm && h < 12) h += 12;
            if (!pm && h == 12) h = 0;
        }
        if (h > 23 || mi > 59) return false;
        if (n.etaH < 0) {
            n.etaH = h;
            n.etaMin = mi;
        }
        return true;
    }

    // ---------- words -> icon ----------

    private static final String[] ORDINALS = {"first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth"};

    private static Matcher find(String t, String regex) {
        Matcher m = Pattern.compile(regex, CI).matcher(t);
        return m.find() ? m : null;
    }

    /** First "left" or "right" in the text, or null. */
    private static String side(String t) {
        Matcher m = find(t, "\\b(left|right)\\b");
        return m == null ? null : m.group(1);
    }

    static int roundaboutExit(String t) {
        Matcher m = find(t, "\\b(\\d)(?:st|nd|rd|th)\\s+exit");
        if (m != null) return Integer.parseInt(m.group(1));
        for (int i = 0; i < ORDINALS.length; i++) {
            if (find(t, "\\b" + ORDINALS[i] + "\\s+exit") != null) return i + 1;
        }
        return 0;
    }

    /** The Tripper icon for an English instruction, or -1. Sets n.rerouting for "Rerouting…". */
    static int maneuver(String s, boolean left, Nav n) {
        String t = s.toLowerCase(Locale.ROOT);
        Matcher m;
        if (find(t, "re-?routing|recalculat|finding (a )?(new |better |the )?route") != null) {
            n.rerouting = true;
            return Protocol.ICON_REROUTE;
        }
        if (find(t, "\\barriv|destination|you('ve| have) arrived") != null) {
            String sd = side(t);
            if ("left".equals(sd)) return Protocol.ICON_DEST_LEFT;
            if ("right".equals(sd)) return Protocol.ICON_DEST_RIGHT;
            return Protocol.ICON_DESTINATION;
        }
        if (find(t, "roundabout|rotary|traffic circle") != null) return Protocol.roundabout(roundaboutExit(t), left);
        if (find(t, "\\bu-?turn") != null) return left ? Protocol.ICON_UTURN_CW : Protocol.ICON_UTURN_CCW;
        if (find(t, "\\bferry") != null) return Protocol.ICON_FERRY;
        if ((m = find(t, "\\bsharp(?:ly)?\\s+(left|right)")) != null) {
            return "left".equals(m.group(1)) ? Protocol.ICON_SHARP_LEFT : Protocol.ICON_SHARP_RIGHT;
        }
        if ((m = find(t, "\\b(?:slight(?:ly)?|bear)\\s+(left|right)")) != null) {
            return "left".equals(m.group(1)) ? Protocol.ICON_SLIGHT_LEFT : Protocol.ICON_SLIGHT_RIGHT;
        }
        if ((m = find(t, "\\b(?:keep|stay)\\s+(?:to\\s+the\\s+)?(left|right)")) != null) {
            return "left".equals(m.group(1)) ? Protocol.ICON_KEEP_LEFT : Protocol.ICON_KEEP_RIGHT;
        }
        if (find(t, "\\bfork") != null) {
            String sd = side(t);
            return "left".equals(sd) || (sd == null && left) ? Protocol.ICON_FORK_LEFT : Protocol.ICON_FORK_RIGHT;
        }
        if (find(t, "\\b(exit|ramp|slip road)") != null) {
            String sd = side(t);
            return "left".equals(sd) || (sd == null && left) ? Protocol.ICON_EXIT_LEFT : Protocol.ICON_EXIT_RIGHT;
        }
        if (find(t, "\\bmerge") != null) return Protocol.ICON_MERGE;
        if ((m = find(t, "\\bturn\\s+(left|right)")) != null) {
            return "left".equals(m.group(1)) ? Protocol.ICON_LEFT : Protocol.ICON_RIGHT;
        }
        if (find(t, "\\b(continue|head|straight|proceed|go (north|south|east|west)|stay on|follow)\\b") != null) {
            return Protocol.ICON_STRAIGHT;
        }
        String sd = side(t);
        if ("left".equals(sd)) return Protocol.ICON_LEFT;
        if ("right".equals(sd)) return Protocol.ICON_RIGHT;
        return -1;
    }
}
