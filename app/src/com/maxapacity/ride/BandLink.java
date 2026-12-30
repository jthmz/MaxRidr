package com.maxapacity.ride;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.location.Location;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Process-wide controller for the Xiaomi Smart Band 11 live-map link.
 *
 * Manages SPP credentials and connection lifecycle, always-on free-ride GPS +
 * bike telemetry streaming ({@code POS} every ~700 ms), offscreen map rendering
 * into both the phone's Band Pill Mirror and chunked {@code MAP_BEGIN} /
 * {@code MAP_CHUNK} / {@code MAP_END} frames with selective {@code MAP_ACK}
 * retransmission, Band {@code CMD} handling, and an SF e-moto demo loop.
 */
final class BandLink {

    private static final String PREF_ZOOM = "band_zoom";
    private static final String PREF_HEADING_UP = "band_heading_up";
    private static final String PREF_AOD = "band_aod";
    private static final String PREF_MAC = "band_mac";
    private static final String PREF_KEY = "band_key";
    private static final String PREF_NAME = "band_name";
    private static final String RPK_ASSET = "band/maxapacity-band11.rpk";

    private static final int MIN_ZOOM = 13;
    private static final int MAX_ZOOM = 18;
    private static final int DEFAULT_ZOOM = 16;
    private static final long POS_INTERVAL_MS = 700L;
    private static final long DEMO_INTERVAL_MS = 1000L;
    private static final long CHUNK_PACING_MS = 10L;
    private static final int MAX_FRAME_RETRIES = 3;
    private static final int MAX_LOGS = 250;
    private static final int MAX_BREADCRUMB = 120;
    private static final int MAX_LOG_READ_BYTES = 16 * 1024 * 1024;

    /** Scenic San Francisco e-moto free-ride loop for desk testing. */
    private static final double[][] DEMO_LOOP = {
            {37.7749, -122.4194}, // Civic Center / Market St
            {37.7816, -122.4112}, // Market & 7th
            {37.7897, -122.4014}, // Market & Montgomery
            {37.7955, -122.3937}, // Ferry Building / Embarcadero
            {37.8044, -122.4018}, // Pier 27
            {37.8080, -122.4177}, // Fisherman's Wharf
            {37.8058, -122.4320}, // Aquatic Park / Marina
            {37.7990, -122.4368}, // Lombard & Fillmore
            {37.7898, -122.4324}, // Pacific Heights
            {37.7814, -122.4262}, // Geary & Gough
    };

    private static final class PendingFrame {
        final int fid;
        final BandProtocol.Anchor anchor;
        final int totalBytes;
        final List<byte[]> chunks;
        final long crc32;
        final long sentAtMs;
        int retries;

        PendingFrame(int fid, BandProtocol.Anchor anchor, int totalBytes,
                     List<byte[]> chunks, long crc32, long sentAtMs) {
            this.fid = fid;
            this.anchor = anchor;
            this.totalBytes = totalBytes;
            this.chunks = chunks;
            this.crc32 = crc32;
            this.sentAtMs = sentAtMs;
        }
    }

    private static volatile BandLink instance;

    static BandLink get(Context context) {
        BandLink cur = instance;
        if (cur != null) return cur;
        synchronized (BandLink.class) {
            if (instance == null) {
                instance = new BandLink(context.getApplicationContext());
            }
            return instance;
        }
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Runnable> listeners = new ArrayList<>();
    private final ArrayDeque<String> logRing = new ArrayDeque<>(MAX_LOGS);
    private final SimpleDateFormat logTime = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private final AtomicInteger seqCounter = new AtomicInteger(0);
    private final AtomicInteger frameIdCounter = new AtomicInteger(0);

    private final ExecutorService renderExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "band-render");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService ioExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "band-io");
        t.setDaemon(true);
        return t;
    });

    private final BandMapRenderer renderer;
    private final XiaomiBandSpp spp;

    private volatile int state = XiaomiBandSpp.STATE_DISCONNECTED;
    private volatile String statusText = "Not linked";
    private volatile boolean mapActive;
    private volatile boolean demoMode;
    private volatile int zoom;
    private volatile boolean headingUp;
    private volatile boolean aodLock;
    private volatile String mac;
    private volatile String encryptKeyHex;
    private volatile String deviceName;

    private volatile double currentLat = DEMO_LOOP[0][0];
    private volatile double currentLon = DEMO_LOOP[0][1];
    private volatile float currentHeading = 42f;
    private volatile float currentSpeedMps = 0f;
    private volatile float currentAccuracyM = 8f;

    private volatile Bitmap previewBitmap;
    private volatile BandProtocol.Anchor lastAnchor;
    private volatile int lastFrameId;
    private volatile int lastFrameBytes;
    private volatile int lastFrameChunks;
    private volatile long lastRefreshAtMs;

    private volatile int installProgress;
    private volatile String installStatus = "";

    private final Object renderLock = new Object();
    private boolean renderInFlight;
    private boolean renderQueued;
    private volatile PendingFrame pendingFrame;

    private final List<RideState.Point> freeBreadcrumb = new ArrayList<>();
    private double lastCrumbLat = Double.NaN;
    private double lastCrumbLon = Double.NaN;

    private boolean posLoopScheduled;
    private int demoSegment;
    private double demoSegmentProgress;

    private final Runnable posTick = new Runnable() {
        @Override
        public void run() {
            if (!mapActive && !demoMode && !isConnected()) {
                posLoopScheduled = false;
                return;
            }
            onPosTick();
            main.postDelayed(this, POS_INTERVAL_MS);
        }
    };

    private final Runnable demoTick = new Runnable() {
        @Override
        public void run() {
            if (!demoMode) return;
            stepDemoRide();
            main.postDelayed(this, DEMO_INTERVAL_MS);
        }
    };

    private BandLink(Context appContext) {
        this.context = appContext;
        this.prefs = Units.prefs(appContext);
        this.zoom = clampZoom(prefs.getInt(PREF_ZOOM, DEFAULT_ZOOM));
        this.headingUp = prefs.getBoolean(PREF_HEADING_UP, true);
        this.aodLock = prefs.getBoolean(PREF_AOD, true);
        this.mac = safeTrim(prefs.getString(PREF_MAC, ""));
        this.encryptKeyHex = safeTrim(prefs.getString(PREF_KEY, ""));
        this.deviceName = safeTrim(prefs.getString(PREF_NAME, ""));

        Location known = RideState.get().lastLocation();
        if (known != null) {
            currentLat = known.getLatitude();
            currentLon = known.getLongitude();
            if (known.hasBearing()) currentHeading = normalizeDegrees(known.getBearing());
            if (known.hasSpeed()) currentSpeedMps = Math.max(0f, known.getSpeed());
            if (known.hasAccuracy()) currentAccuracyM = Math.max(0f, known.getAccuracy());
        }

        this.renderer = new BandMapRenderer(appContext);
        this.spp = new XiaomiBandSpp(appContext, new XiaomiBandSpp.Listener() {
            @Override
            public void onStateChanged(int newState, String message) {
                int prev = state;
                state = newState;
                statusText = (message != null && !message.isEmpty())
                        ? message : defaultStateText(newState);
                appendLog("State: " + statusText);
                if (newState == XiaomiBandSpp.STATE_CONNECTED
                        && prev != XiaomiBandSpp.STATE_CONNECTED) {
                    onBandConnected();
                } else if (newState == XiaomiBandSpp.STATE_DISCONNECTED
                        || newState == XiaomiBandSpp.STATE_ERROR) {
                    pendingFrame = null;
                }
                notifyListeners();
            }

            @Override
            public void onMessage(String json) {
                handleIncomingMessage(json);
            }

            @Override
            public void onLog(String line) {
                appendLog(line);
                notifyListeners();
            }

            @Override
            public void onInstallProgress(int percent, String status) {
                installProgress = Math.max(0, Math.min(100, percent));
                installStatus = status == null ? "" : status;
                if (!installStatus.isEmpty()) {
                    appendLog("[Install] " + installProgress + "%: " + installStatus);
                }
                notifyListeners();
            }
        });
    }

    // ---- Listeners ---------------------------------------------------------

    void addListener(Runnable r) {
        if (r == null) return;
        synchronized (listeners) {
            if (!listeners.contains(r)) listeners.add(r);
        }
    }

    void removeListener(Runnable r) {
        if (r == null) return;
        synchronized (listeners) {
            listeners.remove(r);
        }
    }

    private void notifyListeners() {
        main.post(() -> {
            List<Runnable> copy;
            synchronized (listeners) {
                if (listeners.isEmpty()) return;
                copy = new ArrayList<>(listeners);
            }
            for (int i = 0; i < copy.size(); i++) {
                copy.get(i).run();
            }
        });
    }

    // ---- State & Controls --------------------------------------------------

    int state() {
        return state;
    }

    String statusText() {
        return statusText;
    }

    boolean isConnected() {
        return state == XiaomiBandSpp.STATE_CONNECTED && spp.isConnected();
    }

    boolean mapActive() {
        return mapActive;
    }

    void setMapActive(boolean on) {
        if (mapActive == on) return;
        mapActive = on;
        if (on) {
            appendLog("Live Band map started (free-ride)");
            startBandService();
            ensurePosLoopRunning();
            forceRefreshMap();
        } else {
            appendLog("Live Band map stopped");
            stopBandService();
            if (!demoMode && !isConnected()) {
                stopPosLoop();
            }
        }
        notifyListeners();
    }

    int zoom() {
        return zoom;
    }

    void setZoom(int z) {
        int clamped = clampZoom(z);
        if (zoom == clamped) return;
        zoom = clamped;
        prefs.edit().putInt(PREF_ZOOM, clamped).apply();
        appendLog("Zoom Z" + clamped);
        if (mapActive || demoMode || isConnected()) {
            forceRefreshMap();
        }
        notifyListeners();
    }

    boolean headingUp() {
        return headingUp;
    }

    void toggleHeadingUp() {
        headingUp = !headingUp;
        prefs.edit().putBoolean(PREF_HEADING_UP, headingUp).apply();
        appendLog(headingUp ? "Orientation: Heading-Up" : "Orientation: North-Up");
        if (mapActive || demoMode || isConnected()) {
            forceRefreshMap();
        }
        notifyListeners();
    }

    boolean aodLock() {
        return aodLock;
    }

    void toggleAodLock() {
        setAodLockInternal(!aodLock, true);
    }

    private void setAodLockInternal(boolean on, boolean notifyBand) {
        aodLock = on;
        prefs.edit().putBoolean(PREF_AOD, on).apply();
        appendLog("Band keep-screen-on: " + (on ? "ON" : "OFF"));
        if (notifyBand && isConnected()) {
            final boolean keepOn = on;
            ioExec.execute(() -> {
                try {
                    JSONObject p = new JSONObject();
                    p.put("cmd", "toggle_keep_on");
                    p.put("keepOn", keepOn);
                    JSONObject env = new JSONObject();
                    env.put("v", 1);
                    env.put("t", "CMD");
                    env.put("seq", nextSeq());
                    env.put("ts", System.currentTimeMillis());
                    env.put("p", p);
                    spp.sendJson(env.toString());
                    appendLog("TX CMD: toggle_keep_on=" + (keepOn ? "ON" : "OFF"));
                    notifyListeners();
                } catch (Exception e) {
                    appendLog("TX CMD error: " + e.getMessage());
                    notifyListeners();
                }
            });
        }
        notifyListeners();
    }

    boolean demoMode() {
        return demoMode;
    }

    void setDemoMode(boolean on) {
        if (demoMode == on) return;
        demoMode = on;
        main.removeCallbacks(demoTick);
        if (on) {
            demoSegment = 0;
            demoSegmentProgress = 0.0;
            synchronized (freeBreadcrumb) {
                freeBreadcrumb.clear();
                lastCrumbLat = Double.NaN;
                lastCrumbLon = Double.NaN;
            }
            appendLog("Demo SF e-moto free-ride started");
            stepDemoRide();
            ensurePosLoopRunning();
            forceRefreshMap();
            main.postDelayed(demoTick, DEMO_INTERVAL_MS);
        } else {
            appendLog("Demo ride stopped");
            currentSpeedMps = 0f;
            if (!mapActive && !isConnected()) {
                stopPosLoop();
            }
        }
        notifyListeners();
    }

    // ---- Credentials & Pairing ---------------------------------------------

    String mac() {
        return mac;
    }

    String encryptKeyHex() {
        return encryptKeyHex;
    }

    String deviceName() {
        return deviceName;
    }

    void saveCredentials(String newMac, String newKeyHex, String newName) {
        String cleanMac = safeTrim(newMac).toUpperCase(Locale.US);
        String cleanKey = safeTrim(newKeyHex).replace(" ", "").replace(":", "");
        String cleanName = safeTrim(newName);
        mac = cleanMac;
        encryptKeyHex = cleanKey;
        deviceName = cleanName;
        prefs.edit()
                .putString(PREF_MAC, cleanMac)
                .putString(PREF_KEY, cleanKey)
                .putString(PREF_NAME, cleanName)
                .apply();
        appendLog("Saved credentials (" + (cleanMac.isEmpty() ? "no MAC" : cleanMac) + ")");
        notifyListeners();
    }

    XiaomiBandSpp.Credentials autoDetectBonded() {
        XiaomiBandSpp.Credentials found;
        try {
            found = XiaomiBandSpp.findBondedBand(context);
        } catch (RuntimeException e) {
            appendLog("Auto-detect unavailable: " + e.getMessage());
            notifyListeners();
            return null;
        }
        if (found == null) {
            appendLog("No bonded Xiaomi Band found");
            notifyListeners();
            return null;
        }
        String mergedMac = !safeTrim(found.mac).isEmpty() ? safeTrim(found.mac) : mac;
        String mergedKey = !safeTrim(encryptKeyHex).isEmpty()
                ? encryptKeyHex : safeTrim(found.encryptKeyHex);
        String mergedName = !safeTrim(found.name).isEmpty() ? safeTrim(found.name) : deviceName;
        saveCredentials(mergedMac, mergedKey, mergedName);
        appendLog("Detected bonded Band: " + (mergedName.isEmpty() ? mergedMac : mergedName));
        notifyListeners();
        return new XiaomiBandSpp.Credentials(mac, encryptKeyHex, deviceName);
    }

    XiaomiBandSpp.Credentials importMiFitnessBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        XiaomiBandSpp.Credentials parsed;
        try {
            parsed = XiaomiBandSpp.parseMiFitnessBytes(bytes);
        } catch (RuntimeException e) {
            appendLog("Mi Fitness parse error: " + e.getMessage());
            notifyListeners();
            return null;
        }
        if (parsed == null) {
            appendLog("No Band credentials found in log");
            notifyListeners();
            return null;
        }
        String parsedMac = safeTrim(parsed.mac).toUpperCase(Locale.US);
        String resolvedMac;
        if (isFullMac(parsedMac)) {
            resolvedMac = parsedMac;
        } else if (isFullMac(mac)) {
            resolvedMac = mac;
        } else {
            resolvedMac = parsedMac;
        }
        String parsedKey = safeTrim(parsed.encryptKeyHex);
        String resolvedKey = !parsedKey.isEmpty() ? parsedKey : encryptKeyHex;
        String parsedName = safeTrim(parsed.name);
        String resolvedName = !parsedName.isEmpty() ? parsedName : deviceName;

        saveCredentials(resolvedMac, resolvedKey, resolvedName);
        appendLog("Imported Mi Fitness credentials");
        notifyListeners();
        return new XiaomiBandSpp.Credentials(mac, encryptKeyHex, deviceName);
    }

    XiaomiBandSpp.Credentials tryImportFromDownloads() {
        List<File> candidates = new ArrayList<>();
        String[] logNames = {"XiaomiFit.main.log", "XiaomiFit.device.log"};
        for (String name : logNames) {
            candidates.add(new File("/sdcard/Download/" + name));
        }
        for (String name : logNames) {
            candidates.add(new File(
                    "/sdcard/Android/data/com.xiaomi.wearable/files/log/" + name));
        }
        try {
            File dl = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            if (dl != null) {
                for (String name : logNames) {
                    File f = new File(dl, name);
                    if (!f.getAbsolutePath().equals("/sdcard/Download/" + name)) {
                        candidates.add(f);
                    }
                }
            }
        } catch (RuntimeException ignored) {
        }

        for (File file : candidates) {
            if (!file.isFile() || !file.canRead()) continue;
            try {
                byte[] bytes = readFileTail(file, MAX_LOG_READ_BYTES);
                if (bytes.length == 0) continue;
                XiaomiBandSpp.Credentials creds = importMiFitnessBytes(bytes);
                if (creds != null) {
                    appendLog("Imported from " + file.getName());
                    notifyListeners();
                    return creds;
                }
            } catch (IOException | SecurityException ignored) {
            }
        }
        appendLog("No readable XiaomiFit.main.log or XiaomiFit.device.log found");
        notifyListeners();
        return null;
    }

    void connect() {
        String targetMac = mac;
        String targetKey = encryptKeyHex;
        String targetName = deviceName;
        if (targetMac.isEmpty()) {
            state = XiaomiBandSpp.STATE_ERROR;
            statusText = "Band MAC address required";
            appendLog("Connect skipped: MAC address is empty");
            notifyListeners();
            return;
        }
        if (targetKey.length() != 32) {
            state = XiaomiBandSpp.STATE_ERROR;
            statusText = "32-hex encryptKey required";
            appendLog("Connect skipped: encryptKey must be 32 hex chars");
            notifyListeners();
            return;
        }
        appendLog("Connecting to " + (targetName.isEmpty()
                ? targetMac : targetName + " (" + targetMac + ")"));
        notifyListeners();
        try {
            spp.connect(targetMac, targetKey, targetName);
        } catch (RuntimeException e) {
            state = XiaomiBandSpp.STATE_ERROR;
            statusText = "Bluetooth unavailable";
            appendLog("Connect failed: " + e.getMessage());
            notifyListeners();
        }
    }

    void disconnect() {
        pendingFrame = null;
        appendLog("Disconnect requested");
        try {
            spp.disconnect();
        } catch (RuntimeException ignored) {
        }
        state = XiaomiBandSpp.STATE_DISCONNECTED;
        statusText = "Disconnected";
        if (!mapActive && !demoMode) {
            stopPosLoop();
        }
        appendLog("Disconnected");
        notifyListeners();
    }

    // ---- RPK Sideloading & Launching ---------------------------------------

    boolean hasBundledRpk() {
        try (InputStream in = context.getAssets().open(RPK_ASSET)) {
            return in != null;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    void installBundledRpk() {
        appendLog("[Install] Loading bundled RPK (" + RPK_ASSET + ")");
        notifyListeners();
        ioExec.execute(() -> {
            byte[] bytes;
            try (InputStream in = context.getAssets().open(RPK_ASSET)) {
                bytes = readAllBytes(in);
            } catch (IOException | RuntimeException e) {
                installProgress = 0;
                installStatus = "Bundled RPK missing";
                appendLog("[Install] Bundled RPK missing: " + RPK_ASSET);
                notifyListeners();
                return;
            }
            installRpkBytes(bytes);
        });
    }

    void installRpkBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            installProgress = 0;
            installStatus = "Empty RPK";
            appendLog("[Install] Skipped: empty RPK");
            notifyListeners();
            return;
        }
        installProgress = 0;
        installStatus = "Starting install...";
        appendLog("[Install] Sideloading RPK (" + bytes.length + " B)");
        notifyListeners();
        final byte[] copy = bytes.clone();
        ioExec.execute(() -> {
            try {
                spp.sideloadRpk(copy);
            } catch (RuntimeException e) {
                installStatus = "Install failed: " + e.getMessage();
                appendLog("[Install] " + installStatus);
                notifyListeners();
            }
        });
    }

    void launchOnBand() {
        appendLog("[Apps] Launching Band app...");
        notifyListeners();
        ioExec.execute(() -> {
            try {
                spp.launchApp();
            } catch (RuntimeException e) {
                appendLog("[Apps] Launch failed: " + e.getMessage());
                notifyListeners();
            }
        });
    }

    // ---- Map Rendering & Streaming -----------------------------------------

    void forceRefreshMap() {
        appendLog("MAP_REFRESH requested (Z" + zoom + ", "
                + (headingUp ? "HDG-UP" : "NORTH-UP") + ")");
        notifyListeners();
        scheduleRender();
    }

    void onLocationUpdate(double lat, double lon, float headingDeg,
                          float speedMps, float accuracyM) {
        if (Double.isNaN(lat) || Double.isNaN(lon)) return;
        currentLat = lat;
        currentLon = lon;
        currentHeading = normalizeDegrees(headingDeg);
        currentSpeedMps = Math.max(0f, speedMps);
        currentAccuracyM = Math.max(0f, accuracyM);

        recordFreeBreadcrumb(lat, lon);

        if (mapActive || demoMode || isConnected()) {
            long now = SystemClock.elapsedRealtime();
            if (BandProtocol.needsMapRefresh(
                    lastAnchor, currentLat, currentLon, currentHeading,
                    zoom, headingUp, lastRefreshAtMs, now)) {
                scheduleRender();
            }
        }
        notifyListeners();
    }

    // ---- Read-only Snapshots -----------------------------------------------

    Bitmap previewBitmap() {
        return previewBitmap;
    }

    BandProtocol.Anchor lastAnchor() {
        return lastAnchor;
    }

    double currentLat() {
        return currentLat;
    }

    double currentLon() {
        return currentLon;
    }

    float currentHeading() {
        return currentHeading;
    }

    float currentSpeedMps() {
        return currentSpeedMps;
    }

    int lastFrameId() {
        return lastFrameId;
    }

    int lastFrameBytes() {
        return lastFrameBytes;
    }

    int lastFrameChunks() {
        return lastFrameChunks;
    }

    int installProgress() {
        return installProgress;
    }

    String installStatus() {
        return installStatus;
    }

    List<String> logs() {
        synchronized (logRing) {
            return new ArrayList<>(logRing);
        }
    }

    void clearLogs() {
        synchronized (logRing) {
            logRing.clear();
        }
        notifyListeners();
    }

    String logsText() {
        synchronized (logRing) {
            if (logRing.isEmpty()) return "";
            StringBuilder sb = new StringBuilder(logRing.size() * 64);
            boolean first = true;
            for (String line : logRing) {
                if (!first) sb.append('\n');
                sb.append(line);
                first = false;
            }
            return sb.toString();
        }
    }

    // ---- Internal Engine ---------------------------------------------------

    private void onBandConnected() {
        ioExec.execute(() -> {
            try {
                spp.sendJson(BandProtocol.makeHello(nextSeq()));
                appendLog("TX HELLO");
            } catch (RuntimeException e) {
                appendLog("HELLO send error: " + e.getMessage());
            }
            notifyListeners();
        });
        ensurePosLoopRunning();
        forceRefreshMap();
    }

    private void ensurePosLoopRunning() {
        main.post(() -> {
            if (posLoopScheduled) return;
            if (!mapActive && !demoMode && !isConnected()) return;
            posLoopScheduled = true;
            main.post(posTick);
        });
    }

    private void stopPosLoop() {
        main.post(() -> {
            posLoopScheduled = false;
            main.removeCallbacks(posTick);
        });
    }

    private void onPosTick() {
        long now = SystemClock.elapsedRealtime();
        if ((mapActive || demoMode || isConnected())
                && BandProtocol.needsMapRefresh(
                        lastAnchor, currentLat, currentLon, currentHeading,
                        zoom, headingUp, lastRefreshAtMs, now)) {
            scheduleRender();
        }

        if (!isConnected()) return;

        final boolean metric = Units.metric(context);
        final float displaySpeed = currentSpeedMps * (metric ? 3.6f : 2.2369363f);
        final String speedUnit = metric ? "km/h" : "mph";
        final String road = demoMode ? "SF Free-Ride Demo" : "Free Ride";
        final BandProtocol.BikeTelemetry bikeTelemetry = readBikeTelemetry();
        final double lat = currentLat;
        final double lon = currentLon;
        final float hdg = currentHeading;
        final float acc = currentAccuracyM;

        ioExec.execute(() -> {
            if (!isConnected()) return;
            try {
                int seq = nextSeq();
                String posJson = BandProtocol.makePos(
                        seq, lat, lon, hdg,
                        displaySpeed, speedUnit, acc, road, bikeTelemetry);
                spp.sendJson(posJson);
                appendLog(String.format(Locale.US, "TX POS #%d %.5f,%.5f %.1f%s hdg=%.0f",
                        seq, lat, lon, displaySpeed, speedUnit, hdg));
                notifyListeners();
            } catch (RuntimeException e) {
                appendLog("TX POS error: " + e.getMessage());
                notifyListeners();
            }
        });
    }

    private BandProtocol.BikeTelemetry readBikeTelemetry() {
        try {
            Bike bike = Bike.get(context);
            AntBms.Data b = bike.battery();
            Fardriver.Live c = bike.controller();
            boolean linked = (b != null || c != null);
            int soc = b != null ? b.soc : (c != null ? c.soc : -1);
            float volts = b != null ? b.volts : (c != null ? c.volts : 0f);
            float powerW = linked ? bike.powerW() : 0f;
            int tempC = Integer.MIN_VALUE;
            if (b != null) {
                int packMax = b.maxTempC();
                if (packMax != Integer.MIN_VALUE) tempC = Math.max(tempC, packMax);
                if (b.mosfetTempC != Integer.MIN_VALUE) tempC = Math.max(tempC, b.mosfetTempC);
            }
            if (c != null) {
                if (c.mosfetTempC != Integer.MIN_VALUE) tempC = Math.max(tempC, c.mosfetTempC);
                if (c.motorTempC != Integer.MIN_VALUE) tempC = Math.max(tempC, c.motorTempC);
            }
            return new BandProtocol.BikeTelemetry(soc, volts, powerW, tempC, linked);
        } catch (RuntimeException e) {
            return new BandProtocol.BikeTelemetry(-1, 0f, 0f, Integer.MIN_VALUE, false);
        }
    }

    private void scheduleRender() {
        synchronized (renderLock) {
            if (renderInFlight) {
                renderQueued = true;
                return;
            }
            renderInFlight = true;
        }
        renderExec.execute(this::runRenderLoop);
    }

    private void runRenderLoop() {
        while (true) {
            renderOneFrame();
            synchronized (renderLock) {
                if (renderQueued) {
                    renderQueued = false;
                } else {
                    renderInFlight = false;
                    return;
                }
            }
        }
    }

    private void renderOneFrame() {
        final double lat = currentLat;
        final double lon = currentLon;
        final float hdg = currentHeading;
        final int z = zoom;
        final boolean hu = headingUp;
        final List<RideState.Point> breadcrumb = snapshotBreadcrumb();
        final boolean allowNetwork = !isRobolectric();

        lastRefreshAtMs = SystemClock.elapsedRealtime();

        BandMapRenderer.RenderedFrame frame;
        try {
            frame = renderer.render(lat, lon, hdg, z, hu, breadcrumb, allowNetwork);
        } catch (RuntimeException e) {
            appendLog("Map render failed: " + e.getMessage());
            notifyListeners();
            return;
        }
        if (frame == null || frame.pngBytes == null) return;

        int fid = frameIdCounter.incrementAndGet();
        List<byte[]> chunks = splitChunks(frame.pngBytes, BandProtocol.MAX_CHUNK_BYTES);
        long crc = BandProtocol.crc32(frame.pngBytes);

        previewBitmap = frame.bitmap;
        lastAnchor = frame.anchor;
        lastFrameId = fid;
        lastFrameBytes = frame.pngBytes.length;
        lastFrameChunks = chunks.size();

        appendLog("Frame #" + fid + " " + frame.pngBytes.length + "B ("
                + chunks.size() + " chunks, " + frame.encodeMs + "ms)");
        notifyListeners();

        if (!isConnected()) return;

        PendingFrame pf = new PendingFrame(
                fid, frame.anchor, frame.pngBytes.length,
                chunks, crc, SystemClock.elapsedRealtime());
        pendingFrame = pf;
        ioExec.execute(() -> sendFullFrame(pf));
    }

    private void sendFullFrame(PendingFrame frame) {
        if (!isConnected()) return;
        try {
            appendLog("TX MAP_BEGIN #" + frame.fid + " (" + frame.totalBytes + "B, "
                    + frame.chunks.size() + " chunks)");
            notifyListeners();
            spp.sendJson(BandProtocol.makeMapBegin(
                    nextSeq(), frame.fid, frame.totalBytes, frame.chunks.size(), frame.anchor));
            for (int i = 0; i < frame.chunks.size(); i++) {
                if (!isConnected()) return;
                sleepQuietly(CHUNK_PACING_MS);
                spp.sendJson(BandProtocol.makeMapChunk(
                        nextSeq(), frame.fid, i, frame.chunks.size(), frame.chunks.get(i)));
            }
            if (!isConnected()) return;
            sleepQuietly(CHUNK_PACING_MS);
            spp.sendJson(BandProtocol.makeMapEnd(nextSeq(), frame.fid, frame.crc32));
            appendLog("TX MAP_END #" + frame.fid + " (" + frame.totalBytes + "B, "
                    + frame.chunks.size() + " chunks)");
            notifyListeners();
        } catch (RuntimeException e) {
            appendLog("TX MAP error: " + e.getMessage());
            notifyListeners();
        }
    }

    private void handleIncomingMessage(String rawJson) {
        JSONObject env;
        try {
            env = BandProtocol.parseEnvelope(rawJson);
        } catch (RuntimeException e) {
            return;
        }
        if (env == null) return;
        String type = env.optString("t", "");
        JSONObject p = env.optJSONObject("p");
        if (p == null) p = new JSONObject();

        switch (type) {
            case "HELLO_ACK": {
                String model = p.optString("model", "band11");
                appendLog("RX HELLO_ACK (" + model + ")");
                if (p.has("keepOn")) {
                    aodLock = p.optBoolean("keepOn", aodLock);
                    prefs.edit().putBoolean(PREF_AOD, aodLock).apply();
                }
                if (lastAnchor == null) {
                    forceRefreshMap();
                }
                notifyListeners();
                break;
            }
            case "MAP_ACK":
                handleMapAck(p);
                break;
            case "CMD":
                handleCommand(p.optString("cmd", ""));
                break;
            case "PING": {
                final long nonce = p.optLong("nonce", 0L);
                ioExec.execute(() -> {
                    if (isConnected()) {
                        spp.sendJson(BandProtocol.makePong(nextSeq(), nonce));
                        appendLog("RX PING -> TX PONG");
                        notifyListeners();
                    }
                });
                break;
            }
            case "PONG":
                appendLog("RX PONG");
                notifyListeners();
                break;
            default:
                break;
        }
    }

    private void handleMapAck(JSONObject p) {
        int fid = p.optInt("fid", -1);
        boolean ok = p.optBoolean("ok", false);
        PendingFrame cur = pendingFrame;

        if (ok) {
            long rtt = (cur != null && cur.fid == fid)
                    ? Math.max(1L, SystemClock.elapsedRealtime() - cur.sentAtMs) : 0L;
            if (cur != null && cur.fid == fid) pendingFrame = null;
            appendLog("RX MAP_ACK #" + fid + " OK" + (rtt > 0 ? " (" + rtt + "ms)" : ""));
            notifyListeners();
            return;
        }

        if (cur == null || cur.fid != fid) {
            appendLog("RX MAP_ACK #" + fid + " fail (no cached frame)");
            notifyListeners();
            return;
        }
        if (cur.retries >= MAX_FRAME_RETRIES) {
            appendLog("MAP_ACK #" + fid + " max retries reached");
            pendingFrame = null;
            notifyListeners();
            return;
        }
        cur.retries++;

        JSONArray missingArr = p.optJSONArray("missing");
        if (missingArr != null && missingArr.length() > 0) {
            List<Integer> missing = new ArrayList<>(missingArr.length());
            for (int i = 0; i < missingArr.length(); i++) {
                int idx = missingArr.optInt(i, -1);
                if (idx >= 0 && idx < cur.chunks.size()) missing.add(idx);
            }
            if (!missing.isEmpty()) {
                appendLog("TX MAP_CHUNK retransmit x" + missing.size() + " for #" + fid);
                notifyListeners();
                final PendingFrame frame = cur;
                ioExec.execute(() -> {
                    if (!isConnected()) return;
                    try {
                        for (int idx : missing) {
                            if (!isConnected()) return;
                            sleepQuietly(CHUNK_PACING_MS);
                            spp.sendJson(BandProtocol.makeMapChunk(
                                    nextSeq(), frame.fid, idx, frame.chunks.size(),
                                    frame.chunks.get(idx)));
                        }
                        if (!isConnected()) return;
                        sleepQuietly(CHUNK_PACING_MS);
                        spp.sendJson(BandProtocol.makeMapEnd(nextSeq(), frame.fid, frame.crc32));
                    } catch (RuntimeException e) {
                        appendLog("TX MAP_CHUNK retransmit error: " + e.getMessage());
                        notifyListeners();
                    }
                });
                return;
            }
        }

        appendLog("MAP_ACK #" + fid + " error (" + p.optString("err", "retry") + "), resending");
        notifyListeners();
        final PendingFrame frame = cur;
        ioExec.execute(() -> sendFullFrame(frame));
    }

    private void handleCommand(String cmd) {
        if (cmd.isEmpty()) return;
        appendLog("RX CMD: " + cmd);
        notifyListeners();
        main.post(() -> {
            switch (cmd) {
                case "zoom_in":
                    setZoom(zoom + 1);
                    break;
                case "zoom_out":
                    setZoom(zoom - 1);
                    break;
                case "toggle_heading":
                    toggleHeadingUp();
                    break;
                case "toggle_keep_on":
                    setAodLockInternal(!aodLock, false);
                    break;
                case "refresh_map":
                    forceRefreshMap();
                    break;
                default:
                    notifyListeners();
                    break;
            }
        });
    }

    // ---- Demo Ride Simulation ----------------------------------------------

    private void stepDemoRide() {
        int n = DEMO_LOOP.length;
        double[] a = DEMO_LOOP[demoSegment % n];
        double[] b = DEMO_LOOP[(demoSegment + 1) % n];
        double segMeters = distanceMeters(a[0], a[1], b[0], b[1]);
        // Realistic urban e-moto cruise speed: ~9.5 to 13.5 m/s (~21-30 mph / 34-49 km/h)
        float speedMps = (float) (11.2 + 2.2 * Math.sin(demoSegmentProgress * Math.PI));
        double stepFraction = segMeters > 1.0 ? (speedMps / segMeters) : 1.0;

        demoSegmentProgress += stepFraction;
        while (demoSegmentProgress >= 1.0) {
            demoSegmentProgress -= 1.0;
            demoSegment = (demoSegment + 1) % n;
            a = DEMO_LOOP[demoSegment];
            b = DEMO_LOOP[(demoSegment + 1) % n];
        }

        double lat = a[0] + (b[0] - a[0]) * demoSegmentProgress;
        double lon = a[1] + (b[1] - a[1]) * demoSegmentProgress;
        float heading = bearingDegrees(a[0], a[1], b[0], b[1]);
        onLocationUpdate(lat, lon, heading, speedMps, 3.0f);
    }

    // ---- Service Lifecycle Helpers -----------------------------------------

    private void startBandService() {
        Intent intent = new Intent(context, BandService.class)
                .setAction(BandService.ACTION_START);
        try {
            context.startForegroundService(intent);
        } catch (RuntimeException e) {
            try {
                context.startService(intent);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void stopBandService() {
        Intent intent = new Intent(context, BandService.class)
                .setAction(BandService.ACTION_STOP);
        try {
            context.stopService(intent);
        } catch (RuntimeException ignored) {
        }
    }

    // ---- Breadcrumb & Utilities --------------------------------------------

    private void recordFreeBreadcrumb(double lat, double lon) {
        synchronized (freeBreadcrumb) {
            if (!Double.isNaN(lastCrumbLat)
                    && distanceMeters(lastCrumbLat, lastCrumbLon, lat, lon) < 8.0) {
                return;
            }
            lastCrumbLat = lat;
            lastCrumbLon = lon;
            Location loc = new Location("band");
            loc.setLatitude(lat);
            loc.setLongitude(lon);
            loc.setTime(System.currentTimeMillis());
            freeBreadcrumb.add(new RideState.Point(loc));
            if (freeBreadcrumb.size() > MAX_BREADCRUMB) {
                freeBreadcrumb.remove(0);
            }
        }
    }

    private List<RideState.Point> snapshotBreadcrumb() {
        try {
            RideState rs = RideState.get();
            if (rs.isRecording()) {
                List<RideState.Point> track = rs.track();
                if (!track.isEmpty()) {
                    int from = Math.max(0, track.size() - MAX_BREADCRUMB);
                    return new ArrayList<>(track.subList(from, track.size()));
                }
            }
        } catch (RuntimeException ignored) {
        }
        synchronized (freeBreadcrumb) {
            return new ArrayList<>(freeBreadcrumb);
        }
    }

    private int nextSeq() {
        return seqCounter.incrementAndGet();
    }

    private void appendLog(String msg) {
        if (msg == null || msg.isEmpty()) return;
        String ts;
        synchronized (logTime) {
            ts = logTime.format(new Date());
        }
        String line = ts + " " + msg;
        synchronized (logRing) {
            while (logRing.size() >= MAX_LOGS) {
                logRing.removeFirst();
            }
            logRing.addLast(line);
        }
    }

    private static List<byte[]> splitChunks(byte[] data, int maxChunkBytes) {
        int chunkSize = Math.max(256, maxChunkBytes);
        List<byte[]> out = new ArrayList<>((data.length + chunkSize - 1) / chunkSize);
        if (data.length == 0) {
            out.add(new byte[0]);
            return out;
        }
        for (int off = 0; off < data.length; off += chunkSize) {
            int len = Math.min(chunkSize, data.length - off);
            byte[] slice = new byte[len];
            System.arraycopy(data, off, slice, 0, len);
            out.add(slice);
        }
        return out;
    }

    private static int clampZoom(int z) {
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, z));
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    private static boolean isFullMac(String m) {
        if (m == null || m.length() != 17) return false;
        for (int i = 0; i < 17; i++) {
            char c = m.charAt(i);
            if (i % 3 == 2) {
                if (c != ':') return false;
            } else if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F')
                    || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static String defaultStateText(int s) {
        if (s == XiaomiBandSpp.STATE_CONNECTING) return "Connecting";
        if (s == XiaomiBandSpp.STATE_AUTH) return "Authenticating";
        if (s == XiaomiBandSpp.STATE_CONNECTED) return "Connected";
        if (s == XiaomiBandSpp.STATE_ERROR) return "Connection error";
        return "Disconnected";
    }

    private static float normalizeDegrees(float deg) {
        float m = deg % 360f;
        return m < 0f ? m + 360f : m;
    }

    private static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double dy = (lat2 - lat1) * 111320.0;
        double dx = (lon2 - lon1) * 111320.0 * Math.cos(Math.toRadians((lat1 + lat2) * 0.5));
        return Math.hypot(dx, dy);
    }

    private static float bearingDegrees(double lat1, double lon1, double lat2, double lon2) {
        double dy = (lat2 - lat1) * 111320.0;
        double dx = (lon2 - lon1) * 111320.0 * Math.cos(Math.toRadians(lat1));
        return normalizeDegrees((float) Math.toDegrees(Math.atan2(dx, dy)));
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0 || isRobolectric()) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean isRobolectric() {
        return "robolectric".equalsIgnoreCase(Build.FINGERPRINT);
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] readFileTail(File file, int maxBytes) throws IOException {
        long len = file.length();
        try (FileInputStream fis = new FileInputStream(file)) {
            if (len > maxBytes) {
                long toSkip = len - maxBytes;
                while (toSkip > 0) {
                    long skipped = fis.skip(toSkip);
                    if (skipped <= 0) break;
                    toSkip -= skipped;
                }
            }
            return readAllBytes(fis);
        }
    }
}
