package com.maxapacity.ride;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.LruCache;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Offline-capable 212x520 Slippy dark tile map renderer for the Xiaomi Smart
 * Band 11. Requires zero route: renders dark CartoDB tiles (with two-tier
 * memory + disk LRU caching), falls back gracefully to a MAXAPACITY tactical
 * graphite/cyan grid when offline, overlays the rider's live Voltage Yellow
 * GPS breadcrumb trail, and encodes via {@link BandPngEncoder}.
 */
final class BandMapRenderer {

    static final class RenderedFrame {
        final Bitmap bitmap;
        final byte[] pngBytes;
        final BandProtocol.Anchor anchor;
        final long encodeMs;

        RenderedFrame(Bitmap bitmap, byte[] pngBytes, BandProtocol.Anchor anchor, long encodeMs) {
            this.bitmap = bitmap;
            this.pngBytes = pngBytes;
            this.anchor = anchor;
            this.encodeMs = encodeMs;
        }
    }

    private static final int TILE_SIZE = 256;
    private static final int MEM_CACHE_MAX_TILES = 48;
    private static final int DISK_CACHE_MAX_TILES = 300;
    private static final int DISK_CACHE_TRIM_TARGET = 250;
    private static final int CONNECT_TIMEOUT_MS = 4000;
    private static final int READ_TIMEOUT_MS = 5000;
    private static final int MAX_BREADCRUMB_POINTS = 250;
    private static final double MAX_MERCATOR_LAT = 85.05112878;
    private static final double METERS_PER_DEG_LAT = 111320.0;
    private static final double EQUATOR_MPP_Z0 = 156543.03392;
    private static final int RIDER_Y_HEADING_UP = 340;
    private static final int RIDER_Y_NORTH_UP = BandProtocol.BAND_H / 2;

    private static final String TILE_URL_TEMPLATE =
            "https://a.basemaps.cartocdn.com/dark_all/%d/%d/%d.png";
    private static final String USER_AGENT = "MAXAPACITY-Ride/1.0";

    // MAXAPACITY graphite + Tron Cyan + Voltage Yellow palette.
    private static final int COLOR_BG = 0xFF0D0E12;
    private static final int COLOR_GRID_MAJOR = 0x331FE0FA;
    private static final int COLOR_GRID_MINOR = 0x181FE0FA;
    private static final int COLOR_GRID_CROSS = 0x551FE0FA;
    private static final int COLOR_BREADCRUMB = 0xFFFFEB1A;

    private final File diskCacheDir;
    private final LruCache<String, Bitmap> memCache = new LruCache<>(MEM_CACHE_MAX_TILES);
    private final Object diskLock = new Object();
    private int writesSincePrune;

    private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint gridMajorPaint = new Paint();
    private final Paint gridMinorPaint = new Paint();
    private final Paint gridCrossPaint = new Paint();
    private final Paint trailPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    BandMapRenderer(Context context) {
        if (context != null && context.getCacheDir() != null) {
            this.diskCacheDir = new File(context.getCacheDir(), "band-tiles");
            if (!diskCacheDir.exists()) {
                diskCacheDir.mkdirs();
            }
        } else {
            this.diskCacheDir = null;
        }

        gridMajorPaint.setColor(COLOR_GRID_MAJOR);
        gridMajorPaint.setStrokeWidth(1f);
        gridMajorPaint.setStyle(Paint.Style.STROKE);

        gridMinorPaint.setColor(COLOR_GRID_MINOR);
        gridMinorPaint.setStrokeWidth(1f);
        gridMinorPaint.setStyle(Paint.Style.STROKE);

        gridCrossPaint.setColor(COLOR_GRID_CROSS);
        gridCrossPaint.setStrokeWidth(1.25f);
        gridCrossPaint.setStyle(Paint.Style.STROKE);

        trailPaint.setColor(COLOR_BREADCRUMB);
        trailPaint.setStrokeWidth(3f);
        trailPaint.setStyle(Paint.Style.STROKE);
        trailPaint.setStrokeCap(Paint.Cap.ROUND);
        trailPaint.setStrokeJoin(Paint.Join.ROUND);
    }

    RenderedFrame render(double lat, double lon, float headingDeg, int zoom,
                         boolean headingUp, List<RideState.Point> breadcrumb,
                         boolean allowNetwork) {
        int z = Math.max(1, Math.min(19, zoom));
        double safeLat = clampLat(Double.isFinite(lat) ? lat : 0.0);
        double safeLon = Double.isFinite(lon) ? lon : 0.0;
        double safeHdg = Double.isFinite(headingDeg)
                ? (((headingDeg % 360.0) + 360.0) % 360.0)
                : 0.0;

        double mpp = EQUATOR_MPP_Z0 * Math.cos(Math.toRadians(safeLat)) / Math.pow(2.0, z);
        double bearing = headingUp ? safeHdg : 0.0;
        int rx = BandProtocol.BAND_W / 2;
        int ry = headingUp ? RIDER_Y_HEADING_UP : RIDER_Y_NORTH_UP;

        double centerLat = safeLat;
        double centerLon = safeLon;
        if (headingUp) {
            double forwardMeters = (RIDER_Y_HEADING_UP - (BandProtocol.BAND_H / 2.0)) * mpp;
            double bRad = Math.toRadians(bearing);
            double dNorth = forwardMeters * Math.cos(bRad);
            double dEast = forwardMeters * Math.sin(bRad);
            double cosLat = Math.max(0.01, Math.cos(Math.toRadians(safeLat)));
            centerLat = clampLat(safeLat + dNorth / METERS_PER_DEG_LAT);
            centerLon = safeLon + dEast / (METERS_PER_DEG_LAT * cosLat);
        }

        BandProtocol.Anchor anchor = new BandProtocol.Anchor(
                centerLat, centerLon, mpp, bearing, rx, ry, z, headingUp);

        Bitmap bitmap = Bitmap.createBitmap(
                BandProtocol.BAND_W, BandProtocol.BAND_H, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(COLOR_BG);

        // Compute world pixel center and rotated tile coverage bounds.
        double cx = lonToWorldX(centerLon, z);
        double cy = latToWorldY(centerLat, z);
        double halfDiag = Math.hypot(BandProtocol.BAND_W * 0.5, BandProtocol.BAND_H * 0.5) + 4.0;

        int minTx = (int) Math.floor((cx - halfDiag) / TILE_SIZE);
        int maxTx = (int) Math.floor((cx + halfDiag) / TILE_SIZE);
        int minTy = (int) Math.floor((cy - halfDiag) / TILE_SIZE);
        int maxTy = (int) Math.floor((cy + halfDiag) / TILE_SIZE);
        int maxTile = 1 << z;

        canvas.save();
        canvas.translate(BandProtocol.BAND_W * 0.5f, BandProtocol.BAND_H * 0.5f);
        if (bearing != 0.0) {
            canvas.rotate((float) -bearing);
        }

        for (int ty = minTy; ty <= maxTy; ty++) {
            for (int tx = minTx; tx <= maxTx; tx++) {
                float left = (float) (tx * (double) TILE_SIZE - cx);
                float top = (float) (ty * (double) TILE_SIZE - cy);

                Bitmap tile = null;
                if (ty >= 0 && ty < maxTile) {
                    int wrappedTx = ((tx % maxTile) + maxTile) % maxTile;
                    tile = getTile(z, wrappedTx, ty, allowNetwork);
                }

                if (tile != null) {
                    canvas.drawBitmap(tile, left, top, tilePaint);
                } else {
                    drawFallbackGridTile(canvas, left, top);
                }
            }
        }
        canvas.restore();

        // Overlay rider's live GPS breadcrumb trail in MAXAPACITY Voltage Yellow.
        if (breadcrumb != null && breadcrumb.size() >= 2) {
            drawBreadcrumb(canvas, anchor, breadcrumb);
        }

        long t0 = System.nanoTime();
        byte[] pngBytes = BandPngEncoder.encode(bitmap);
        long encodeMs = (System.nanoTime() - t0) / 1_000_000L;

        return new RenderedFrame(bitmap, pngBytes, anchor, encodeMs);
    }

    private void drawFallbackGridTile(Canvas canvas, float left, float top) {
        // Minor tactical gridlines every 32 px.
        for (int d = 32; d < TILE_SIZE; d += 32) {
            if ((d & 63) == 0) continue;
            canvas.drawLine(left + d, top, left + d, top + TILE_SIZE, gridMinorPaint);
            canvas.drawLine(left, top + d, left + TILE_SIZE, top + d, gridMinorPaint);
        }
        // Major tactical gridlines every 64 px.
        for (int d = 0; d < TILE_SIZE; d += 64) {
            canvas.drawLine(left + d, top, left + d, top + TILE_SIZE, gridMajorPaint);
            canvas.drawLine(left, top + d, left + TILE_SIZE, top + d, gridMajorPaint);
        }
        // Subtle crosshair ticks at major intersections.
        for (int y = 0; y < TILE_SIZE; y += 64) {
            for (int x = 0; x < TILE_SIZE; x += 64) {
                canvas.drawLine(left + x - 3f, top + y, left + x + 3f, top + y, gridCrossPaint);
                canvas.drawLine(left + x, top + y - 3f, left + x, top + y + 3f, gridCrossPaint);
            }
        }
    }

    private void drawBreadcrumb(Canvas canvas, BandProtocol.Anchor anchor,
                                List<RideState.Point> breadcrumb) {
        int size = breadcrumb.size();
        int start = Math.max(0, size - MAX_BREADCRUMB_POINTS);
        Path path = new Path();
        boolean started = false;

        for (int i = start; i < size; i++) {
            RideState.Point pt = breadcrumb.get(i);
            if (pt == null) continue;
            BandProtocol.Projection proj = BandProtocol.project(anchor, pt.lat, pt.lon, 0.0);
            if (!started) {
                path.moveTo(proj.px, proj.py);
                started = true;
            } else {
                path.lineTo(proj.px, proj.py);
            }
        }

        if (started) {
            canvas.drawPath(path, trailPaint);
        }
    }

    private Bitmap getTile(int z, int x, int y, boolean allowNetwork) {
        String key = z + "_" + x + "_" + y;

        Bitmap cached = memCache.get(key);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }

        Bitmap diskBmp = readTileFromDisk(key);
        if (diskBmp != null) {
            memCache.put(key, diskBmp);
            return diskBmp;
        }

        if (!allowNetwork) {
            return null;
        }

        byte[] bytes = downloadTile(z, x, y);
        if (bytes == null || bytes.length == 0) {
            return null;
        }

        Bitmap decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (decoded == null) {
            return null;
        }

        writeTileToDisk(key, bytes);
        memCache.put(key, decoded);
        return decoded;
    }

    private Bitmap readTileFromDisk(String key) {
        if (diskCacheDir == null) return null;
        File file = new File(diskCacheDir, key + ".png");
        synchronized (diskLock) {
            if (!file.isFile() || file.length() <= 0) {
                return null;
            }
            file.setLastModified(System.currentTimeMillis());
            try (FileInputStream fis = new FileInputStream(file)) {
                return BitmapFactory.decodeStream(fis);
            } catch (IOException ignored) {
                return null;
            }
        }
    }

    private void writeTileToDisk(String key, byte[] bytes) {
        if (diskCacheDir == null) return;
        synchronized (diskLock) {
            if (!diskCacheDir.exists()) {
                diskCacheDir.mkdirs();
            }
            File target = new File(diskCacheDir, key + ".png");
            File tmp = new File(diskCacheDir, key + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(bytes);
                fos.flush();
            } catch (IOException e) {
                tmp.delete();
                return;
            }
            if (!tmp.renameTo(target)) {
                tmp.delete();
                return;
            }
            writesSincePrune++;
            if (writesSincePrune >= 20) {
                writesSincePrune = 0;
                pruneDiskCacheLocked();
            }
        }
    }

    private void pruneDiskCacheLocked() {
        File[] files = diskCacheDir.listFiles();
        if (files == null || files.length <= DISK_CACHE_MAX_TILES) {
            return;
        }
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        int toDelete = files.length - DISK_CACHE_TRIM_TARGET;
        for (int i = 0; i < toDelete && i < files.length; i++) {
            files[i].delete();
        }
    }

    private byte[] downloadTile(int z, int x, int y) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(String.format(Locale.US, TILE_URL_TEMPLATE, z, x, y));
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setUseCaches(true);

            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) {
                        out.write(buf, 0, n);
                    }
                }
                return out.toByteArray();
            }
        } catch (IOException ignored) {
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static double clampLat(double lat) {
        if (lat > MAX_MERCATOR_LAT) return MAX_MERCATOR_LAT;
        if (lat < -MAX_MERCATOR_LAT) return -MAX_MERCATOR_LAT;
        return lat;
    }

    private static double lonToWorldX(double lon, int z) {
        double n = (double) (1 << z);
        return ((lon + 180.0) / 360.0) * n * TILE_SIZE;
    }

    private static double latToWorldY(double lat, int z) {
        double n = (double) (1 << z);
        double latRad = Math.toRadians(clampLat(lat));
        double merc = Math.log(Math.tan(latRad) + 1.0 / Math.cos(latRad)) / Math.PI;
        return (1.0 - merc) * 0.5 * n * TILE_SIZE;
    }
}
