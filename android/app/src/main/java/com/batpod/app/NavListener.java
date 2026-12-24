package com.batpod.app;

import android.app.Notification;
import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.RemoteViews;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Reads Google Maps' turn-by-turn notification (with the user's "Notification access" permission)
 * and hands the parsed directions to Core. Only Google Maps' ongoing notifications are looked at.
 */
public class NavListener extends NotificationListenerService {

    static final String MAPS = "com.google.android.apps.maps";

    private static final String[] KEYS = {
            Notification.EXTRA_TITLE, Notification.EXTRA_TITLE_BIG, Notification.EXTRA_TEXT,
            Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUB_TEXT, Notification.EXTRA_INFO_TEXT,
            Notification.EXTRA_SUMMARY_TEXT,
    };

    private String navKey;
    private long lastParse;

    static boolean allowed(Context c) {
        String s = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        return s != null && s.contains(c.getPackageName() + "/");
    }

    @Override
    public void onListenerConnected() {
        Core.get(this).navAccessChanged();
        try {
            StatusBarNotification[] all = getActiveNotifications();
            if (all != null) for (StatusBarNotification s : all) handle(s, true);
        } catch (Exception ignored) {
            // not ready yet
        }
    }

    @Override
    public void onListenerDisconnected() {
        navKey = null;
        Core core = Core.get(this);
        core.navEnded();
        core.navAccessChanged();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        handle(sbn, false);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn != null && navKey != null && navKey.equals(sbn.getKey())) {
            navKey = null;
            Core.get(this).navEnded();
        }
    }

    private void handle(StatusBarNotification sbn, boolean force) {
        if (sbn == null || !MAPS.equals(sbn.getPackageName())) return;
        Notification n = sbn.getNotification();
        if (n == null || (n.flags & Notification.FLAG_ONGOING_EVENT) == 0) return;
        Core core = Core.get(this);
        if (!core.navWanted()) return;
        long now = SystemClock.elapsedRealtime();
        if (!force && sbn.getKey().equals(navKey) && now - lastParse < 250) return; // Maps can post many updates a second
        lastParse = now;

        List<String[]> texts = collect(n);
        NavParser.Nav nav = NavParser.parse(texts, core.driveOnLeft());
        boolean navKind = Notification.CATEGORY_NAVIGATION.equals(n.category) || sbn.getId() == 1;
        if (!nav.useful() || !(navKind || nav.icon >= 0)) {
            core.mapsIgnored(texts);
            return;
        }
        navKey = sbn.getKey();
        core.onNav(nav, texts);
    }

    /** Every text in the notification: Maps' own layout if it has one, then the standard fields. */
    @SuppressWarnings("deprecation")
    private List<String[]> collect(Notification n) {
        List<String[]> out = new ArrayList<>();
        for (RemoteViews rv : new RemoteViews[]{n.bigContentView, n.contentView}) {
            if (rv == null) continue;
            try {
                FrameLayout parent = new FrameLayout(this);
                walk(rv.apply(this, parent), out);
            } catch (Exception ignored) {
                // a layout we cannot inflate; the standard fields below still work
            }
        }
        Bundle x = n.extras;
        if (x != null) {
            for (String k : KEYS) {
                CharSequence cs = x.getCharSequence(k);
                if (cs != null && cs.length() > 0) out.add(new String[]{k, cs.toString()});
            }
            CharSequence[] lines = x.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            if (lines != null) for (CharSequence cs : lines) if (cs != null) out.add(new String[]{"line", cs.toString()});
        }
        return out;
    }

    private static void walk(View v, List<String[]> out) {
        if (v == null || v.getVisibility() == View.GONE) return;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) walk(g.getChildAt(i), out);
        } else if (v instanceof TextView && !(v instanceof Button)) {
            CharSequence t = ((TextView) v).getText();
            if (t != null && t.length() > 0) out.add(new String[]{name(v), t.toString()});
        }
    }

    private static String name(View v) {
        try {
            return v.getId() == View.NO_ID ? "view" : v.getResources().getResourceEntryName(v.getId());
        } catch (Exception e) {
            return "view";
        }
    }
}
