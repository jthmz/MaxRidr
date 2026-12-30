package com.maxapacity.ride;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Base64;
import java.util.zip.CRC32;

/**
 * Pure-Java RideBand v1 wire protocol, tangent-plane geo projection, and map
 * refresh heuristics for the Xiaomi Smart Band 11 (212x520 AMOLED pill).
 *
 * Wire format matches {@code band/src/common/protocol.js} byte-for-byte.
 */
final class BandProtocol {

    static final int PROTOCOL_VERSION = 1;
    static final int BAND_W = 212;
    static final int BAND_H = 520;
    static final int MAX_CHUNK_BYTES = 2400;

    private static final double METERS_PER_DEG_LAT = 111320.0;
    private static final float REFRESH_MIN_X = 44f;
    private static final float REFRESH_MAX_X = 168f;
    private static final float REFRESH_MIN_Y = 120f;
    private static final float REFRESH_MAX_Y = 410f;
    private static final long HEADING_REFRESH_MIN_INTERVAL_MS = 2500L;
    private static final double HEADING_REFRESH_DELTA_DEG = 22.0;

    private BandProtocol() {
    }

    static final class Anchor {
        final double lat;
        final double lon;
        final double mpp;
        final double bearing;
        final int rx;
        final int ry;
        final int zoom;
        final boolean headingUp;

        Anchor(double lat, double lon, double mpp, double bearing,
               int rx, int ry, int zoom, boolean headingUp) {
            this.lat = lat;
            this.lon = lon;
            this.mpp = mpp;
            this.bearing = bearing;
            this.rx = rx;
            this.ry = ry;
            this.zoom = zoom;
            this.headingUp = headingUp;
        }
    }

    static final class Projection {
        final float px;
        final float py;
        final float arrowDeg;
        final boolean inBounds;

        Projection(float px, float py, float arrowDeg, boolean inBounds) {
            this.px = px;
            this.py = py;
            this.arrowDeg = arrowDeg;
            this.inBounds = inBounds;
        }
    }

    static final class BikeTelemetry {
        final int soc;
        final float volts;
        final float powerW;
        final int tempC;
        final boolean linked;

        BikeTelemetry(int soc, float volts, float powerW, int tempC, boolean linked) {
            this.soc = soc;
            this.volts = volts;
            this.powerW = powerW;
            this.tempC = tempC;
            this.linked = linked;
        }
    }

    /** Unsigned 32-bit IEEE 802.3 CRC32. */
    static long crc32(byte[] data) {
        CRC32 crc = new CRC32();
        if (data != null && data.length > 0) {
            crc.update(data);
        }
        return crc.getValue() & 0xFFFFFFFFL;
    }

    /**
     * Exact tangent-plane geo-to-pixel projection matching the Band 11 app:
     * {@code dy_north = (lat - lat0) * 111320},
     * {@code dx_east = (lon - lon0) * 111320 * cos(lat0)},
     * rotated by {@code anchor.bearing} clockwise from North with screen Y down.
     */
    static Projection project(Anchor anchor, double lat, double lon, double headingDeg) {
        if (anchor == null || !(anchor.mpp > 0.0) || !Double.isFinite(anchor.mpp)) {
            return new Projection(BAND_W * 0.5f, BAND_H * 0.5f, 0f, false);
        }

        double lat0 = anchor.lat;
        double lon0 = anchor.lon;
        double mpp = anchor.mpp;
        double bearing = Double.isFinite(anchor.bearing) ? anchor.bearing : 0.0;

        double dyNorth = (lat - lat0) * METERS_PER_DEG_LAT;
        double dxEast = (lon - lon0) * METERS_PER_DEG_LAT * Math.cos(Math.toRadians(lat0));

        double theta = Math.toRadians(bearing);
        double cosT = Math.cos(theta);
        double sinT = Math.sin(theta);

        double xMap = dxEast * cosT - dyNorth * sinT;
        double yMap = -(dxEast * sinT + dyNorth * cosT);

        float px = (float) (BAND_W * 0.5 + xMap / mpp);
        float py = (float) (BAND_H * 0.5 + yMap / mpp);

        double hdg = Double.isFinite(headingDeg) ? headingDeg : 0.0;
        float arrowDeg = (float) ((((hdg - bearing) % 360.0) + 360.0) % 360.0);
        boolean inBounds = px >= 0f && px <= BAND_W && py >= 0f && py <= BAND_H;

        return new Projection(px, py, arrowDeg, inBounds);
    }

    /**
     * Returns true when a fresh 212x520 map snapshot should be rendered and pushed
     * to the Band 11.
     */
    static boolean needsMapRefresh(Anchor lastAnchor, double lat, double lon,
                                   double headingDeg, int zoom, boolean headingUp,
                                   long lastFrameMs, long nowMs) {
        if (lastAnchor == null) {
            return true;
        }
        if (lastAnchor.zoom != zoom || lastAnchor.headingUp != headingUp) {
            return true;
        }

        Projection p = project(lastAnchor, lat, lon, headingDeg);
        if (p.px < REFRESH_MIN_X || p.px > REFRESH_MAX_X
                || p.py < REFRESH_MIN_Y || p.py > REFRESH_MAX_Y) {
            return true;
        }

        if (headingUp && (nowMs - lastFrameMs) >= HEADING_REFRESH_MIN_INTERVAL_MS) {
            double delta = shortestAngleDelta(headingDeg, lastAnchor.bearing);
            if (Math.abs(delta) > HEADING_REFRESH_DELTA_DEG) {
                return true;
            }
        }
        return false;
    }

    static double shortestAngleDelta(double aDeg, double bDeg) {
        double d = ((aDeg - bDeg) % 360.0 + 540.0) % 360.0 - 180.0;
        return d;
    }

    static String makeHello(int seq) {
        JSONObject p = new JSONObject();
        try {
            p.put("app", "MaxRidr");
            p.put("ver", PROTOCOL_VERSION);
            p.put("w", BAND_W);
            p.put("h", BAND_H);
        } catch (JSONException ignored) {
        }
        return envelope("HELLO", seq, p);
    }

    static String makePos(int seq, double lat, double lon, float headingDeg,
                          float speedDisplay, String speedUnit, float accuracyM,
                          String road, BikeTelemetry bike) {
        JSONObject p = new JSONObject();
        try {
            double hdgNorm = Double.isFinite(headingDeg)
                    ? (((headingDeg % 360.0) + 360.0) % 360.0)
                    : 0.0;
            p.put("lat", finite(lat));
            p.put("lon", finite(lon));
            p.put("hdg", round1(hdgNorm));
            p.put("spd", round1(Math.max(0.0, finite(speedDisplay))));
            p.put("unit", (speedUnit != null && !speedUnit.isEmpty()) ? speedUnit : "mph");
            p.put("acc", round1(Math.max(0.0, finite(accuracyM))));
            p.put("road", road != null ? road : "");
            p.put("mode", "free");
            p.put("turn", JSONObject.NULL);
            if (bike != null) {
                p.put("soc", bike.soc);
                p.put("volts", round1(finite(bike.volts)));
                p.put("kw", round3(finite(bike.powerW) / 1000.0));
                p.put("tempC", bike.tempC);
                p.put("bikeLinked", bike.linked);
            } else {
                p.put("soc", 0);
                p.put("volts", 0.0);
                p.put("kw", 0.0);
                p.put("tempC", 0);
                p.put("bikeLinked", false);
            }
        } catch (JSONException ignored) {
        }
        return envelope("POS", seq, p);
    }

    static String makeMapBegin(int seq, int fid, int totalBytes, int chunks, Anchor anchor) {
        JSONObject p = new JSONObject();
        try {
            p.put("fid", fid);
            p.put("fmt", "png");
            p.put("bytes", totalBytes);
            p.put("chunks", chunks);
            p.put("w", BAND_W);
            p.put("h", BAND_H);
            if (anchor != null) {
                JSONObject a = new JSONObject();
                a.put("lat", finite(anchor.lat));
                a.put("lon", finite(anchor.lon));
                a.put("mpp", finite(anchor.mpp));
                a.put("bearing", finite(anchor.bearing));
                a.put("rx", anchor.rx);
                a.put("ry", anchor.ry);
                a.put("zoom", anchor.zoom);
                a.put("hu", anchor.headingUp);
                p.put("anchor", a);
            }
        } catch (JSONException ignored) {
        }
        return envelope("MAP_BEGIN", seq, p);
    }

    static String makeMapChunk(int seq, int fid, int index, int totalChunks, byte[] slice) {
        JSONObject p = new JSONObject();
        try {
            String b64 = (slice != null && slice.length > 0)
                    ? Base64.getEncoder().encodeToString(slice)
                    : "";
            p.put("fid", fid);
            p.put("i", index);
            p.put("n", totalChunks);
            p.put("d", b64);
        } catch (JSONException ignored) {
        }
        return envelope("MAP_CHUNK", seq, p);
    }

    static String makeMapEnd(int seq, int fid, long crc32) {
        JSONObject p = new JSONObject();
        try {
            p.put("fid", fid);
            p.put("crc", crc32 & 0xFFFFFFFFL);
        } catch (JSONException ignored) {
        }
        return envelope("MAP_END", seq, p);
    }

    static String makePing(int seq, int nonce) {
        return makePing(seq, (long) nonce);
    }

    static String makePing(int seq, long nonce) {
        JSONObject p = new JSONObject();
        try {
            p.put("nonce", nonce);
        } catch (JSONException ignored) {
        }
        return envelope("PING", seq, p);
    }

    static String makePong(int seq, int nonce) {
        return makePong(seq, (long) nonce);
    }

    static String makePong(int seq, long nonce) {
        JSONObject p = new JSONObject();
        try {
            p.put("nonce", nonce);
        } catch (JSONException ignored) {
        }
        return envelope("PONG", seq, p);
    }

    /**
     * Parses a RideBand v1 JSON envelope; returns {@code null} on invalid JSON
     * or incompatible envelope structure.
     */
    static JSONObject parseEnvelope(String json) {
        if (json == null || json.isEmpty()) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(json);
            if (obj.optInt("v", -1) != PROTOCOL_VERSION) {
                return null;
            }
            String type = obj.optString("t", "");
            if (type.isEmpty()) {
                return null;
            }
            if (obj.optJSONObject("p") == null) {
                return null;
            }
            return obj;
        } catch (JSONException e) {
            return null;
        }
    }

    private static String envelope(String type, int seq, JSONObject payload) {
        JSONObject env = new JSONObject();
        try {
            env.put("v", PROTOCOL_VERSION);
            env.put("t", type);
            env.put("seq", seq);
            env.put("ts", System.currentTimeMillis());
            env.put("p", payload);
        } catch (JSONException ignored) {
        }
        return env.toString();
    }

    private static double finite(double v) {
        return Double.isFinite(v) ? v : 0.0;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
