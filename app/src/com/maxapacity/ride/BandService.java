package com.maxapacity.ride;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Foreground service that keeps GPS, compass heading, and the Band live-map
 * link active with the screen off, with zero active route or ride recording
 * required.
 */
public final class BandService extends Service
        implements LocationListener, SensorEventListener {

    static final String ACTION_START = "com.maxapacity.ride.BAND_START";
    static final String ACTION_STOP = "com.maxapacity.ride.BAND_STOP";

    private static final String CHANNEL = "band";
    private static final int NOTIFICATION_ID = 4;
    private static final float COMPASS_MAX_SPEED_MPS = 1.5f;
    private static final long WAKE_LOCK_TIMEOUT_MS = 12 * 60 * 60 * 1000L;

    private LocationManager locationManager;
    private SensorManager sensorManager;
    private PowerManager.WakeLock wakeLock;

    private final float[] rotationMatrix = new float[9];
    private final float[] orientation = new float[3];
    private boolean hasCompass;
    private float compassDeg;
    private float lastSpeedMps;
    private float lastAccuracyM = 10f;
    private String lastNotifText;

    private final Runnable bandListener = this::updateNotificationIfNeeded;

    @Override
    public void onCreate() {
        super.onCreate();
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "maxapacity:band");
            wakeLock.setReferenceCounted(false);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            BandLink.get(this).setMapActive(false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!promoteForeground()) {
            stopSelf();
            return START_NOT_STICKY;
        }

        if (wakeLock != null && !wakeLock.isHeld()) {
            try {
                wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
            } catch (RuntimeException ignored) {
            }
        }

        startLocationUpdates();
        startCompass();
        BandLink.get(this).addListener(bandListener);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        BandLink.get(this).removeListener(bandListener);
        stopLocationUpdates();
        stopCompass();
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (RuntimeException ignored) {
            }
        }
        super.onDestroy();
    }

    private boolean promoteForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, getString(R.string.band_channel), NotificationManager.IMPORTANCE_LOW));
        }

        String status = BandLink.get(this).statusText();
        lastNotifText = status;
        Notification n = buildNotification(status);

        boolean hasLocation = hasLocationPermission();
        boolean hasBluetooth = hasBluetoothPermission();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            int fgsType = 0;
            if (hasLocation) fgsType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            if (hasBluetooth) fgsType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            if (fgsType != 0) {
                try {
                    startForeground(NOTIFICATION_ID, n, fgsType);
                    return true;
                } catch (SecurityException | IllegalArgumentException ignored) {
                }
            }
            if (hasLocation) {
                try {
                    startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                    return true;
                } catch (SecurityException | IllegalArgumentException ignored) {
                }
            }
            try {
                startForeground(NOTIFICATION_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                return true;
            } catch (RuntimeException ignored) {
            }
        } else if (hasLocation) {
            try {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                return true;
            } catch (RuntimeException ignored) {
            }
        }

        try {
            startForeground(NOTIFICATION_ID, n);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Notification buildNotification(String statusText) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, RideActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 2,
                new Intent(this, BandService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_bolt)
                .setContentTitle(getString(R.string.band_active))
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_bolt), "Stop", stop).build());
        if (statusText != null && !statusText.isEmpty()) {
            b.setContentText(statusText);
        }
        return b.build();
    }

    private void updateNotificationIfNeeded() {
        String status = BandLink.get(this).statusText();
        if (status != null && status.equals(lastNotifText)) return;
        lastNotifText = status;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            try {
                nm.notify(NOTIFICATION_ID, buildNotification(status));
            } catch (RuntimeException ignored) {
            }
        }
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasBluetoothPermission() {
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void startLocationUpdates() {
        if (locationManager == null || !hasLocationPermission()) return;
        try {
            locationManager.removeUpdates(this);
            locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 1000L, 0f, this);
        } catch (SecurityException | IllegalArgumentException ignored) {
        }
        try {
            Location last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last == null) {
                last = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            }
            if (last != null) {
                onLocationChanged(last);
            }
        } catch (SecurityException | IllegalArgumentException ignored) {
        }
    }

    private void stopLocationUpdates() {
        if (locationManager == null) return;
        try {
            locationManager.removeUpdates(this);
        } catch (RuntimeException ignored) {
        }
    }

    private void startCompass() {
        if (sensorManager == null) return;
        Sensor sensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (sensor == null) {
            sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR);
        }
        if (sensor == null) return;
        sensorManager.unregisterListener(this);
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI);
    }

    private void stopCompass() {
        if (sensorManager == null) return;
        try {
            sensorManager.unregisterListener(this);
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public void onLocationChanged(Location location) {
        if (location == null) return;
        if (!RideState.get().isRecording()) {
            RideState.get().onLocation(location);
        }

        BandLink link = BandLink.get(this);
        if (link.demoMode()) return;

        float speedMps = location.hasSpeed() ? Math.max(0f, location.getSpeed()) : 0f;
        lastSpeedMps = speedMps;
        float accuracyM = location.hasAccuracy() ? Math.max(0f, location.getAccuracy()) : 10f;
        lastAccuracyM = accuracyM;

        float heading;
        if (speedMps >= COMPASS_MAX_SPEED_MPS && location.hasBearing()) {
            heading = normalizeDegrees(location.getBearing());
        } else if (hasCompass) {
            heading = compassDeg;
        } else if (location.hasBearing()) {
            heading = normalizeDegrees(location.getBearing());
        } else {
            heading = link.currentHeading();
        }

        link.onLocationUpdate(location.getLatitude(), location.getLongitude(),
                heading, speedMps, accuracyM);
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null || event.sensor == null) return;
        int type = event.sensor.getType();
        if (type != Sensor.TYPE_ROTATION_VECTOR
                && type != Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR) {
            return;
        }
        BandLink link = BandLink.get(this);
        if (link.demoMode()) return;

        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values);
        SensorManager.getOrientation(rotationMatrix, orientation);
        float rawDeg = normalizeDegrees((float) Math.toDegrees(orientation[0]));

        if (!hasCompass) {
            compassDeg = rawDeg;
            hasCompass = true;
        } else {
            float delta = shortestAngleDelta(rawDeg, compassDeg);
            compassDeg = normalizeDegrees(compassDeg + delta * 0.22f);
        }

        if (lastSpeedMps < COMPASS_MAX_SPEED_MPS
                && Math.abs(shortestAngleDelta(compassDeg, link.currentHeading())) >= 1.0f) {
            link.onLocationUpdate(link.currentLat(), link.currentLon(),
                    compassDeg, lastSpeedMps, lastAccuracyM);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    public void onProviderDisabled(String provider) {
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static float normalizeDegrees(float deg) {
        float m = deg % 360f;
        return m < 0f ? m + 360f : m;
    }

    private static float shortestAngleDelta(float a, float b) {
        float d = (a - b) % 360f;
        if (d > 180f) d -= 360f;
        if (d < -180f) d += 360f;
        return d;
    }
}
