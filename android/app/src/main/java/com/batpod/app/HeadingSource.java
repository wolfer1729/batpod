package com.batpod.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;

/** Where the bike points: GPS course while moving, the phone's compass otherwise. Main thread. */
final class HeadingSource implements SensorEventListener, LocationListener {

    interface Callback {
        void onHeading();
    }

    private final Callback cb;
    private SensorManager sensors;
    private LocationManager location;
    private boolean running;
    private final float[] rot = new float[9];

    double gps = Double.NaN;
    long gpsAt;
    float speed = -1;
    long fixAt;
    String gpsErr = "";
    double phone = Double.NaN;
    long phoneAt;

    // Result of pick()
    double deg;
    String src = "";

    HeadingSource(Callback cb) {
        this.cb = cb;
    }

    @SuppressLint("MissingPermission")
    void start(Context ctx) {
        if (running) return;
        running = true;
        sensors = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        Sensor rv = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (rv != null) sensors.registerListener(this, rv, SensorManager.SENSOR_DELAY_UI);

        location = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            gpsErr = "Location permission is off, so there is no GPS heading.";
            return;
        }
        try {
            location.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper());
            gpsErr = location.isProviderEnabled(LocationManager.GPS_PROVIDER) ? "" : "Location (GPS) is switched off on this phone.";
        } catch (Exception e) {
            gpsErr = "GPS: " + e.getMessage();
        }
    }

    void stop() {
        if (!running) return;
        running = false;
        if (sensors != null) sensors.unregisterListener(this);
        try {
            if (location != null) location.removeUpdates(this);
        } catch (Exception ignored) {
            // nothing to undo
        }
    }

    void restart(Context ctx) {
        stop();
        start(ctx);
    }

    boolean phoneSeen() {
        return !Double.isNaN(phone);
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
        gpsErr = "";
        speed = l.hasSpeed() ? l.getSpeed() : -1;
        if (l.hasBearing() && speed >= 2f) { // about 7 km/h
            gps = l.getBearing();
            gpsAt = now;
        }
        cb.onHeading();
    }

    @Override
    public void onProviderDisabled(String provider) {
        gpsErr = "Location (GPS) is switched off on this phone.";
        cb.onHeading();
    }

    @Override
    public void onProviderEnabled(String provider) {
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
