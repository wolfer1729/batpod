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
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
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
    private boolean logPackets;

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

    private final ArrayDeque<String> logBuf = new ArrayDeque<>();
    private String lastUpdate = "";

    private Core(Context ctx) {
        this.ctx = ctx;
        this.prefs = ctx.getSharedPreferences("batpod", Context.MODE_PRIVATE);
        this.bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        String saved = prefs.getString("settings", null);
        if (saved != null) applySettings(saved, false);
        main.post(tick);
    }

    // ---------- page / activity ----------

    void setUi(Ui u) {
        ui = u;
    }

    void setUiVisible(boolean visible) {
        uiVisible = visible;
        if (visible) heading.start(ctx);
        else if (state == St.IDLE) heading.stop();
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
            String oldTime = time, oldClock = clock;
            time = o.optString("time", time);
            source = o.optString("source", source);
            clock = o.optString("clock", clock);
            night = o.optString("night", night);
            logPackets = o.optBoolean("logPackets", logPackets);
            prefs.edit().putString("settings", json).apply();
            if (!live) return;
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
        log(sector >= 0 ? "Connected. Sending the compass." : "Connected. The compass starts as soon as there is a heading.");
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
        if ("switch".equals(time)) {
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

        if ("compass".equals(phase) && sector >= 0 && idle()) {
            int minute = Calendar.getInstance().get(Calendar.MINUTE);
            boolean timeChanged = time.startsWith("under") && minute != lastMinute;
            if (wantScreen || timeChanged || now - lastScreen >= REFRESH_MS) {
                wantScreen = false;
                lastScreen = now;
                lastMinute = minute;
                send(compassNow(), "compass " + Protocol.DIR_NAMES[sector]);
            }
        }
    }

    private byte[] compassNow() {
        Calendar c = Calendar.getInstance();
        int h = c.get(Calendar.HOUR_OF_DAY);
        boolean isNight = "night".equals(night) || ("auto".equals(night) && (h >= 18 || h < 6));
        int[] bottom = null;
        int b10 = 0;
        if (time.startsWith("under")) {
            bottom = Protocol.clockBottom(h, c.get(Calendar.MINUTE), "12".equals(clock));
            b10 = "under2".equals(time) ? 0x41 : 0;
        }
        return Protocol.compass(sector, isNight, bottom, b10);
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
