package com.batpod.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/** Where the bike points: GPS course while moving, the phone's compass otherwise. Main thread. */
final class HeadingSource implements SensorEventListener, LocationListener {

    interface Callback {
        void onHeading();
    }

    static final float MIN_SPEED = 2f; // m/s, about 7 km/h: below this the GPS course wanders

    private final Callback cb;
    private SensorManager sensors;
    private LocationManager location;
    private boolean running;
    private final float[] rot = new float[9];

    double gps = Double.NaN;
    long gpsAt;
    float speed = -1;
    long fixAt;
    float accuracy = -1;
    Location last;          // latest GPS position
    String perm = "none";   // location permission: "ok" (precise), "approx" or "none"
    boolean locationOn = true;
    int satsUsed = -1, satsSeen = -1;
    String gpsErr = "";
    double phone = Double.NaN;
    long phoneAt;
    double roll = Double.NaN, pitch = Double.NaN; // phone mounted upright: lean (right +) and nose-up
    private Location anchor; // for a course worked out from positions

    // Result of pick()
    double deg;
    String src = "";

    HeadingSource(Callback cb) {
        this.cb = cb;
    }

    private final GnssStatus.Callback gnss = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(GnssStatus s) {
            int used = 0;
            for (int i = 0; i < s.getSatelliteCount(); i++) if (s.usedInFix(i)) used++;
            satsUsed = used;
            satsSeen = s.getSatelliteCount();
        }

        @Override
        public void onStopped() {
            satsUsed = satsSeen = -1;
        }
    };

    static String permOf(Context ctx) {
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) return "ok";
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) return "approx";
        return "none";
    }

    @SuppressLint("MissingPermission")
    void start(Context ctx) {
        if (running) return;
        running = true;
        sensors = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        Sensor rv = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (rv != null) sensors.registerListener(this, rv, SensorManager.SENSOR_DELAY_UI);

        location = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        perm = permOf(ctx);
        locationOn = location != null && isOn();
        if (!"ok".equals(perm)) {
            gpsErr = "approx".equals(perm)
                    ? "Batpod only has approximate location, which has no GPS. Allow precise location."
                    : "Batpod is not allowed to use location, so there is no GPS.";
            return;
        }
        try {
            location.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper());
            location.registerGnssStatusCallback(gnss, new Handler(Looper.getMainLooper()));
            gpsErr = locationOn ? "" : "Location is switched off on this phone.";
        } catch (Exception e) {
            gpsErr = "GPS: " + e.getMessage();
        }
    }

    private boolean isOn() {
        try {
            if (Build.VERSION.SDK_INT >= 28 && !location.isLocationEnabled()) return false;
            return location.isProviderEnabled(LocationManager.GPS_PROVIDER);
        } catch (Exception e) {
            return true;
        }
    }

    void stop() {
        if (!running) return;
        running = false;
        if (sensors != null) sensors.unregisterListener(this);
        try {
            if (location != null) {
                location.removeUpdates(this);
                location.unregisterGnssStatusCallback(gnss);
            }
        } catch (Exception ignored) {
            // nothing to undo
        }
        satsUsed = satsSeen = -1;
    }

    void restart(Context ctx) {
        stop();
        start(ctx);
    }

    /** After the user comes back from Settings: start GPS if precise location was just allowed. */
    void recheck(Context ctx) {
        if (!running) return;
        boolean on = location != null && isOn();
        if (!permOf(ctx).equals(perm) || on != locationOn) restart(ctx);
    }

    boolean phoneSeen() {
        return !Double.isNaN(phone);
    }

    /** A recent GPS position (within maxAgeMs), or null. */
    Location recent(long maxAgeMs) {
        return last != null && SystemClock.elapsedRealtime() - fixAt < maxAgeMs ? last : null;
    }

    /** Picks the heading for source "auto", "gps" or "phone"; false when there is none. Sets deg and src. */
    boolean pick(String source, long now) {
        boolean g = !Double.isNaN(gps) && now - gpsAt < 4000;
        boolean p = !Double.isNaN(phone) && now - phoneAt < 2000;
        if ("gps".equals(source)) p = false;
        if ("phone".equals(source)) g = false;
        if (g) {
            deg = gps;
            src = "gps";
            return true;
        }
        if (p) {
            deg = phone;
            src = "phone";
            return true;
        }
        src = "";
        return false;
    }

    // ---------- GPS ----------

    @Override
    public void onLocationChanged(Location l) {
        long now = SystemClock.elapsedRealtime();
        fixAt = now;
        last = l;
        gpsErr = "";
        locationOn = true;
        accuracy = l.hasAccuracy() ? l.getAccuracy() : -1;
        float spd = l.hasSpeed() ? l.getSpeed() : -1;
        double course = l.hasBearing() ? l.getBearing() : Double.NaN;

        // Some phones leave out speed or course: work them out from how far we moved.
        if (anchor == null) {
            anchor = l;
        } else {
            float moved = anchor.distanceTo(l);
            double secs = (l.getElapsedRealtimeNanos() - anchor.getElapsedRealtimeNanos()) / 1e9;
            if (moved >= Math.max(10f, accuracy) && secs > 0) {
                if (spd < 0) spd = (float) (moved / secs);
                if (Double.isNaN(course)) course = (anchor.bearingTo(l) + 360) % 360;
                anchor = l;
            } else if (secs > 20) {
                anchor = l;
            }
        }
        speed = spd;
        if (!Double.isNaN(course) && spd >= MIN_SPEED) {
            gps = course;
            gpsAt = now;
        }
        cb.onHeading();
    }

    @Override
    public void onProviderDisabled(String provider) {
        locationOn = false;
        gpsErr = "Location is switched off on this phone.";
        cb.onHeading();
    }

    @Override
    public void onProviderEnabled(String provider) {
        locationOn = true;
        gpsErr = "";
        cb.onHeading();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onStatusChanged(String provider, int status, Bundle extras) {
        // not used
    }

    // ---------- phone compass ----------

    @Override
    public void onSensorChanged(SensorEvent e) {
        SensorManager.getRotationMatrixFromVector(rot, e.values);
        double ux = rot[6], uy = rot[7], uz = rot[8]; // "up" in the phone's own axes
        roll = Math.toDegrees(Math.atan2(-ux, uy));
        pitch = Math.toDegrees(Math.atan2(-uz, Math.hypot(ux, uy)));
        // Columns of rot are the phone's axes in east / north / up.
        double yE = rot[1], yN = rot[4];
        double zE = rot[2], zN = rot[5], zU = rot[8];
        double fE, fN;
        if (Math.abs(zU) < 0.7) { // upright in a mount: the back of the phone faces forward
            fE = -zE;
            fN = -zN;
        } else {                  // lying flat: the top of the phone faces forward
            fE = yE;
            fN = yN;
        }
        if (Math.hypot(fE, fN) < 0.2) return;
        double h = (Math.toDegrees(Math.atan2(fE, fN)) + 360) % 360;
        if (Double.isNaN(phone)) {
            phone = h;
        } else {
            double d = ((h - phone + 540) % 360) - 180;
            phone = (phone + 0.2 * d + 360) % 360;
        }
        phoneAt = SystemClock.elapsedRealtime();
        cb.onHeading();
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        // not used
    }
}
