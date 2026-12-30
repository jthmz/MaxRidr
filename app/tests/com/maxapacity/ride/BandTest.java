package com.maxapacity.ride;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Unit tests for Xiaomi Smart Band 11 SPP v2 crypto/framing/log parsing,
 * RideBand v1 protocol/projection/refresh logic, and 32-color indexed PNG
 * encoding.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class BandTest {

    private static final double METERS_PER_DEG_LAT = 111320.0;

    private static byte[] hex(String s) {
        s = s.replaceAll("\\s", "");
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    private static double[] offsetMeters(BandProtocol.Anchor a, double northM, double eastM) {
        double lat = a.lat + northM / METERS_PER_DEG_LAT;
        double lon = a.lon + eastM / (METERS_PER_DEG_LAT * Math.cos(Math.toRadians(a.lat)));
        return new double[] {lat, lon};
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    // ---- CRC-16/ARC & IEEE CRC32 -------------------------------------------

    @Test
    public void crc16ArcMatchesStandardCheckVectors() {
        assertEquals(0xBB3D, XiaomiBandSpp.crc16Arc("123456789".getBytes(StandardCharsets.UTF_8)));
        assertEquals(0x0000, XiaomiBandSpp.crc16Arc(new byte[0]));
        assertEquals(0x0000, XiaomiBandSpp.crc16Arc(null));

        // Verify L1 frame encodes A5 A5 magic, little-endian length, and little-endian CRC16/ARC.
        byte[] payload = "123456789".getBytes(StandardCharsets.UTF_8);
        byte[] frame = XiaomiBandSpp.buildL1Frame(0x10, 7, payload);
        assertEquals(8 + payload.length, frame.length);
        assertEquals((byte) 0xA5, frame[0]);
        assertEquals((byte) 0xA5, frame[1]);
        assertEquals(0x10, frame[2] & 0xFF);
        assertEquals(7, frame[3] & 0xFF);
        assertEquals(payload.length, (frame[4] & 0xFF) | ((frame[5] & 0xFF) << 8));
        assertEquals(0xBB3D, (frame[6] & 0xFF) | ((frame[7] & 0xFF) << 8));
    }

    @Test
    public void crc32MatchesIeeeCheckVector() {
        assertEquals(0xCBF43926L, BandProtocol.crc32("123456789".getBytes(StandardCharsets.UTF_8)));
        assertEquals(0L, BandProtocol.crc32(new byte[0]));
    }

    // ---- HKDF-SHA256, AES-CCM, AES-CTR -------------------------------------

    @Test
    public void hkdfSha256DerivesDeterministic64ByteKeyMaterial() throws Exception {
        // RFC 5869 Appendix A.1 Test Case 1 exact check
        byte[] rfcIkm = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b");
        byte[] rfcSalt = hex("000102030405060708090a0b0c");
        byte[] rfcInfo = hex("f0f1f2f3f4f5f6f7f8f9");
        byte[] rfcExpected = hex(
                "3cb25f25faacd57a90434f64d0362f2a"
                        + "2d2d0a90cf1a5a4c5db02d56ecc4c5bf"
                        + "34007208d5b887185865");
        assertArrayEquals(rfcExpected, XiaomiBandSpp.hkdfSha256(rfcSalt, rfcIkm, rfcInfo, 42));

        // Deterministic 64-byte derivation matching Band 11 "miwear-auth" session schedule
        byte[] salt = hex("00112233445566778899aabbccddeeff0123456789abcdef0123456789abcdef");
        byte[] ikm = hex("deadbeef00112233445566778899aabb");
        byte[] info = "miwear-auth".getBytes(StandardCharsets.UTF_8);

        byte[] derived1 = XiaomiBandSpp.hkdfSha256(salt, ikm, info, 64);
        byte[] derived2 = XiaomiBandSpp.hkdfSha256(salt, ikm, info, 64);
        assertEquals(64, derived1.length);
        assertArrayEquals(derived1, derived2);

        byte[] otherSalt = salt.clone();
        otherSalt[0] ^= 0x01;
        assertFalse(Arrays.equals(derived1, XiaomiBandSpp.hkdfSha256(otherSalt, ikm, info, 64)));
    }

    @Test
    public void aesCcmEncryptProducesDeterministicCiphertextPlus4ByteTag() throws Exception {
        byte[] key = hex("00112233445566778899aabbccddeeff");
        byte[] nonce = hex("102030405060708090a0b0c0"); // 12-byte Band 11 CompanionDevice nonce
        byte[] plaintext = "MAXAPACITY-Band11-Companion".getBytes(StandardCharsets.UTF_8);
        byte[] aad = new byte[0];

        byte[] out1 = XiaomiBandSpp.aesCcmEncrypt(key, nonce, plaintext, aad, 4);
        byte[] out2 = XiaomiBandSpp.aesCcmEncrypt(key, nonce, plaintext, aad, 4);

        assertEquals(plaintext.length + 4, out1.length);
        assertArrayEquals(out1, out2);
        assertFalse(Arrays.equals(plaintext, Arrays.copyOf(out1, plaintext.length)));

        // Nonce change or AAD change must alter output
        byte[] diffNonce = nonce.clone();
        diffNonce[nonce.length - 1] ^= 0x01;
        assertFalse(Arrays.equals(out1, XiaomiBandSpp.aesCcmEncrypt(key, diffNonce, plaintext, aad, 4)));

        byte[] withAad = XiaomiBandSpp.aesCcmEncrypt(
                key, nonce, plaintext, "aad".getBytes(StandardCharsets.UTF_8), 4);
        assertEquals(plaintext.length + 4, withAad.length);
        assertFalse(Arrays.equals(out1, withAad));
    }

    @Test
    public void aesCtrCryptRoundTripsWithIvEqualToKey() throws Exception {
        byte[] key = hex("a1b2c3d4e5f60718293a4b5c6d7e8f90");
        byte[] shortMsg = "Hello Band 11".getBytes(StandardCharsets.UTF_8);
        byte[] multiBlock = ("{\"v\":1,\"t\":\"POS\",\"seq\":42,\"p\":{"
                + "\"lat\":37.7749,\"lon\":-122.4194,\"spd\":28.5,\"unit\":\"mph\"}}")
                .getBytes(StandardCharsets.UTF_8);

        for (byte[] plain : new byte[][] {shortMsg, multiBlock}) {
            byte[] cipher = XiaomiBandSpp.aesCtrCrypt(key, plain);
            assertEquals(plain.length, cipher.length);
            assertFalse(Arrays.equals(plain, cipher));
            byte[] decrypted = XiaomiBandSpp.aesCtrCrypt(key, cipher);
            assertArrayEquals(plain, decrypted);
        }
    }

    // ---- Geo-Projection & Map Refresh Heuristics ---------------------------

    @Test
    public void projectHandlesNorthUpAndHeadingUpOrientations() {
        BandProtocol.Anchor northUp = new BandProtocol.Anchor(
                37.7749, -122.4194, 2.0, 0.0, 106, 260, 16, false);

        // Anchor center maps to screen center (106, 260)
        BandProtocol.Projection center = BandProtocol.project(northUp, northUp.lat, northUp.lon, 45.0);
        assertEquals(106f, center.px, 0.01f);
        assertEquals(260f, center.py, 0.01f);
        assertEquals(45f, center.arrowDeg, 0.01f);
        assertTrue(center.inBounds);

        // North-Up (0°): 40m North, 20m East at 2 mpp -> dx = +10px, dy = -20px
        double[] ptNorthEast = offsetMeters(northUp, 40.0, 20.0);
        BandProtocol.Projection p0 = BandProtocol.project(northUp, ptNorthEast[0], ptNorthEast[1], 270.0);
        assertEquals(116f, p0.px, 0.05f);
        assertEquals(240f, p0.py, 0.05f);
        assertEquals(270f, p0.arrowDeg, 0.05f);
        assertTrue(p0.inBounds);

        // Heading-Up 90° (East is up, North is left)
        BandProtocol.Anchor hdg90 = new BandProtocol.Anchor(
                37.7749, -122.4194, 2.0, 90.0, 106, 260, 16, true);
        double[] ptEast = offsetMeters(hdg90, 0.0, 60.0);
        BandProtocol.Projection p90East = BandProtocol.project(hdg90, ptEast[0], ptEast[1], 90.0);
        assertEquals(106f, p90East.px, 0.05f);
        assertEquals(230f, p90East.py, 0.05f);
        assertEquals(0f, p90East.arrowDeg, 0.05f);

        double[] ptNorth = offsetMeters(hdg90, 40.0, 0.0);
        BandProtocol.Projection p90North = BandProtocol.project(hdg90, ptNorth[0], ptNorth[1], 45.0);
        assertEquals(86f, p90North.px, 0.05f);
        assertEquals(260f, p90North.py, 0.05f);
        assertEquals(315f, p90North.arrowDeg, 0.05f);

        // Heading-Up 180° (South is up, East is left)
        BandProtocol.Anchor hdg180 = new BandProtocol.Anchor(
                37.7749, -122.4194, 2.0, 180.0, 106, 260, 16, true);
        double[] ptSouthEast = offsetMeters(hdg180, -50.0, 20.0);
        BandProtocol.Projection p180 = BandProtocol.project(hdg180, ptSouthEast[0], ptSouthEast[1], 200.0);
        assertEquals(96f, p180.px, 0.05f);
        assertEquals(235f, p180.py, 0.05f);
        assertEquals(20f, p180.arrowDeg, 0.05f);
    }

    @Test
    public void needsMapRefreshTriggersOnSafeBoxEdgeAndHeadingDelta() {
        BandProtocol.Anchor anchor = new BandProtocol.Anchor(
                37.7749, -122.4194, 2.0, 0.0, 106, 260, 16, true);

        assertTrue("null anchor requires initial frame",
                BandProtocol.needsMapRefresh(null, anchor.lat, anchor.lon, 0.0, 16, true, 0L, 1000L));

        // Center with tiny heading change stays cached
        assertFalse(BandProtocol.needsMapRefresh(
                anchor, anchor.lat, anchor.lon, 10.0, 16, true, 1000L, 5000L));

        // Zoom or orientation toggle triggers refresh immediately
        assertTrue(BandProtocol.needsMapRefresh(
                anchor, anchor.lat, anchor.lon, 0.0, 17, true, 1000L, 1200L));
        assertTrue(BandProtocol.needsMapRefresh(
                anchor, anchor.lat, anchor.lon, 0.0, 16, false, 1000L, 1200L));

        // Safe-box edges: x in [44, 168], y in [120, 410]
        double[] nearRight = offsetMeters(anchor, 0.0, 120.0); // px = 166 (inside)
        assertFalse(BandProtocol.needsMapRefresh(
                anchor, nearRight[0], nearRight[1], 0.0, 16, true, 1000L, 5000L));

        double[] pastRight = offsetMeters(anchor, 0.0, 130.0); // px = 171 (> 168)
        assertTrue(BandProtocol.needsMapRefresh(
                anchor, pastRight[0], pastRight[1], 0.0, 16, true, 1000L, 5000L));

        double[] pastLeft = offsetMeters(anchor, 0.0, -130.0); // px = 41 (< 44)
        assertTrue(BandProtocol.needsMapRefresh(
                anchor, pastLeft[0], pastLeft[1], 0.0, 16, true, 1000L, 5000L));

        double[] pastTop = offsetMeters(anchor, 290.0, 0.0); // py = 115 (< 120)
        assertTrue(BandProtocol.needsMapRefresh(
                anchor, pastTop[0], pastTop[1], 0.0, 16, true, 1000L, 5000L));

        double[] pastBottom = offsetMeters(anchor, -310.0, 0.0); // py = 415 (> 410)
        assertTrue(BandProtocol.needsMapRefresh(
                anchor, pastBottom[0], pastBottom[1], 0.0, 16, true, 1000L, 5000L));

        // 22° heading delta trigger (with 2500ms min interval)
        assertFalse("21° delta does not trigger", BandProtocol.needsMapRefresh(
                anchor, anchor.lat, anchor.lon, 21.0, 16, true, 1000L, 5000L));
        assertFalse("25° delta rate-limited under 2500ms", BandProtocol.needsMapRefresh(
                anchor, anchor.lat, anchor.lon, 25.0, 16, true, 1000L, 2500L));
        assertTrue("25° delta triggers after 2500ms", BandProtocol.needsMapRefresh(
                anchor, anchor.lat, anchor.lon, 25.0, 16, true, 1000L, 3600L));
        assertTrue("wrap-around heading delta (335° vs 0° = -25°) triggers",
                BandProtocol.needsMapRefresh(
                        anchor, anchor.lat, anchor.lon, 335.0, 16, true, 1000L, 4000L));

        // North-Up does not refresh on heading rotation alone
        BandProtocol.Anchor northAnchor = new BandProtocol.Anchor(
                37.7749, -122.4194, 2.0, 0.0, 106, 260, 16, false);
        assertFalse(BandProtocol.needsMapRefresh(
                northAnchor, northAnchor.lat, northAnchor.lon, 135.0, 16, false, 1000L, 10000L));
    }

    // ---- POS Packet & Bike Telemetry ---------------------------------------

    @Test
    public void makePosIncludesBikeTelemetryAndSpeedUnit() throws Exception {
        BandProtocol.BikeTelemetry bike =
                new BandProtocol.BikeTelemetry(84, 78.4f, 2450f, 38, true);
        String json = BandProtocol.makePos(
                9, 37.7749, -122.4194, 182.3f, 29.4f, "mph", 4.2f, "Market St", bike);

        JSONObject env = BandProtocol.parseEnvelope(json);
        assertNotNull(env);
        assertEquals(BandProtocol.PROTOCOL_VERSION, env.getInt("v"));
        assertEquals("POS", env.getString("t"));
        assertEquals(9, env.getInt("seq"));

        JSONObject p = env.getJSONObject("p");
        assertEquals(84, p.getInt("soc"));
        assertEquals(78.4, p.getDouble("volts"), 0.05);
        assertEquals(2.45, p.getDouble("kw"), 0.005);
        assertEquals("mph", p.getString("unit"));
        assertTrue(p.getBoolean("bikeLinked"));

        // Unlinked metric case
        String metricJson = BandProtocol.makePos(
                10, 37.7749, -122.4194, 0f, 45.0f, "km/h", 5.0f, "Free Ride", null);
        JSONObject p2 = BandProtocol.parseEnvelope(metricJson).getJSONObject("p");
        assertEquals("km/h", p2.getString("unit"));
        assertFalse(p2.getBoolean("bikeLinked"));
    }

    // ---- 32-Color Indexed PNG Encoder --------------------------------------

    @Test
    public void pngEncoderProducesValidIndexedPngStructure() {
        int w = 64;
        int h = 64;
        int[] pixels = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (y < 8) {
                    pixels[y * w + x] = 0xFFFFEA19; // Voltage Yellow accent
                } else if (x < 8) {
                    pixels[y * w + x] = 0xFF1FE0FA; // Tron Cyan accent
                } else {
                    int r = (x * 4) & 0xFF;
                    int g = (y * 4) & 0xFF;
                    int b = ((x + y) * 2) & 0xFF;
                    pixels[y * w + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
        }

        byte[] png = BandPngEncoder.encodeArgb(pixels, w, h);
        assertTrue("non-empty PNG", png.length > 64);

        // 8-byte PNG signature
        byte[] expectedSig = {
                (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        };
        assertArrayEquals(expectedSig, Arrays.copyOf(png, 8));

        // Walk every chunk: verify length, CRC32, IHDR(colorType=3), PLTE, IDAT, IEND
        int pos = 8;
        boolean sawIhdr = false;
        boolean sawPlte = false;
        boolean sawIdat = false;
        boolean sawIend = false;

        while (pos + 12 <= png.length) {
            int len = readIntBE(png, pos);
            assertTrue("non-negative chunk length", len >= 0);
            assertTrue("chunk fits in buffer", pos + 12 + len <= png.length);

            String type = new String(png, pos + 4, 4, StandardCharsets.US_ASCII);
            int dataOff = pos + 8;
            int storedCrc = readIntBE(png, dataOff + len);

            CRC32 crc = new CRC32();
            crc.update(png, pos + 4, 4 + len);
            assertEquals("CRC32 for " + type, (int) crc.getValue(), storedCrc);

            if ("IHDR".equals(type)) {
                assertFalse("IHDR must be first chunk", sawPlte || sawIdat || sawIend);
                assertEquals(13, len);
                assertEquals(w, readIntBE(png, dataOff));
                assertEquals(h, readIntBE(png, dataOff + 4));
                assertEquals(8, png[dataOff + 8] & 0xFF); // bit depth
                assertEquals(3, png[dataOff + 9] & 0xFF); // colorType = 3 (indexed)
                sawIhdr = true;
            } else if ("PLTE".equals(type)) {
                assertTrue("PLTE length > 0 and multiple of 3", len > 0 && (len % 3) == 0);
                assertTrue("palette <= 32 colors", len <= 32 * 3);
                sawPlte = true;
            } else if ("IDAT".equals(type)) {
                assertTrue("IDAT has compressed payload", len > 0);
                sawIdat = true;
            } else if ("IEND".equals(type)) {
                assertEquals(0, len);
                sawIend = true;
            }

            pos += 12 + len;
        }

        assertEquals("consumed exact PNG byte length", png.length, pos);
        assertTrue("IHDR present", sawIhdr);
        assertTrue("PLTE present", sawPlte);
        assertTrue("IDAT present", sawIdat);
        assertTrue("IEND present", sawIend);
    }

    // ---- Mi Fitness Log Parsing --------------------------------------------

    @Test
    public void parseMiFitnessLogExtractsEncryptKeyOverNeighboringKeys() throws Exception {
        // Mirrors real Xiaomi Band 11 XiaomiFit.main.log JSON where beaconKey, irqKey,
        // token, and encryptKey sit side-by-side.
        String sampleLog = "2026-12-28 14:22:09.112 I/MiWear: DeviceDetail={"
                + "\"deviceName\":\"Xiaomi Smart Band 11\","
                + "\"mac\":\"D4:1B:81:6E:B5:10\","
                + "\"beaconKey\":\"11111111111111111111111111111111\","
                + "\"irqKey\":\"22222222222222222222222222222222\","
                + "\"token\":\"33333333333333333333333333333333\","
                + "\"encryptKey\":\"A1B2C3D4E5F60718293A4B5C6D7E8F90\""
                + "}";

        XiaomiBandSpp.Credentials creds = XiaomiBandSpp.parseMiFitnessLog(sampleLog);
        assertNotNull(creds);
        assertEquals("a1b2c3d4e5f60718293a4b5c6d7e8f90", creds.encryptKeyHex);
        assertEquals("D4:1B:81:6E:B5:10", creds.mac);
        assertEquals("Xiaomi Smart Band 11", creds.name);

        // Must never falsely match beaconKey / irqKey / token when encryptKey is absent
        String decoysOnly = "{\"beaconKey\":\"11111111111111111111111111111111\","
                + "\"irqKey\":\"22222222222222222222222222222222\","
                + "\"token\":\"33333333333333333333333333333333\","
                + "\"mac\":\"D4:1B:81:6E:B5:10\"}";
        assertNull(XiaomiBandSpp.parseMiFitnessLog(decoysOnly));

        // ZIP archive export (e.g. XiaomiFit.device.log.zip)
        ByteArrayOutputStream zipBuf = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zipBuf)) {
            zos.putNextEntry(new ZipEntry("XiaomiFit.main.log"));
            zos.write(sampleLog.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        XiaomiBandSpp.Credentials fromZip = XiaomiBandSpp.parseMiFitnessBytes(zipBuf.toByteArray());
        assertNotNull(fromZip);
        assertEquals("a1b2c3d4e5f60718293a4b5c6d7e8f90", fromZip.encryptKeyHex);
        assertEquals("D4:1B:81:6E:B5:10", fromZip.mac);
    }

    // ---- Binary App Fingerprint & Masked MAC Tail --------------------------

    @Test
    public void binaryAppFingerprintRoundTripsWithoutUtf8Corruption() {
        // Real Band 11 raw 20-byte SHA-1 cert digest style fingerprint with non-ASCII / invalid UTF-8 bytes
        byte[] rawFp = {
                23, 125, -18, 74, (byte) 0xFF, (byte) 0xFE, (byte) 0x80, 0x00,
                (byte) 0xC3, 0x28, (byte) 0xA0, (byte) 0xA1, 0x19, -55, -1, 0x7F,
                0x10, -128, 0x5A, (byte) 0xE2
        };
        assertEquals(20, rawFp.length);

        // 1. encodeBasicInfo preserves raw binary bytes verbatim in field 2
        byte[] basicInfo = XiaomiBandSpp.encodeBasicInfo(XiaomiBandSpp.BAND_APP_PACKAGE, rawFp);
        List<XiaomiBandSpp.ProtoField> basicFields = XiaomiBandSpp.parseProtoFields(basicInfo);
        assertEquals(2, basicFields.size());
        assertEquals(1, basicFields.get(0).fieldNumber);
        assertEquals(XiaomiBandSpp.BAND_APP_PACKAGE, basicFields.get(0).asString());
        assertEquals(2, basicFields.get(1).fieldNumber);
        assertArrayEquals(rawFp, basicFields.get(1).bytesValue);

        // Null fingerprint writes empty length-delimited field 2 cleanly
        byte[] emptyFpBasic = XiaomiBandSpp.encodeBasicInfo(XiaomiBandSpp.BAND_APP_PACKAGE, null);
        List<XiaomiBandSpp.ProtoField> emptyFields = XiaomiBandSpp.parseProtoFields(emptyFpBasic);
        assertEquals(2, emptyFields.size());
        assertEquals(0, emptyFields.get(1).bytesValue.length);

        // 2. encodeTpaMessage wraps nested BasicInfo (field 1) + content (field 2)
        byte[] msgPayload = "{\"v\":1,\"t\":\"HELLO\"}".getBytes(StandardCharsets.UTF_8);
        byte[] tpaMsg = XiaomiBandSpp.encodeTpaMessage(
                XiaomiBandSpp.BAND_APP_PACKAGE, rawFp, msgPayload);
        List<XiaomiBandSpp.ProtoField> msgFields = XiaomiBandSpp.parseProtoFields(tpaMsg);
        assertEquals(2, msgFields.size());
        assertEquals(1, msgFields.get(0).fieldNumber);
        List<XiaomiBandSpp.ProtoField> nestedBasic = XiaomiBandSpp.parseProtoFields(msgFields.get(0).bytesValue);
        assertEquals(XiaomiBandSpp.BAND_APP_PACKAGE, nestedBasic.get(0).asString());
        assertArrayEquals(rawFp, nestedBasic.get(1).bytesValue);
        assertEquals(2, msgFields.get(1).fieldNumber);
        assertArrayEquals(msgPayload, msgFields.get(1).bytesValue);

        // Wrap in ThirdpartyApp.9 (tag 0x4A) and verify extractAppMessageJson round-trips
        ByteArrayOutputStream tpa9 = new ByteArrayOutputStream();
        tpa9.write(0x4A);
        tpa9.write(tpaMsg.length);
        tpa9.write(tpaMsg, 0, tpaMsg.length);
        assertEquals("{\"v\":1,\"t\":\"HELLO\"}",
                XiaomiBandSpp.extractAppMessageJson(tpa9.toByteArray()));

        // 3. findFingerprintInProtoTree extracts raw 20-byte binary fingerprint from nested 20/0 list
        byte[] otherApp = XiaomiBandSpp.encodeBasicInfo("com.xiaomi.weather",
                new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16});
        ByteArrayOutputStream listBuf = new ByteArrayOutputStream();
        // Repeated field 1 (tag 0x0A) entries inside BasicInfoList
        listBuf.write(0x0A);
        listBuf.write(otherApp.length);
        listBuf.write(otherApp, 0, otherApp.length);
        listBuf.write(0x0A);
        listBuf.write(basicInfo.length);
        listBuf.write(basicInfo, 0, basicInfo.length);
        byte[] basicInfoList = listBuf.toByteArray();

        // Wrap in outer ThirdpartyApp container (field 2, tag 0x12)
        ByteArrayOutputStream tpaPayload = new ByteArrayOutputStream();
        tpaPayload.write(0x12);
        tpaPayload.write(basicInfoList.length);
        tpaPayload.write(basicInfoList, 0, basicInfoList.length);

        byte[] extracted = XiaomiBandSpp.findFingerprintInProtoTree(
                tpaPayload.toByteArray(), XiaomiBandSpp.BAND_APP_PACKAGE, 0);
        assertNotNull("Expected raw binary fingerprint to be extracted", extracted);
        assertArrayEquals(rawFp, extracted);

        // 4. Fallback to field 3 when field 2 is not 16-32 bytes
        ByteArrayOutputStream f3Entry = new ByteArrayOutputStream();
        byte[] pkgBytes = XiaomiBandSpp.BAND_APP_PACKAGE.getBytes(StandardCharsets.UTF_8);
        f3Entry.write(0x0A);
        f3Entry.write(pkgBytes.length);
        f3Entry.write(pkgBytes, 0, pkgBytes.length);
        f3Entry.write(0x12); // field 2: short 3-byte metadata (not 16-32 bytes)
        f3Entry.write(3);
        f3Entry.write(new byte[]{0x01, 0x02, 0x03}, 0, 3);
        f3Entry.write(0x1A); // field 3: 20-byte raw binary fingerprint
        f3Entry.write(rawFp.length);
        f3Entry.write(rawFp, 0, rawFp.length);

        byte[] extractedF3 = XiaomiBandSpp.findFingerprintInProtoTree(
                f3Entry.toByteArray(), XiaomiBandSpp.BAND_APP_PACKAGE, 0);
        assertNotNull("Expected field 3 fallback binary fingerprint", extractedF3);
        assertArrayEquals(rawFp, extractedF3);
    }

    @Test
    public void extractMacTailStripsMaskedPrefixOctets() {
        assertEquals("B5:10", XiaomiBandSpp.extractMacTail("XX:XX:XX:XX:B5:10"));
        assertEquals("B5:10", XiaomiBandSpp.extractMacTail("xx:xx:xx:xx:b5:10"));
        assertEquals("B5:10", XiaomiBandSpp.extractMacTail("**:**:**:**:B5:10"));
        assertEquals("81:6E:B5:10", XiaomiBandSpp.extractMacTail("XX:XX:81:6E:B5:10"));
        assertEquals("D4:1B:81:6E:B5:10", XiaomiBandSpp.extractMacTail("D4:1B:81:6E:B5:10"));
        assertTrue("D4:1B:81:6E:B5:10".endsWith(
                XiaomiBandSpp.extractMacTail("XX:XX:XX:XX:B5:10")));
    }

    @Test
    public void exactWireProtocolForSppV1ThirdpartyAppAndMass() {
        // 1. SPP v1 probe reply: BA DC FE 00 80 06 00 00 00 00 02 00 61 EF -> version 2
        byte[] v1Frame = {
                (byte) 0xBA, (byte) 0xDC, (byte) 0xFE,
                0x00, (byte) 0x80, 0x06, 0x00,
                0x00, 0x00, 0x00,
                0x02, 0x00, 0x61,
                (byte) 0xEF
        };
        assertEquals(2, XiaomiBandSpp.parseSppV1FrameVersion(v1Frame));

        // 2. 20/1 AppInstaller.Request wrapped in ThirdpartyApp.2 with package_name, version_code, package_size
        byte[] installTpa = XiaomiBandSpp.encodeTpaInstallRequest("com.maxapacity.ride", 114514, 56049);
        List<XiaomiBandSpp.ProtoField> installOuter = XiaomiBandSpp.parseProtoFields(installTpa);
        assertEquals(1, installOuter.size());
        assertEquals(2, installOuter.get(0).fieldNumber);
        List<XiaomiBandSpp.ProtoField> installReq = XiaomiBandSpp.parseProtoFields(installOuter.get(0).bytesValue);
        assertEquals("com.maxapacity.ride", installReq.get(0).asString());
        assertEquals(114514L, installReq.get(1).varintValue);
        assertEquals(56049L, installReq.get(2).varintValue);

        // 3. 20/4 LaunchInfo wrapped in ThirdpartyApp.6 { 1: BasicInfo, 2: uri }
        byte[] fp = new byte[]{1, 2, 3, 4};
        byte[] launchTpa = XiaomiBandSpp.encodeTpaLaunchApp("com.maxapacity.ride", fp, "com.maxapacity.ride");
        List<XiaomiBandSpp.ProtoField> launchOuter = XiaomiBandSpp.parseProtoFields(launchTpa);
        assertEquals(6, launchOuter.get(0).fieldNumber);
        List<XiaomiBandSpp.ProtoField> launchInfo = XiaomiBandSpp.parseProtoFields(launchOuter.get(0).bytesValue);
        assertEquals(1, launchInfo.get(0).fieldNumber);
        assertEquals("com.maxapacity.ride", launchInfo.get(1).asString());

        // 4. 20/7 PhoneAppStatus wrapped in ThirdpartyApp.8 { 1: BasicInfo, 2: status=1 }
        byte[] statusTpa = XiaomiBandSpp.encodeTpaPhoneAppStatus("com.maxapacity.ride", fp, 1);
        List<XiaomiBandSpp.ProtoField> statusOuter = XiaomiBandSpp.parseProtoFields(statusTpa);
        assertEquals(8, statusOuter.get(0).fieldNumber);
        List<XiaomiBandSpp.ProtoField> statusInner = XiaomiBandSpp.parseProtoFields(statusOuter.get(0).bytesValue);
        assertEquals(1, statusInner.get(0).fieldNumber);
        assertEquals(2, statusInner.get(1).fieldNumber);
        assertEquals(1L, statusInner.get(1).varintValue);

        // 5. MASS blob layout: [0x00][0x40][md5(16)][remLenLE32][slice][crc32(header+slice)LE32]
        byte[] rpk = "fake-rpk-payload-bytes-for-mass-crc32-check".getBytes(StandardCharsets.UTF_8);
        byte[] blob = XiaomiBandSpp.buildMassBlob(rpk, 0);
        assertEquals(22 + rpk.length + 4, blob.length);
        assertEquals(0x00, blob[0] & 0xFF);
        assertEquals(0x40, blob[1] & 0xFF);
        long expectedCrc = BandProtocol.crc32(Arrays.copyOf(blob, blob.length - 4));
        long actualCrc = ((blob[blob.length - 4] & 0xFFL))
                | ((blob[blob.length - 3] & 0xFFL) << 8)
                | ((blob[blob.length - 2] & 0xFFL) << 16)
                | ((blob[blob.length - 1] & 0xFFL) << 24);
        assertEquals(expectedCrc, actualCrc);

        // 6. 20/2 AppInstaller.Result wrapped in ThirdpartyApp.4 { 1: code }
        byte[] resFail = new byte[]{0x22, 0x02, 0x08, 0x02}; // field 4 { field 1 = 2 (VERIFY_FAILED) }
        assertEquals(2, XiaomiBandSpp.extractInstallResultCode(resFail));
        byte[] resOk = new byte[]{0x22, 0x02, 0x08, 0x00}; // field 4 { field 1 = 0 (INSTALL_SUCCESS) }
        assertEquals(0, XiaomiBandSpp.extractInstallResultCode(resOk));
    }
}
