package com.batpod.app;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.telephony.TelephonyManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The app's engine: the Bluetooth link to the Tripper Pod, the heading, and what the Pod shows.
 * Everything runs on the main thread; Bluetooth callbacks are posted onto it.
 *
 * The link follows the flow wazetripper confirmed on a Meteor 350: the phone hosts its own GATT
 * server with the Pod's service (the Pod writes its replies there), connects over LE, enables
 * notifications, waits 200 ms, then does the handshake and serialised 20-byte writes.
 */
@SuppressLint("MissingPermission")
final class Core implements HeadingSource.Callback {

    interface Ui {
        void onUpdate(String json);

        void onLog(String line);
    }

    enum St {
        IDLE("idle"), SCANNING("scanning"), CONNECTING("connecting"), PIN("pin"), ON("on"),
        RECONNECTING("reconnecting"), STOPPING("stopping");
        final String js;

        St(String js) {
            this.js = js;
        }
    }

    private static final long SEARCH_MS = 60_000;     // first search: the Pod advertises for ~30 s after ignition
    private static final long RECONNECT_MS = 90_000;  // after a drop
    private static final long REFRESH_MS = 1500;      // compass re-send, inside the Pod's ~5 s watchdog
    private static final long PING_MS = 2000;
    private static final long COMPASS_MS = 50_000;    // "Swap to clock": compass...
    private static final long CLOCK_MS = 10_000;      // ...then the Pod's own clock

    private static Core instance;

    static synchronized Core get(Context c) {
        if (instance == null) instance = new Core(c.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;
    private final BluetoothManager bm;
    private final HeadingSource heading = new HeadingSource(this);
    private Ui ui;
    private boolean uiVisible;

    // Settings, sent by the page
    private String time = "off", source = "auto", clock = "24", night = "auto";
    private String podStyle = "compass", navBottom = "eta", drive = "auto";
    private boolean navOn = true, logPackets;

    // Link
    private St state = St.IDLE;
    private boolean userStopped = true;
    private boolean btOff;
    private BluetoothGattServer server;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic ch;
    private int writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
    private String mac;
    private boolean scanning;
    private long searchUntil;
    private final ArrayDeque<Object[]> queue = new ArrayDeque<>();
    private boolean writePending;
    private long writeAt, lastWrite;
    private boolean descriptorPending, handshakeDue;
    private int replies;

    // What the Pod shows
    private String phase = "compass";
    private long phaseUntil;
    private String afterReconnect = "compass";
    private int sector = -1;
    private double lastDeg = Double.NaN;
    private long lastScreen;
    private int lastMinute = -1;
    private boolean wantScreen;
    private int arrowSector = -1;
    private String podDesc = "";

    // Google Maps directions (from NavListener)
    private NavParser.Nav nav;
    private boolean navActive, navAccess;
    private String country;

    // "Arrow to home"
    private double homeLat = Double.NaN, homeLon = Double.NaN;

    private final ArrayDeque<String> logBuf = new ArrayDeque<>();
    private String lastUpdate = "";

    private Core(Context ctx) {
        this.ctx = ctx;
        this.prefs = ctx.getSharedPreferences("batpod", Context.MODE_PRIVATE);
        this.bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        String saved = prefs.getString("settings", null);
        if (saved != null) applySettings(saved, false);
        try {
            homeLat = Double.parseDouble(prefs.getString("homeLat", "NaN"));
            homeLon = Double.parseDouble(prefs.getString("homeLon", "NaN"));
        } catch (NumberFormatException ignored) {
            // no home yet
        }
        navAccess = NavListener.allowed(ctx);
        main.post(tick);
    }

    // ---------- page / activity ----------

    void setUi(Ui u) {
        ui = u;
    }

    void setUiVisible(boolean visible) {
        uiVisible = visible;
        if (visible) {
            heading.start(ctx);
            heading.recheck(ctx); // precise location may have been allowed in Settings meanwhile
            navAccess = NavListener.allowed(ctx);
            pushUpdate(true);
        } else if (state == St.IDLE) {
            heading.stop();
        }
    }

    void permissionsChanged() {
        heading.restart(ctx);
    }

    String snapshot() {
        return buildUpdate();
    }

    String logHistory() {
        JSONArray a = new JSONArray();
        for (String s : logBuf) a.put(s);
        return a.toString();
    }

    void setSettings(String json) {
        applySettings(json, true);
    }

    private void applySettings(String json, boolean live) {
        try {
            JSONObject o = new JSONObject(json);
            String oldTime = time, oldClock = clock, oldStyle = podStyle;
            time = o.optString("time", time);
            source = o.optString("source", source);
            clock = o.optString("clock", clock);
            night = o.optString("night", night);
            podStyle = o.optString("pod", podStyle);
            navOn = o.optBoolean("nav", navOn);
            navBottom = o.optString("navBottom", navBottom);
            drive = o.optString("drive", drive);
            logPackets = o.optBoolean("logPackets", logPackets);
            prefs.edit().putString("settings", json).apply();
            if (!live) return;
            if (!podStyle.equals(oldStyle)) arrowSector = -1;
            if (!navOn && navActive) navEnded();
            if (!time.equals(oldTime)) phaseUntil = now() + COMPASS_MS;
            if (!clock.equals(oldClock) && state == St.ON) send(setTimeNow(), "set time");
            wantScreen = true;
            onHeading();
        } catch (Exception e) {
            log("Could not read settings: " + e.getMessage());
        }
    }

    // ---------- connect / stop ----------

    void connect() {
        if (state != St.IDLE) return;
        BluetoothAdapter a = bm == null ? null : bm.getAdapter();
        if (a == null) {
            log("This phone has no Bluetooth.");
            return;
        }
        if (!a.isEnabled()) {
            btOff = true;
            log("Bluetooth is off. Turn it on, then tap Connect.");
            pushUpdate(true);
            return;
        }
        btOff = false;
        userStopped = false;
        afterReconnect = "compass";
        searchUntil = now() + SEARCH_MS;
        BatpodService.start(ctx);
        heading.start(ctx);
        startScan(false);
    }

    void stop() {
        userStopped = true;
        main.removeCallbacks(scanTimeout);
        if (scanning) stopScan();
        if (gatt == null) {
            goIdle();
            return;
        }
        if (ch == null) {
            gatt.disconnect();
            closeGatt();
            goIdle();
            return;
        }
        setState(St.STOPPING);
        queue.clear();
        log("Stopping. Sending nothing more, so the Tripper drops the link and returns to its clock in about 5 s.");
        final BluetoothGatt g = gatt;
        main.postDelayed(() -> {
            if (gatt != g || state != St.STOPPING) return;
            log("Closing the link from the phone.");
            g.disconnect();
            main.postDelayed(() -> {
                if (gatt == g) {
                    closeGatt();
                    goIdle();
                }
            }, 2000);
        }, 9000);
    }

    void submitPin(String pin) {
        if (state != St.PIN || pin == null || pin.trim().isEmpty()) return;
        send(Protocol.pin(pin), "PIN");
        if (mac != null) prefs.edit().putString("pairedMac", mac).apply();
        log("PIN sent. This phone is now paired with the Tripper.");
        becomeOn();
    }

    void forgetPairing() {
        prefs.edit().remove("pairedMac").apply();
        log("Pairing forgotten. The Tripper will show a new PIN.");
        if (state == St.ON && ch != null) {
            send(Protocol.HANDSHAKE_SHOW_PIN, "handshake (show PIN)");
            setState(St.PIN);
        }
    }

    private void goIdle() {
        closeGatt();
        closeServer();
        queue.clear();
        writePending = false;
        setState(St.IDLE);
        BatpodService.stop(ctx);
        if (!uiVisible) heading.stop();
    }

    // ---------- scan ----------

    private final Runnable scanTimeout = () -> {
        if (!scanning) return;
        stopScan();
        log("Tripper not found. Turn the ignition off and on, then tap Connect within 30 seconds."
                + " Make sure the Royal Enfield app is closed.");
        goIdle();
    };

    private void startScan(boolean again) {
        BluetoothAdapter a = bm.getAdapter();
        BluetoothLeScanner sc = a == null ? null : a.getBluetoothLeScanner();
        if (sc == null || !a.isEnabled()) {
            btOff = true;
            log("Bluetooth is off. Turn it on, then tap Connect.");
            goIdle();
            return;
        }
        openServer();
        ScanFilter f = new ScanFilter.Builder().setDeviceName(Protocol.DEVICE_NAME).build();
        ScanSettings s = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        try {
            sc.startScan(Collections.singletonList(f), s, scanCb);
        } catch (Exception e) {
            log("Could not start the Bluetooth search: " + e.getMessage());
            goIdle();
            return;
        }
        scanning = true;
        setState(again ? St.RECONNECTING : St.SCANNING);
        log(again ? "Looking for the Tripper again…" : "Looking for the Tripper (RE_DISP)…");
        main.removeCallbacks(scanTimeout);
        main.postDelayed(scanTimeout, Math.max(2000, searchUntil - now()));
    }

    private void stopScan() {
        scanning = false;
        BluetoothAdapter a = bm.getAdapter();
        BluetoothLeScanner sc = a == null ? null : a.getBluetoothLeScanner();
        try {
            if (sc != null) sc.stopScan(scanCb);
        } catch (Exception ignored) {
            // Bluetooth went away
        }
    }

    private final ScanCallback scanCb = new ScanCallback() {
        @Override
        public void onScanResult(int type, ScanResult r) {
            main.post(() -> found(r.getDevice()));
        }

        @Override
        public void onScanFailed(int code) {
            main.post(() -> {
                scanning = false;
                log("The Bluetooth search failed (code " + code + "). Turn Bluetooth off and on, then try again.");
                goIdle();
            });
        }
    };

    private void found(BluetoothDevice d) {
        if (!scanning || gatt != null) return;
        stopScan();
        main.removeCallbacks(scanTimeout);
        mac = d.getAddress();
        replies = 0;
        log("Found " + d.getName() + " (" + mac + "). Connecting…");
        if (state == St.SCANNING) setState(St.CONNECTING);
        gatt = d.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE);
        final BluetoothGatt g = gatt;
        main.postDelayed(() -> { // Android can take ~30 s to give up on its own
            if (gatt == g && ch == null && (state == St.CONNECTING || state == St.RECONNECTING)) {
                log("The Tripper did not answer the connection.");
                g.disconnect();
                dropped(g, -1);
            }
        }, 15000);
    }

    // ---------- link ----------

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            main.post(() -> {
                if (g != gatt) return;
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    log("Connected. Reading the Tripper's services…");
                    g.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    dropped(g, status);
                }
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            main.post(() -> {
                if (g == gatt) ready(g);
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            main.post(() -> {
                if (g != gatt) return;
                descriptorPending = false;
                if (handshakeDue) {
                    handshakeDue = false;
                    handshake();
                }
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            main.post(() -> {
                if (g != gatt) return;
                writePending = false;
                pump();
            });
        }
    };

    @SuppressWarnings("deprecation")
    private void ready(BluetoothGatt g) {
        BluetoothGattService svc = g.getService(Protocol.SERVICE);
        BluetoothGattCharacteristic c = svc == null ? null : svc.getCharacteristic(Protocol.CHAR);
        if (c == null) {
            log("This device does not have the Tripper's Bluetooth service.");
            g.disconnect();
            return;
        }
        ch = c;
        int props = c.getProperties();
        writeType = (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;

        g.setCharacteristicNotification(c, true);
        BluetoothGattDescriptor d = c.getDescriptor(Protocol.CCCD);
        if (d == null && !c.getDescriptors().isEmpty()) d = c.getDescriptors().get(0);
        descriptorPending = false;
        if (d != null) {
            if (Build.VERSION.SDK_INT >= 33) {
                descriptorPending = g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        == BluetoothStatusCodes.SUCCESS;
            } else {
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                descriptorPending = g.writeDescriptor(d);
            }
        }
        log("Tripper ready (properties 0x" + Integer.toHexString(props) + ").");

        // Writing sooner than 200 ms makes the Pod drop the link.
        main.postDelayed(() -> {
            if (g != gatt) return;
            if (!descriptorPending) {
                handshake();
                return;
            }
            handshakeDue = true;
            main.postDelayed(() -> {
                if (g == gatt && handshakeDue) {
                    handshakeDue = false;
                    descriptorPending = false;
                    handshake();
                }
            }, 800);
        }, 200);
    }

    private void handshake() {
        final BluetoothGatt g = gatt;
        lastWrite = now();
        boolean known = mac != null && mac.equals(prefs.getString("pairedMac", null));
        if (known) {
            log("Handshake: this phone is paired, resuming.");
            send(Protocol.HANDSHAKE_RESUME, "handshake (resume)");
            main.postDelayed(() -> {
                if (gatt != g) return;
                send(setTimeNow(), "set time");
                main.postDelayed(() -> {
                    if (gatt != g) return;
                    send(Protocol.PING_FW, "ping");
                    send(Protocol.PING_FW, "ping");
                    main.postDelayed(() -> {
                        if (gatt == g) becomeOn();
                    }, 300);
                }, 150);
            }, 200);
        } else {
            log("Handshake: new phone. The Tripper should now show a PIN.");
            send(Protocol.HANDSHAKE_SHOW_PIN, "handshake (show PIN)");
            setState(St.PIN);
        }
    }

    private void becomeOn() {
        long now = now();
        if ("switch".equals(time) && "clock".equals(afterReconnect)) {
            phase = "clock";
            phaseUntil = now + CLOCK_MS;
            log("Tripper clock showing.");
        } else {
            phase = "compass";
            phaseUntil = now + COMPASS_MS;
        }
        afterReconnect = "compass";
        lastScreen = 0;
        wantScreen = true;
        setState(St.ON);
        if (navShowing()) log("Connected. Showing Google Maps directions.");
        else log(sector >= 0 ? "Connected. Sending the screen." : "Connected. The screen starts as soon as there is a heading.");
    }

    private void dropped(BluetoothGatt g, int status) {
        if (g != gatt) return;
        boolean wasOn = state == St.ON || state == St.PIN;
        closeGatt();
        queue.clear();
        writePending = false;
        descriptorPending = false;
        handshakeDue = false;
        log("The Tripper disconnected (status " + status + ").");
        if (userStopped) {
            log("Stopped. The Tripper is back on its own clock.");
            goIdle();
            return;
        }
        if (wasOn && "drop".equals(phase)) {
            afterReconnect = "clock";
            log("The Tripper reset as planned. Reconnecting to show its clock.");
        } else {
            afterReconnect = "compass";
        }
        if (wasOn) searchUntil = now() + RECONNECT_MS;
        if (now() >= searchUntil) {
            log("Gave up. Turn the ignition off and on, then tap Connect.");
            goIdle();
            return;
        }
        setState(St.RECONNECTING);
        main.postDelayed(() -> {
            if (!userStopped && state == St.RECONNECTING && gatt == null && !scanning) startScan(true);
        }, status == 19 ? 1000 : 2500); // 19: the Pod closed the link itself and advertises again at once
    }

    private void closeGatt() {
        ch = null;
        if (gatt != null) {
            try {
                gatt.close();
            } catch (Exception ignored) {
                // already closed
            }
        }
        gatt = null;
    }

    // ---------- the phone's reply channel (GATT server) ----------

    private void openServer() {
        if (server != null) return;
        server = bm.openGattServer(ctx, serverCb);
        if (server == null) {
            log("Could not open the reply channel for the Tripper.");
            return;
        }
        BluetoothGattService svc = new BluetoothGattService(Protocol.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        svc.addCharacteristic(new BluetoothGattCharacteristic(Protocol.CHAR,
                BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE));
        server.addService(svc);
    }

    private void closeServer() {
        if (server != null) {
            try {
                server.close();
            } catch (Exception ignored) {
                // already closed
            }
        }
        server = null;
    }

    private final BluetoothGattServerCallback serverCb = new BluetoothGattServerCallback() {
        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId, BluetoothGattCharacteristic c,
                                                 boolean prepared, boolean responseNeeded, int offset, byte[] value) {
            BluetoothGattServer s = server;
            if (responseNeeded && s != null) {
                try {
                    s.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, new byte[0]);
                } catch (Exception ignored) {
                    // link gone
                }
            }
            final String hex = Protocol.hex(value != null ? value : new byte[0]);
            main.post(() -> {
                replies++;
                if (replies <= 3 || logPackets) log("← Tripper replied: " + hex);
            });
        }

        @Override
        public void onCharacteristicReadRequest(BluetoothDevice device, int requestId, int offset, BluetoothGattCharacteristic c) {
            BluetoothGattServer s = server;
            if (s == null) return;
            try {
                s.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, new byte[0]);
            } catch (Exception ignored) {
                // link gone
            }
        }
    };

    // ---------- writes (one at a time) ----------

    private void send(byte[] p, String what) {
        if (gatt == null || ch == null) return;
        queue.addLast(new Object[]{p, what});
        pump();
    }

    @SuppressWarnings("deprecation")
    private void pump() {
        if (writePending || gatt == null || ch == null) return;
        Object[] item = queue.pollFirst();
        if (item == null) return;
        byte[] p = (byte[]) item[0];
        writePending = true;
        writeAt = lastWrite = now();
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) {
            ok = gatt.writeCharacteristic(ch, p, writeType) == BluetoothStatusCodes.SUCCESS;
        } else {
            ch.setWriteType(writeType);
            ch.setValue(p);
            ok = gatt.writeCharacteristic(ch);
        }
        if (logPackets) log("→ " + item[1] + ": " + Protocol.hex(p));
        if (!ok) {
            log("Could not send " + item[1] + ".");
            writePending = false;
            main.post(this::pump);
        }
    }

    // ---------- what the Pod shows (runs 4 times a second) ----------

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long now = now();
            if (writePending && now - writeAt > 1500) { // a write callback never came
                writePending = false;
                pump();
            }
            if (ch != null && state != St.STOPPING) {
                if (state == St.ON) screenTick(now);
                if ((state == St.ON || state == St.PIN) && idle() && now - lastWrite >= PING_MS) {
                    send(Protocol.PING_FW, "ping");
                }
            }
            pushUpdate(false);
            main.postDelayed(this, 250);
        }
    };

    private boolean idle() {
        return !writePending && queue.isEmpty();
    }

    private void screenTick(long now) {
        boolean swap = "switch".equals(time) && "compass".equals(podStyle) && !navShowing();
        if (swap) {
            if ("compass".equals(phase) && now >= phaseUntil && sector >= 0) {
                phase = "drop";
                phaseUntil = now + 12000;
                log("Swapping to the Tripper clock: pausing the compass so the Tripper resets (about 5 s).");
            } else if ("drop".equals(phase) && now >= phaseUntil) {
                log("The Tripper did not reset. Back to the compass.");
                phase = "compass";
                phaseUntil = now + COMPASS_MS;
            } else if ("clock".equals(phase) && now >= phaseUntil) {
                phase = "compass";
                phaseUntil = now + COMPASS_MS;
                wantScreen = true;
            }
        } else if (!"compass".equals(phase)) {
            phase = "compass";
            wantScreen = true;
        }
        if (!"compass".equals(phase) || !idle()) return;

        Calendar c = Calendar.getInstance();
        int minute = c.get(Calendar.MINUTE);
        if (!(wantScreen || minute != lastMinute || now - lastScreen >= REFRESH_MS)) return;
        Object[] screen = screenNow(c);
        if (screen == null) return;
        wantScreen = false;
        lastScreen = now;
        lastMinute = minute;
        send((byte[]) screen[0], (String) screen[1]);
    }

    private boolean navShowing() {
        return navOn && navActive && nav != null;
    }

    private boolean headingFresh() {
        return !heading.src.isEmpty() && !Double.isNaN(lastDeg);
    }

    /** The screen to send now and its name for the log, or null when there is nothing to show yet. */
    private Object[] screenNow(Calendar c) {
        int h = c.get(Calendar.HOUR_OF_DAY), mi = c.get(Calendar.MINUTE);
        boolean isNight = "night".equals(night) || ("auto".equals(night) && (h >= 18 || h < 6));
        boolean h12 = "12".equals(clock);
        int[] clockB = Protocol.clockBottom(h, mi, h12);

        if (navShowing()) {
            NavParser.Nav n = nav;
            if (n.rerouting) {
                podDesc = "Re-routing icon";
                return new Object[]{Protocol.rerouting(isNight), "re-routing"};
            }
            int icon = n.icon >= 0 ? n.icon : Protocol.ICON_NONE;
            int[] bottom = navBottom(n, c, h12);
            podDesc = "Directions: " + Protocol.iconName(icon) + (n.distM >= 0 ? ", " + NavParser.distText(n.distM) : "");
            return new Object[]{Protocol.nav(icon, Math.max(0, n.distM), Protocol.ICON_NONE, bottom,
                    Protocol.distanceIntensity(n.distM, isNight)), "directions: " + Protocol.iconName(icon)};
        }

        if ("north".equals(podStyle) && headingFresh()) {
            int deg = (int) Math.round(lastDeg) % 360;
            arrowSector = Protocol.sectorWithHysteresis(360 - lastDeg, arrowSector);
            int icon = Protocol.arrowFor(arrowSector, driveOnLeft());
            podDesc = "North arrow: " + Protocol.iconName(icon) + ", heading " + deg;
            return new Object[]{Protocol.nav(icon, deg, Protocol.ICON_NONE, clockB, isNight ? 1 : 0), "north arrow " + deg + "°"};
        }

        if ("home".equals(podStyle) && hasHome() && headingFresh()) {
            Location here = heading.recent(15000);
            if (here != null) {
                float[] r = new float[2];
                Location.distanceBetween(here.getLatitude(), here.getLongitude(), homeLat, homeLon, r);
                int dist = Math.round(r[0]);
                int icon;
                if (dist <= 30) {
                    icon = Protocol.ICON_DESTINATION;
                } else {
                    arrowSector = Protocol.sectorWithHysteresis(r[1] - lastDeg, arrowSector);
                    icon = Protocol.arrowFor(arrowSector, driveOnLeft());
                }
                podDesc = "Home arrow: " + Protocol.iconName(icon) + ", " + NavParser.distText(dist);
                return new Object[]{Protocol.nav(icon, dist, Protocol.ICON_NONE, clockB, Protocol.distanceIntensity(dist, isNight)),
                        "home arrow " + NavParser.distText(dist)};
            }
        }

        if (sector < 0) return null;
        int[] bottom = null;
        int b10 = 0;
        if (time.startsWith("under")) {
            bottom = clockB;
            b10 = "under2".equals(time) ? 0x41 : 0;
        }
        podDesc = "Compass " + Protocol.DIR_NAMES[sector] + ("compass".equals(podStyle) ? "" : " (waiting for "
                + ("home".equals(podStyle) && !hasHome() ? "a home to be set" : "GPS") + ")");
        return new Object[]{Protocol.compass(sector, isNight, bottom, b10), "compass " + Protocol.DIR_NAMES[sector]};
    }

    /** Bottom line while showing directions; falls back to the clock when Maps did not give the value. */
    private int[] navBottom(NavParser.Nav n, Calendar c, boolean h12) {
        switch (navBottom) {
            case "left":
                if (n.leftMin >= 0) return new int[]{Math.min(n.leftMin / 60, 99), n.leftMin % 60, 0};
                break;
            case "dist":
                if (n.leftM >= 0) return Protocol.encodeDistance(n.leftM);
                break;
            case "eta":
                if (n.etaH >= 0) return Protocol.clockBottom(n.etaH, n.etaMin, h12);
                if (n.leftMin >= 0) {
                    Calendar e = (Calendar) c.clone();
                    e.add(Calendar.MINUTE, n.leftMin);
                    return Protocol.clockBottom(e.get(Calendar.HOUR_OF_DAY), e.get(Calendar.MINUTE), h12);
                }
                break;
            default:
                break;
        }
        return Protocol.clockBottom(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), h12);
    }

    // ---------- Google Maps directions ----------

    boolean navWanted() {
        return navOn;
    }

    void navAccessChanged() {
        main.post(() -> {
            navAccess = NavListener.allowed(ctx);
            pushUpdate(true);
        });
    }

    void onNav(NavParser.Nav n, List<String[]> texts) {
        boolean first = !navActive;
        boolean newStep = nav == null || first || n.icon != nav.icon || n.rerouting != nav.rerouting
                || !n.instruction.equals(nav.instruction);
        if (nav == null || first || !n.sameScreen(nav)) wantScreen = true;
        nav = n;
        navActive = true;
        if (first) {
            log("Google Maps is navigating. " + (state == St.ON ? "Showing its directions on the Tripper."
                    : "Connect to show them on the Tripper."));
        }
        if (newStep) {
            log("Directions: " + n.describe() + (n.icon >= 0 ? " → " + Protocol.iconName(n.icon) : " → no arrow (words not understood)"));
        }
        if ((first || (newStep && n.icon < 0)) || logPackets) logTexts("Maps text", texts);
        pushUpdate(true);
    }

    void navEnded() {
        if (!navActive) return;
        navActive = false;
        arrowSector = -1;
        wantScreen = true;
        log("Google Maps navigation ended. Back to the " + ("compass".equals(podStyle) ? "compass." : "chosen screen."));
        pushUpdate(true);
    }

    void mapsIgnored(List<String[]> texts) {
        if (logPackets) logTexts("Google Maps notification not used", texts);
    }

    private void logTexts(String what, List<String[]> texts) {
        StringBuilder sb = new StringBuilder(what).append(':');
        for (String[] t : texts) {
            if (sb.length() > 400) break;
            sb.append(" [").append(t[0]).append("] ").append(NavParser.clean(t[1]));
        }
        log(sb.toString());
    }

    private static final String LEFT_TRAFFIC = " AG AI AU BB BD BM BN BS BT BW CY DM FJ FK GB GD GG GY HK IE IM IN JE JM JP KE"
            + " KI KN KY LC LK LS MO MS MT MU MV MW MY MZ NA NP NR NZ PG PK PN SB SC SG SH SR SZ TC TH TL TO TT TV TZ UG VC VG"
            + " VI WS ZA ZM ZW ";

    /** Left-hand traffic changes which way roundabouts and U-turns are drawn. */
    boolean driveOnLeft() {
        if ("left".equals(drive)) return true;
        if ("right".equals(drive)) return false;
        if (country == null) {
            String cc = "";
            try {
                TelephonyManager tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
                if (tm != null) cc = tm.getNetworkCountryIso();
                if ((cc == null || cc.isEmpty()) && tm != null) cc = tm.getSimCountryIso();
            } catch (Exception ignored) {
                // no phone radio
            }
            if (cc == null || cc.isEmpty()) cc = Locale.getDefault().getCountry();
            country = cc == null ? "" : cc.toUpperCase(Locale.ROOT);
        }
        return !country.isEmpty() && LEFT_TRAFFIC.contains(" " + country + " ");
    }

    // ---------- "Arrow to home" ----------

    private boolean hasHome() {
        return !Double.isNaN(homeLat) && !Double.isNaN(homeLon);
    }

    void setHome() {
        Location l = heading.recent(60_000);
        if (l == null) {
            log("No GPS position yet, so home was not saved. Go outdoors, wait until the GPS line shows a fix, then tap Set home here again.");
            pushUpdate(true);
            return;
        }
        homeLat = l.getLatitude();
        homeLon = l.getLongitude();
        prefs.edit().putString("homeLat", Double.toString(homeLat)).putString("homeLon", Double.toString(homeLon)).apply();
        log("Home saved here" + (l.hasAccuracy() ? " (accurate to about " + Math.round(l.getAccuracy()) + " m)." : "."));
        arrowSector = -1;
        wantScreen = true;
        pushUpdate(true);
    }

    private byte[] setTimeNow() {
        Calendar c = Calendar.getInstance();
        return Protocol.setTime(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), "12".equals(clock));
    }

    @Override
    public void onHeading() {
        if (heading.pick(source, now())) {
            lastDeg = heading.deg;
            int s = Protocol.sectorWithHysteresis(heading.deg, sector);
            if (s != sector) {
                if (state == St.ON) log("Heading " + Math.round(heading.deg) + "° → " + Protocol.DIR_NAMES[s]);
                sector = s;
                wantScreen = true;
            }
        }
    }

    // ---------- state for the page ----------

    private void setState(St s) {
        state = s;
        pushUpdate(true);
    }

    private String buildUpdate() {
        try {
            JSONObject o = new JSONObject();
            o.put("state", state.js);
            o.put("phase", phase);
            o.put("sector", sector);
            o.put("deg", Double.isNaN(lastDeg) ? JSONObject.NULL : Math.round(lastDeg * 10) / 10.0);
            o.put("src", heading.src);
            o.put("speed", heading.speed >= 0 ? Math.round(heading.speed * 10) / 10.0 : JSONObject.NULL);
            o.put("gpsErr", heading.gpsErr);
            o.put("fix", heading.fixAt > 0);
            o.put("phoneSeen", heading.phoneSeen());
            o.put("btOff", btOff);
            o.put("pod", state == St.ON && "compass".equals(phase) ? podDesc : "");

            JSONObject g = new JSONObject();
            g.put("perm", heading.perm);
            g.put("on", heading.locationOn);
            g.put("age", heading.fixAt > 0 ? (now() - heading.fixAt) / 1000 : -1);
            g.put("acc", heading.accuracy >= 0 ? Math.round(heading.accuracy) : -1);
            g.put("used", heading.satsUsed);
            g.put("seen", heading.satsSeen);
            o.put("gps", g);

            o.put("navAccess", navAccess);
            o.put("navOn", navShowing());
            o.put("nav", navActive && nav != null ? nav.describe() : "");
            o.put("navIcon", navActive && nav != null ? (nav.icon >= 0 ? Protocol.iconName(nav.icon) : "no arrow") : "");
            o.put("driveLeft", driveOnLeft());
            o.put("roll", Double.isNaN(heading.roll) ? JSONObject.NULL : Math.round(heading.roll));
            o.put("pitch", Double.isNaN(heading.pitch) ? JSONObject.NULL : Math.round(heading.pitch));
            String homeText = "";
            if (hasHome()) {
                Location here = heading.recent(15000);
                if (here != null) {
                    float[] r = new float[1];
                    Location.distanceBetween(here.getLatitude(), here.getLongitude(), homeLat, homeLon, r);
                    homeText = NavParser.distText(Math.round(r[0])) + " from here";
                } else {
                    homeText = "set";
                }
            }
            o.put("home", homeText);
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private void pushUpdate(boolean force) {
        if (!force && !uiVisible) return;
        String s = buildUpdate();
        if (!force && s.equals(lastUpdate)) return;
        lastUpdate = s;
        Ui u = ui;
        if (u != null) u.onUpdate(s);
    }

    void log(String msg) {
        String line = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + msg;
        Log.i("Batpod", msg);
        logBuf.addLast(line);
        while (logBuf.size() > 400) logBuf.removeFirst();
        Ui u = ui;
        if (u != null) u.onLog(line);
    }

    private static long now() {
        return SystemClock.elapsedRealtime();
    }
}
