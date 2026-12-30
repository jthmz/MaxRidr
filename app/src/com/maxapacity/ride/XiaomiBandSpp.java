package com.maxapacity.ride;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.os.ParcelUuid;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java hardware-verified Xiaomi Smart Band 11 ({@code miwear.watch.q66gl})
 * Bluetooth Classic SPP v2 transport, HKDF-SHA256 / AES-128-CCM / AES-128-CTR
 * authenticator, ThirdpartyApp messaging bridge, and MASS {@code .rpk}
 * sideloader. Zero external dependencies.
 */
final class XiaomiBandSpp {

    static final String BAND_APP_PACKAGE = "com.maxapacity.ride";

    static final int STATE_DISCONNECTED = 0;
    static final int STATE_CONNECTING = 1;
    static final int STATE_AUTH = 2;
    static final int STATE_CONNECTED = 3;
    static final int STATE_ERROR = 4;

    static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    // Step 0: exact 11-byte SPP v1 probe.
    private static final byte[] SPP_V1_PROBE = {
            (byte) 0xBA, (byte) 0xDC, (byte) 0xFE, 0x00,
            (byte) 0xC0, 0x03, 0x00, 0x00, 0x00, 0x00, (byte) 0xEF
    };

    // L1StartReq (type=2, seq=0): exact 22-byte payload.
    private static final byte[] L1_START_REQ_PAYLOAD = {
            0x01, 0x01, 0x03, 0x00, 0x01, 0x00, 0x00,
            0x02, 0x02, 0x00, 0x00, (byte) 0xFC,
            0x03, 0x02, 0x00, 0x20, 0x00,
            0x04, 0x02, 0x00, 0x10, 0x27
    };

    // L1 packet types.
    private static final int L1_TYPE_DATA = 0;
    private static final int L1_TYPE_ACK = 1;
    private static final int L1_TYPE_CMD = 2;
    private static final int L1_TYPE_NAK = 3;

    // L2 channels & opcodes.
    private static final int L2_CH_PB = 1;
    private static final int L2_CH_MASS = 2;
    private static final int L2_OP_WRITE = 1;
    private static final int L2_OP_WRITE_ENC = 2;

    // WearPacket types & top-level payload field numbers.
    private static final int WP_TYPE_ACCOUNT = 1;
    private static final int WP_FIELD_ACCOUNT = 3;
    private static final int WP_TYPE_THIRDPARTY_APP = 20;
    private static final int WP_FIELD_THIRDPARTY_APP = 22;
    private static final int WP_TYPE_MASS = 22;
    private static final int WP_FIELD_MASS = 24;

    // Account command IDs.
    private static final int ACCOUNT_ID_VERIFY = 26;
    private static final int ACCOUNT_ID_CONFIRM = 27;

    // ThirdpartyApp command IDs.
    private static final int TPA_ID_GET_INSTALLED_LIST = 0;
    private static final int TPA_ID_INSTALL_APP = 1;
    private static final int TPA_ID_REPORT_INSTALL_RESULT = 2;
    private static final int TPA_ID_LAUNCH_APP = 4;
    private static final int TPA_ID_GET_STATUS = 6;
    private static final int TPA_ID_SEND_STATUS = 7;
    private static final int TPA_ID_SEND_MESSAGE = 8;
    private static final int TPA_ID_RECV_MESSAGE = 9;

    // Mass command IDs & data type.
    private static final int MASS_ID_PREPARE = 0;
    private static final int MASS_DATA_TYPE_RPK = 64;

    private static final int L1_ACK_TIMEOUT_MS = 1800;
    private static final int L1_MAX_RETRIES = 3;
    private static final int PROBE_TIMEOUT_MS = 1500;
    private static final int HANDSHAKE_TIMEOUT_MS = 8000;
    private static final int INSTALL_RESULT_TIMEOUT_MS = 45000;
    private static final int MAX_L1_PAYLOAD_LEN = 16384;
    private static final char[] HEX_CHARS = "0123456789ABCDEF".toCharArray();

    // Log parsing patterns: strictly prioritize encryptKey first!
    private static final Pattern PAT_ENCRYPT_KEY = Pattern.compile(
            "(?:\\\\?\"encryptKey\\\\?\"\\s*:\\s*\\\\?\"|encryptKey\\s*[=:]\\s*)([0-9a-fA-F]{32})(?![0-9a-fA-F])");
    private static final Pattern PAT_NAMED_MAC = Pattern.compile(
            "(?:\\\\?\"(?:bt_?mac|ble_?mac|mac|address)\\\\?\"\\s*:\\s*\\\\?\"|(?:bt_?mac|mac)\\s*[=:]\\s*)([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})");
    private static final Pattern PAT_ANY_MAC = Pattern.compile(
            "\\b([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\\b");
    private static final Pattern PAT_PARTIAL_MAC = Pattern.compile(
            "\\\\?\"(?:bt_?mac|ble_?mac|mac)\\\\?\"\\s*:\\s*\\\\?\"([^\"\\\\]{2,32})\\\\?\"");
    private static final Pattern PAT_DEVICE_NAME = Pattern.compile(
            "\\\\?\"(?:name|deviceName|device_name|model)\\\\?\"\\s*:\\s*\\\\?\"([^\"\\\\]{2,64})\\\\?\"");

    static final class Credentials {
        final String mac;
        final String encryptKeyHex;
        final String name;

        Credentials(String mac, String encryptKeyHex, String name) {
            this.mac = mac;
            this.encryptKeyHex = encryptKeyHex;
            this.name = name;
        }
    }

    interface Listener {
        void onStateChanged(int state, String message);
        void onMessage(String json);
        void onLog(String line);
        void onInstallProgress(int pct, String status);
    }

    static final class ProtoField {
        final int fieldNumber;
        final int wireType;
        final long varintValue;
        final byte[] bytesValue;

        ProtoField(int fieldNumber, int wireType, long varintValue, byte[] bytesValue) {
            this.fieldNumber = fieldNumber;
            this.wireType = wireType;
            this.varintValue = varintValue;
            this.bytesValue = bytesValue;
        }

        String asString() {
            return bytesValue != null ? new String(bytesValue, StandardCharsets.UTF_8) : "";
        }
    }

    private final Context context;
    private final Listener listener;

    // Dedicated locks: rawWriteLock NEVER waits on anything (prevents ACK deadlocks).
    private final Object rawWriteLock = new Object();
    private final Object dataSendLock = new Object();
    private final Object ackLock = new Object();
    private final Object waiterLock = new Object();

    private final AtomicInteger sessionGen = new AtomicInteger(0);
    private final AtomicInteger readerGen = new AtomicInteger(0);
    private final AtomicInteger txSeq = new AtomicInteger(0);

    private volatile int state = STATE_DISCONNECTED;
    private volatile boolean closing;
    private volatile boolean readerDead = false;
    private volatile BluetoothSocket socket;
    private volatile InputStream inStream;
    private volatile OutputStream outStream;
    private volatile Thread ioThread;

    // Session keys derived during HKDF-SHA256 auth.
    private volatile byte[] encKey;
    private volatile byte[] decKey;
    private volatile byte[] encNonce;
    private volatile byte[] decNonce;
    private volatile byte[] appFingerprint;

    // Outgoing L1 DATA ACK state.
    private int pendingAckSeq = -1;
    private int ackResult; // 0 = waiting, 1 = ACK, -1 = NAK

    // Synchronous response waiters keyed by protocol stage.
    private byte[] waiterProbe;
    private boolean probeSawV2;
    private boolean waitingProbe;

    private byte[] waiterL1StartRsp;
    private boolean waitingL1StartRsp;

    private byte[] waiterAccount26;
    private boolean waitingAccount26;

    private byte[] waiterAccount27;
    private boolean waitingAccount27;

    private byte[] waiterTpa0;
    private boolean waitingTpa0;

    private byte[] waiterTpa1;
    private boolean waitingTpa1;

    private byte[] waiterTpa2;
    private boolean waitingTpa2;

    private byte[] waiterMass0;
    private boolean waitingMass0;

    XiaomiBandSpp(Context context, Listener listener) {
        this.context = context != null ? context.getApplicationContext() : null;
        this.listener = listener;
    }

    int getState() {
        return state;
    }

    boolean isConnected() {
        return state == STATE_CONNECTED;
    }

    byte[] getAppFingerprint() {
        return appFingerprint;
    }

    void connect(String mac, String encryptKeyHex, String name) {
        connect(new Credentials(mac, encryptKeyHex, name));
    }

    void connect(Credentials creds) {
        if (creds == null || creds.encryptKeyHex == null || creds.encryptKeyHex.trim().length() != 32) {
            setStateForce(STATE_ERROR, "Missing 32-hex encryptKey");
            return;
        }
        final byte[] authKey;
        try {
            authKey = hexToBytes(creds.encryptKeyHex.trim());
        } catch (IllegalArgumentException e) {
            setStateForce(STATE_ERROR, "Invalid encryptKey hex");
            return;
        }

        disconnect();
        final int gen = sessionGen.incrementAndGet();
        closing = false;
        encKey = null;
        decKey = null;
        encNonce = null;
        decNonce = null;
        appFingerprint = null;
        readerDead = false;
        txSeq.set(0);
        setState(STATE_CONNECTING, "Connecting to Band 11...", gen);

        Thread t = new Thread(() -> runSession(creds, authKey, gen), "XiaomiBandSpp");
        t.setDaemon(true);
        ioThread = t;
        t.start();
    }

    void disconnect() {
        closing = true;
        sessionGen.incrementAndGet();
        readerGen.incrementAndGet();
        readerDead = true;
        encKey = null;
        decKey = null;
        encNonce = null;
        decNonce = null;
        appFingerprint = null;
        BluetoothSocket s = socket;
        socket = null;
        inStream = null;
        outStream = null;
        closeSocketQuietly(s);
        wakeAllWaiters();
        if (state != STATE_DISCONNECTED) {
            setStateForce(STATE_DISCONNECTED, "Disconnected");
        }
    }

    /** Sends a UTF-8 JSON message to the Band 11 Vela app via THIRDPARTY_APP 20/8. */
    boolean sendJson(String json) {
        final int gen = sessionGen.get();
        if (state != STATE_CONNECTED || json == null || readerDead || closing) {
            return false;
        }
        try {
            byte[] msgBody = encodeTpaMessage(BAND_APP_PACKAGE, appFingerprint,
                    json.getBytes(StandardCharsets.UTF_8));
            byte[] tpa = encodeLengthDelimited(9, msgBody);
            byte[] wp = encodeWearPacket(WP_TYPE_THIRDPARTY_APP, TPA_ID_SEND_MESSAGE,
                    WP_FIELD_THIRDPARTY_APP, tpa);
            return sendEncryptedPb(wp, gen);
        } catch (Exception e) {
            log("[Apps 20/8] sendJson failed: " + e.getMessage());
            return false;
        }
    }

    /** Launches {@code com.maxapacity.ride} on the Band 11 via THIRDPARTY_APP 20/4. */
    boolean launchApp() {
        final int gen = sessionGen.get();
        if (state != STATE_CONNECTED || readerDead || closing) {
            return false;
        }
        try {
            byte[] tpa = encodeTpaLaunchApp(BAND_APP_PACKAGE, appFingerprint, BAND_APP_PACKAGE);
            byte[] wp = encodeWearPacket(WP_TYPE_THIRDPARTY_APP, TPA_ID_LAUNCH_APP,
                    WP_FIELD_THIRDPARTY_APP, tpa);
            boolean ok = sendEncryptedPb(wp, gen);
            if (ok) {
                log("[Apps 20/4] Sent launchApp for " + BAND_APP_PACKAGE);
            }
            return ok;
        } catch (Exception e) {
            log("[Apps 20/4] launchApp failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * Sideloads a compiled Vela {@code .rpk} package to the Band 11 over
     * THIRDPARTY_APP 20/1 + MASS 22/0 + L2 channel 2, waits for 20/2 install
     * result, refreshes the 20/0 fingerprint, and launches the app via 20/4.
     */
    boolean sideloadRpk(byte[] rpkBytes) {
        final int gen = sessionGen.get();
        if (state != STATE_CONNECTED || readerDead || closing) {
            notifyInstallProgress(0, "Band not connected");
            return false;
        }
        if (rpkBytes == null || rpkBytes.length == 0) {
            notifyInstallProgress(0, "Empty .rpk package");
            return false;
        }

        try {
            // 1. Parse package & versionCode from .rpk zip manifest.json.
            String pkg = BAND_APP_PACKAGE;
            int versionCode = 114514;
            ManifestMeta meta = parseRpkManifest(rpkBytes);
            if (meta != null) {
                if (meta.pkg != null && !meta.pkg.isEmpty()) pkg = meta.pkg;
                if (meta.versionCode > 0) versionCode = Math.max(meta.versionCode, 114514);
            }
            log("[Install] Sideloading " + pkg + " v" + versionCode + " (" + rpkBytes.length + " bytes)");
            notifyInstallProgress(2, "Requesting install...");

            // 2. Send 20/1 AppInstaller.Request (ThirdpartyApp.2) -> await Response (ThirdpartyApp.3).
            byte[] tpaReq = encodeTpaInstallRequest(pkg, versionCode, rpkBytes.length);
            byte[] wpInstall = encodeWearPacket(WP_TYPE_THIRDPARTY_APP, TPA_ID_INSTALL_APP,
                    WP_FIELD_THIRDPARTY_APP, tpaReq);

            synchronized (waiterLock) {
                waiterTpa1 = null;
                waitingTpa1 = true;
            }
            if (!sendEncryptedPb(wpInstall, gen)) {
                synchronized (waiterLock) {
                    waitingTpa1 = false;
                }
                notifyInstallProgress(0, "Install request failed");
                return false;
            }
            byte[] tpa1Rsp = awaitWaiter(() -> waiterTpa1, HANDSHAKE_TIMEOUT_MS, gen);
            synchronized (waiterLock) {
                waitingTpa1 = false;
            }
            if (tpa1Rsp == null) {
                notifyInstallProgress(0, "No install response from Band");
                return false;
            }
            log("[Install] RX 20/1 (" + tpa1Rsp.length + "B): " + bytesToHexPrefix(tpa1Rsp, 64));

            int installCode = 0;
            int tpa1ExpectedSliceLength = 0;
            List<ProtoField> tpa1Fields = parseProtoFields(tpa1Rsp);
            byte[] installRspBytes = findBytesField(tpa1Fields, 3);
            if (installRspBytes != null) {
                List<ProtoField> ir = parseProtoFields(installRspBytes);
                installCode = (int) findVarintField(ir, 1, 0);
                tpa1ExpectedSliceLength = (int) findVarintField(ir, 2, 0);
            } else {
                installCode = extractFirstVarint(tpa1Rsp, 0);
            }
            log("[Install] 20/1 parsed: prepareStatus=" + installCode
                    + " expectedSliceLength=" + tpa1ExpectedSliceLength);
            if (installCode != 0) {
                log("[Install] Band rejected 20/1 install (code " + installCode + ")");
                notifyInstallProgress(0, "Band rejected install (code " + installCode + ")");
                return false;
            }

            // 3. Send 22/0 Mass.PrepareRequest (data_type=64, md5[16], size) -> PrepareResponse (Mass.2).
            notifyInstallProgress(6, "Preparing MASS transfer...");
            byte[] md5 = md5(rpkBytes);
            byte[] prepReq = concat(
                    encodeVarintField(1, MASS_DATA_TYPE_RPK),
                    encodeLengthDelimited(2, md5),
                    encodeVarintField(3, rpkBytes.length));
            byte[] massPayload = encodeLengthDelimited(1, prepReq);
            byte[] wpMass = encodeWearPacket(WP_TYPE_MASS, MASS_ID_PREPARE,
                    WP_FIELD_MASS, massPayload);

            synchronized (waiterLock) {
                waiterMass0 = null;
                waitingMass0 = true;
            }
            if (!sendEncryptedPb(wpMass, gen)) {
                synchronized (waiterLock) {
                    waitingMass0 = false;
                }
                notifyInstallProgress(0, "MASS prepare send failed");
                return false;
            }
            byte[] massRsp = awaitWaiter(() -> waiterMass0, HANDSHAKE_TIMEOUT_MS, gen);
            synchronized (waiterLock) {
                waitingMass0 = false;
            }
            if (massRsp == null) {
                notifyInstallProgress(0, "No MASS prepare response");
                return false;
            }
            log("[Install] RX 22/0 (" + massRsp.length + "B): " + bytesToHexPrefix(massRsp, 64));

            int prepareStatus = 0;
            int offset = 0;
            int expectedSliceLength = tpa1ExpectedSliceLength > 0 ? tpa1ExpectedSliceLength : 4096;

            List<ProtoField> massFields = parseProtoFields(massRsp);
            byte[] prepRspBytes = findBytesField(massFields, 2);
            if (prepRspBytes != null) {
                List<ProtoField> pr = parseProtoFields(prepRspBytes);
                prepareStatus = (int) findVarintField(pr, 2, 0);
                int rem = (int) findVarintField(pr, 4, 0);
                offset = Math.max(0, Math.min(rem, rpkBytes.length));
                int exp = (int) findVarintField(pr, 5, 0);
                if (exp > 0) {
                    expectedSliceLength = exp;
                }
            }
            log("[Install] 22/0 parsed: prepareStatus=" + prepareStatus
                    + " offset=" + offset
                    + " expectedSliceLength=" + expectedSliceLength);
            if (prepareStatus != 0) {
                log("[Install] MASS prepare error (" + prepareStatus + ")");
                notifyInstallProgress(0, "MASS prepare error (" + prepareStatus + ")");
                return false;
            }

            // 4. Build MASS payload: [0x00][0x40][md5(16)][sliceLenLE32][rpk[offset..]][crc32(header+data) LE32].
            byte[] blob = buildMassBlob(rpkBytes, offset);

            int fragMax = Math.max(256, Math.min(4090, expectedSliceLength - 6));
            int totalParts = (blob.length + fragMax - 1) / fragMax;
            log("[Install] Uploading MASS blob (" + blob.length + "B in " + totalParts + " parts)");

            // Arm 20/2 install result waiter before final chunk so we cannot miss it.
            synchronized (waiterLock) {
                waiterTpa2 = null;
                waitingTpa2 = true;
            }

            for (int part = 1; part <= totalParts; part++) {
                int start = (part - 1) * fragMax;
                int len = Math.min(fragMax, blob.length - start);
                byte[] l2 = new byte[6 + len];
                l2[0] = (byte) L2_CH_MASS;
                l2[1] = (byte) L2_OP_WRITE;
                l2[2] = (byte) (totalParts & 0xFF);
                l2[3] = (byte) ((totalParts >>> 8) & 0xFF);
                l2[4] = (byte) (part & 0xFF);
                l2[5] = (byte) ((part >>> 8) & 0xFF);
                System.arraycopy(blob, start, l2, 6, len);

                if (!sendL1DataWithAck(l2, gen)) {
                    synchronized (waiterLock) {
                        waitingTpa2 = false;
                    }
                    log("[Install] Transfer failed at part " + part + "/" + totalParts);
                    notifyInstallProgress(0, "Transfer failed at part " + part + "/" + totalParts);
                    return false;
                }
                int pct = 10 + (part * 80) / Math.max(1, totalParts);
                notifyInstallProgress(pct, "Uploading " + part + "/" + totalParts);
            }

            // 5. Wait for 20/2 REPORT_INSTALL_RESULT.
            notifyInstallProgress(92, "Installing on Band 11...");
            byte[] tpa2Result = awaitWaiter(() -> waiterTpa2, INSTALL_RESULT_TIMEOUT_MS, gen);
            synchronized (waiterLock) {
                waitingTpa2 = false;
            }
            if (tpa2Result == null) {
                log("[Install] Timed out waiting for 20/2 install result");
                notifyInstallProgress(0, "Timed out waiting for install result");
                return false;
            }
            log("[Install] RX 20/2 (" + tpa2Result.length + "B): " + bytesToHexPrefix(tpa2Result, 64));

            int resultCode = extractInstallResultCode(tpa2Result);
            log("[Install] 20/2 parsed resultCode=" + resultCode);
            if (resultCode != 0) {
                log("[Install] Band reported install failure (code " + resultCode + ")");
                notifyInstallProgress(0, "Install failed (code " + resultCode + ")");
                return false;
            }

            // 6. Refresh 20/0 fingerprint and launch 20/4.
            log("[Install] Install succeeded — refreshing 20/0 fingerprint and launching");
            notifyInstallProgress(96, "Refreshing app fingerprint...");
            requestInstalledList(gen);
            launchApp();
            notifyInstallProgress(100, "Installed & launched");
            return true;
        } catch (Exception e) {
            synchronized (waiterLock) {
                waitingTpa1 = false;
                waitingTpa2 = false;
                waitingMass0 = false;
            }
            log("[Install] sideloadRpk error: " + e.getMessage());
            notifyInstallProgress(0, "Sideload error: " + e.getMessage());
            return false;
        }
    }

    // =========================================================================
    // Connection, Handshake & Reader Loop
    // =========================================================================

    private void runSession(Credentials creds, byte[] authKey, int gen) {
        BluetoothSocket sock = null;
        Thread reader = null;
        try {
            BluetoothDevice device = resolveDevice(creds.mac);
            if (device == null) {
                setState(STATE_ERROR, "Band not found in bonded Bluetooth devices", gen);
                return;
            }

            byte[] startRsp = null;
            boolean needDirectFallback = false;

            // --- Attempt A: SPP v1 probe (BA DC FE) -> v2 L1StartReq ---
            log("[RFCOMM] Attempt A (v1 probe -> L1Start) to " + safeDeviceName(device)
                    + " (" + device.getAddress() + ")");
            sock = openRfcommSocket(device, gen);
            if (closing || gen != sessionGen.get()) {
                return;
            }
            attachSocket(sock);
            reader = startReaderThread(inStream, gen);

            synchronized (waiterLock) {
                waiterProbe = null;
                probeSawV2 = false;
                waitingProbe = true;
            }

            log("[Probe] TX SPP v1 probe (11B): " + bytesToHexPrefix(SPP_V1_PROBE, 16));
            boolean probeWriteOk = true;
            try {
                writeRaw(SPP_V1_PROBE);
            } catch (IOException e) {
                log("[Probe] TX v1 probe failed: " + e.getMessage());
                probeWriteOk = false;
            }

            boolean gotV1Reply = false;
            boolean gotV2Reply = false;
            if (probeWriteOk) {
                long probeDeadline = System.currentTimeMillis() + PROBE_TIMEOUT_MS;
                synchronized (waiterLock) {
                    while (!closing && !readerDead && gen == sessionGen.get()
                            && waiterProbe == null && !probeSawV2) {
                        long rem = probeDeadline - System.currentTimeMillis();
                        if (rem <= 0) {
                            break;
                        }
                        try {
                            waiterLock.wait(rem);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    gotV1Reply = (waiterProbe != null);
                    gotV2Reply = probeSawV2;
                    waitingProbe = false;
                }
            } else {
                synchronized (waiterLock) {
                    waitingProbe = false;
                }
            }

            if (closing || gen != sessionGen.get()) {
                return;
            }

            if (!probeWriteOk || (readerDead && !gotV1Reply && !gotV2Reply)) {
                log("[Probe] Socket died right after v1 probe — switching to Attempt B (direct Vela-v5 L1StartReq)");
                needDirectFallback = true;
            } else {
                if (gotV1Reply) {
                    log("[Probe] SPP v1 probe accepted — sending L1StartReq");
                } else if (gotV2Reply) {
                    log("[Probe] Direct A5 A5 received during probe — sending L1StartReq");
                } else {
                    log("[Probe] No v1 reply within " + PROBE_TIMEOUT_MS
                            + "ms (socket alive) — sending L1StartReq");
                }

                setState(STATE_AUTH, "Starting SPP v2 link...", gen);
                synchronized (waiterLock) {
                    waiterL1StartRsp = null;
                    waitingL1StartRsp = true;
                }
                txSeq.set(0);
                byte[] startFrame = buildL1Frame(L1_TYPE_CMD, 0, L1_START_REQ_PAYLOAD);
                log("[L1Start] TX L1StartReq (" + startFrame.length + "B): "
                        + bytesToHexPrefix(startFrame, 16));
                boolean startWriteOk = true;
                try {
                    writeRaw(startFrame);
                } catch (IOException e) {
                    log("[L1Start] TX L1StartReq failed: " + e.getMessage());
                    startWriteOk = false;
                }

                if (startWriteOk) {
                    startRsp = awaitWaiter(() -> waiterL1StartRsp,
                            gotV1Reply ? HANDSHAKE_TIMEOUT_MS : 4000, gen);
                }
                synchronized (waiterLock) {
                    waitingL1StartRsp = false;
                }

                if (startRsp == null && !closing && gen == sessionGen.get() && !gotV1Reply) {
                    log("[L1Start] Attempt A got no L1StartRsp (readerDead=" + readerDead
                            + ") — switching to Attempt B (direct Vela-v5 L1StartReq)");
                    needDirectFallback = true;
                }
            }

            // --- Attempt B: Direct Vela-v5 L1StartReq without BA DC FE ---
            if (needDirectFallback && !closing && gen == sessionGen.get()) {
                readerGen.incrementAndGet();
                closeSocketQuietly(sock);
                if (socket == sock) {
                    socket = null;
                    inStream = null;
                    outStream = null;
                }
                sock = null;
                if (reader != null) {
                    try {
                        reader.join(500);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    reader = null;
                }

                sleepQuietly(350);
                if (closing || gen != sessionGen.get()) {
                    return;
                }

                log("[RFCOMM] Attempt B (direct Vela-v5 L1StartReq) to "
                        + safeDeviceName(device) + " (" + device.getAddress() + ")");
                sock = openRfcommSocket(device, gen);
                if (closing || gen != sessionGen.get()) {
                    return;
                }
                attachSocket(sock);
                reader = startReaderThread(inStream, gen);

                setState(STATE_AUTH, "Starting SPP v2 link...", gen);
                synchronized (waiterLock) {
                    waiterL1StartRsp = null;
                    waitingL1StartRsp = true;
                }
                txSeq.set(0);
                byte[] startFrame = buildL1Frame(L1_TYPE_CMD, 0, L1_START_REQ_PAYLOAD);
                log("[L1Start] TX direct L1StartReq (" + startFrame.length + "B): "
                        + bytesToHexPrefix(startFrame, 16));
                writeRaw(startFrame);

                startRsp = awaitWaiter(() -> waiterL1StartRsp, HANDSHAKE_TIMEOUT_MS, gen);
                synchronized (waiterLock) {
                    waitingL1StartRsp = false;
                }
            }

            if (closing || gen != sessionGen.get()) {
                return;
            }
            if (startRsp == null) {
                throw new IOException("Timed out waiting for CMD_L1_START_RSP");
            }
            log("[L1Start] Received CMD_L1_START_RSP (" + startRsp.length + "B): "
                    + bytesToHexPrefix(startRsp, 16));

            // Step 2: Proto2 WearPacket Auth (1/26 Verify -> HKDF -> 1/27 Confirm).
            setState(STATE_AUTH, "Authenticating Band 11...", gen);
            performAuthHandshake(authKey, gen);

            // Step 3: Fetch installed list (20/0) BEFORE STATE_CONNECTED so appFingerprint is ready for HELLO (20/8).
            requestInstalledList(gen);

            if (closing || gen != sessionGen.get() || readerDead) {
                throw new IOException("Connection closed during startup");
            }

            setState(STATE_CONNECTED, "Connected to " + safeDeviceName(device), gen);
            log("[Auth 1/27] SPP v2 authenticated and connected");

            // Keep session thread alive until reader ends.
            if (reader != null) {
                reader.join();
            }
        } catch (Exception e) {
            if (!closing && gen == sessionGen.get()) {
                String msg = e.getMessage() != null ? e.getMessage() : "Connection failed";
                log("[RFCOMM] Session error: " + msg);
                setState(STATE_ERROR, msg, gen);
            }
        } finally {
            closeSocketQuietly(sock);
            if (gen == sessionGen.get()) {
                if (socket == sock) {
                    socket = null;
                    inStream = null;
                    outStream = null;
                }
                readerDead = true;
                wakeAllWaiters(gen);
                if (!closing && state == STATE_CONNECTED) {
                    setState(STATE_DISCONNECTED, "Link closed", gen);
                }
            }
        }
    }

    private void attachSocket(BluetoothSocket sock) throws IOException {
        socket = sock;
        inStream = sock.getInputStream();
        outStream = sock.getOutputStream();
    }

    private Thread startReaderThread(InputStream in, int gen) {
        final int rGen = readerGen.incrementAndGet();
        readerDead = false;
        Thread reader = new Thread(() -> runReaderLoop(in, gen, rGen), "XiaomiBandSpp-RX");
        reader.setDaemon(true);
        reader.start();
        return reader;
    }

    private BluetoothSocket openRfcommSocket(BluetoothDevice device, int gen) throws IOException {
        BluetoothAdapter adapter = getBluetoothAdapter(context);
        if (adapter != null) {
            try {
                adapter.cancelDiscovery();
            } catch (RuntimeException ignored) {
            }
        }

        int bondState = -1;
        int devType = -1;
        String uuidsStr = "unavailable";
        try {
            bondState = device.getBondState();
            devType = device.getType();
            ParcelUuid[] uuids = device.getUuids();
            uuidsStr = Arrays.toString(uuids);
        } catch (RuntimeException ignored) {
        }
        log("[RFCOMM] Target " + safeDeviceName(device) + " (" + device.getAddress()
                + ") bondState=" + bondState + " type=" + devType + " uuids=" + uuidsStr);

        final String[] labels = {
                "secure SDP",
                "insecure SDP",
                "secure ch5 (reflect)",
                "insecure ch5 (reflect)",
                "insecure ch1 (reflect)"
        };

        Throwable lastErr = null;
        boolean sawBusyOrClosed = false;

        for (int i = 0; i < labels.length; i++) {
            if (closing || gen != sessionGen.get()) {
                throw new IOException("Connection cancelled");
            }
            BluetoothSocket candidate = null;
            try {
                switch (i) {
                    case 0:
                        candidate = device.createRfcommSocketToServiceRecord(SPP_UUID);
                        break;
                    case 1:
                        candidate = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                        break;
                    case 2:
                        candidate = invokeReflectRfcomm(device, "createRfcommSocket", 5);
                        break;
                    case 3:
                        candidate = invokeReflectRfcomm(device, "createInsecureRfcommSocket", 5);
                        break;
                    case 4:
                        candidate = invokeReflectRfcomm(device, "createInsecureRfcommSocket", 1);
                        break;
                    default:
                        break;
                }
                if (candidate == null) {
                    throw new IOException("Null RFCOMM socket returned");
                }
                candidate.connect();
                log("[RFCOMM] Connected via " + labels[i]);
                return candidate;
            } catch (SecurityException se) {
                closeSocketQuietly(candidate);
                throw new IOException("Bluetooth permission denied", se);
            } catch (Throwable err) {
                closeSocketQuietly(candidate);
                Throwable cause = (err instanceof InvocationTargetException && err.getCause() != null)
                        ? err.getCause() : err;
                if (cause instanceof SecurityException) {
                    throw new IOException("Bluetooth permission denied", cause);
                }
                lastErr = cause;
                String msg = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
                log("[RFCOMM] " + labels[i] + " failed: " + msg);
                String lower = msg.toLowerCase(Locale.US);
                if (lower.contains("bt socket closed")
                        || lower.contains("read return -4")
                        || lower.contains("read failed")) {
                    sawBusyOrClosed = true;
                }
                if (i < labels.length - 1 && !closing && gen == sessionGen.get()) {
                    sleepQuietly(250);
                }
            }
        }

        if (sawBusyOrClosed) {
            throw new IOException(
                    "RFCOMM busy/closed (-4) — force-stop Mi Fitness first, then retry", lastErr);
        }
        String errMsg = (lastErr != null && lastErr.getMessage() != null)
                ? lastErr.getMessage() : "RFCOMM connection failed";
        throw new IOException(errMsg, lastErr);
    }

    private static BluetoothSocket invokeReflectRfcomm(
            BluetoothDevice device, String methodName, int channel)
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        Method m = device.getClass().getMethod(methodName, int.class);
        return (BluetoothSocket) m.invoke(device, channel);
    }

    private void runReaderLoop(InputStream in, int gen, int rGen) {
        try {
            int prev2 = -1;
            int prev1 = -1;
            while (!closing && gen == sessionGen.get() && rGen == readerGen.get()) {
                int b = in.read();
                if (b < 0) {
                    break;
                }

                // Recognize SPP v2 L1 frame magic: A5 A5
                if (prev1 == 0xA5 && b == 0xA5) {
                    prev2 = -1;
                    prev1 = -1;

                    byte[] hdr = readExact(in, 6);
                    int typeAndFrx = hdr[0] & 0xFF;
                    int type = typeAndFrx & 0x0F;
                    boolean frx = (typeAndFrx & 0xF0) != 0;
                    int seq = hdr[1] & 0xFF;
                    int len = (hdr[2] & 0xFF) | ((hdr[3] & 0xFF) << 8);
                    int expectedCrc = (hdr[4] & 0xFF) | ((hdr[5] & 0xFF) << 8);

                    if (len > MAX_L1_PAYLOAD_LEN) {
                        log("[L1Start] Dropping oversized L1 frame len=" + len + " seq=" + seq
                                + " hdr=" + bytesToHexPrefix(hdr, 6));
                        continue;
                    }

                    byte[] payload = len > 0 ? readExact(in, len) : new byte[0];

                    if (gen != sessionGen.get() || rGen != readerGen.get()) {
                        break;
                    }

                    if (len > 0) {
                        int actualCrc = crc16Arc(payload);
                        if (actualCrc != expectedCrc) {
                            log(String.format(Locale.US,
                                    "[L1Start] L1 CRC mismatch seq=%d exp=0x%04X got=0x%04X",
                                    seq, expectedCrc, actualCrc));
                            continue;
                        }
                    }

                    if (waitingProbe) {
                        synchronized (waiterLock) {
                            if (waitingProbe && !probeSawV2) {
                                probeSawV2 = true;
                                log("[Probe] RX direct A5 A5 (type=" + type + " seq=" + seq
                                        + " len=" + len + "): " + bytesToHexPrefix(hdr, 6)
                                        + (payload.length > 0 ? " | " + bytesToHexPrefix(payload, 10) : ""));
                                waiterLock.notifyAll();
                            }
                        }
                    }

                    if (type == L1_TYPE_ACK) {
                        onL1Ack(seq, true, gen);
                    } else if (type == L1_TYPE_NAK) {
                        onL1Ack(seq, false, gen);
                    } else if (type == L1_TYPE_CMD) {
                        log("[L1Start] RX L1 CMD (" + payload.length + "B): "
                                + bytesToHexPrefix(payload, 16));
                        if (payload.length > 0 && payload[0] == 0x02) {
                            synchronized (waiterLock) {
                                if (waitingL1StartRsp) {
                                    waiterL1StartRsp = payload;
                                    waiterLock.notifyAll();
                                }
                            }
                        }
                    } else if (type == L1_TYPE_DATA) {
                        // Immediately ACK incoming non-frx DATA using dedicated rawWriteLock.
                        if (!frx) {
                            sendL1Ack(seq);
                        }
                        handleL2Frame(payload, gen);
                    }
                    continue;
                }

                // Recognize legacy SPP v1 probe frame magic: BA DC FE ... EF
                if (prev2 == 0xBA && prev1 == 0xDC && b == 0xFE) {
                    prev2 = -1;
                    prev1 = -1;

                    // v1 frame after BA DC FE:
                    // hdr[0]=channel, hdr[1]=flags, hdr[2..3]=len(u16 LE = 3+payloadLen),
                    // hdr[4]=opCode, hdr[5]=serial, hdr[6]=dataType, payload[len-3], epilogue[1]=0xEF.
                    byte[] hdr = readExact(in, 7);
                    int frameLen = (hdr[2] & 0xFF) | ((hdr[3] & 0xFF) << 8);
                    if (frameLen < 3 || frameLen > 1024) {
                        log("[Probe] Invalid SPP v1 probe length: " + frameLen);
                        continue;
                    }
                    int payloadLen = frameLen - 3;
                    byte[] payload = payloadLen > 0 ? readExact(in, payloadLen) : new byte[0];
                    byte[] epilogue = readExact(in, 1); // 0xEF

                    if (gen != sessionGen.get() || rGen != readerGen.get()) {
                        break;
                    }

                    byte[] rawFrame = concat(
                            new byte[]{(byte) 0xBA, (byte) 0xDC, (byte) 0xFE}, hdr, payload, epilogue);
                    int ver = parseSppV1Version(hdr, payload);
                    boolean validEpilogue = (epilogue[0] & 0xFF) == 0xEF;
                    log("[Probe] RX v1 frame (" + payloadLen + "B, ver=" + ver
                            + ", ef=0x" + String.format(Locale.US, "%02X", epilogue[0] & 0xFF) + "): "
                            + bytesToHexPrefix(rawFrame, 32));
                    if (validEpilogue && ver >= 2) {
                        synchronized (waiterLock) {
                            if (waitingProbe) {
                                waiterProbe = payload;
                                waiterLock.notifyAll();
                            }
                        }
                    } else {
                        log("[Probe] Watch v1 probe rejected (ver=" + ver + ", validEpilogue=" + validEpilogue + ")");
                    }
                    continue;
                }

                prev2 = prev1;
                prev1 = b;
            }
        } catch (IOException e) {
            if (!closing && gen == sessionGen.get() && rGen == readerGen.get()) {
                log("[RFCOMM] Reader loop closed: " + e.getMessage());
            }
        } finally {
            if (gen == sessionGen.get() && rGen == readerGen.get()) {
                readerDead = true;
                wakeAllWaiters(gen);
            }
        }
    }

    private void handleL2Frame(byte[] l2, int gen) {
        if (gen != sessionGen.get() || l2 == null || l2.length < 2) {
            return;
        }
        int channel = l2[0] & 0xFF;
        int opcode = l2[1] & 0xFF;
        if (channel != L2_CH_PB) {
            return;
        }

        byte[] body = Arrays.copyOfRange(l2, 2, l2.length);
        byte[] pbBytes;
        if (opcode == L2_OP_WRITE) {
            pbBytes = body;
        } else if (opcode == L2_OP_WRITE_ENC) {
            byte[] dk = decKey;
            if (dk == null) {
                log("[Auth 1/27] Received encrypted L2 packet before auth keys derived");
                return;
            }
            try {
                pbBytes = aesCtrCrypt(dk, body);
            } catch (GeneralSecurityException e) {
                log("[Auth 1/27] AES-CTR decrypt failed: " + e.getMessage());
                return;
            }
        } else {
            return;
        }

        handleWearPacket(pbBytes, gen);
    }

    private void handleWearPacket(byte[] pbBytes, int gen) {
        if (gen != sessionGen.get()) {
            return;
        }
        List<ProtoField> fields = parseProtoFields(pbBytes);
        int type = (int) findVarintField(fields, 1, -1);
        int id = (int) findVarintField(fields, 2, -1);

        if (type == WP_TYPE_ACCOUNT) {
            byte[] accountPayload = findBytesField(fields, WP_FIELD_ACCOUNT);
            if (id == ACCOUNT_ID_VERIFY) {
                byte[] p = accountPayload != null ? accountPayload : new byte[0];
                log("[Auth 1/26] RX DeviceVerify (" + p.length + "B): " + bytesToHexPrefix(p, 16));
                synchronized (waiterLock) {
                    if (waitingAccount26) {
                        waiterAccount26 = p;
                        waiterLock.notifyAll();
                    }
                }
            } else if (id == ACCOUNT_ID_CONFIRM) {
                byte[] p = accountPayload != null ? accountPayload : new byte[0];
                log("[Auth 1/27] RX DeviceConfirm (" + p.length + "B): " + bytesToHexPrefix(p, 16));
                synchronized (waiterLock) {
                    if (waitingAccount27) {
                        waiterAccount27 = p;
                        waiterLock.notifyAll();
                    }
                }
            }
            return;
        }

        if (type == WP_TYPE_MASS) {
            byte[] massPayload = findBytesField(fields, WP_FIELD_MASS);
            if (id == MASS_ID_PREPARE) {
                synchronized (waiterLock) {
                    if (waitingMass0) {
                        waiterMass0 = massPayload != null ? massPayload : new byte[0];
                        waiterLock.notifyAll();
                    }
                }
            }
            return;
        }

        if (type == WP_TYPE_THIRDPARTY_APP) {
            byte[] tpaPayload = findBytesField(fields, WP_FIELD_THIRDPARTY_APP);
            switch (id) {
                case TPA_ID_GET_INSTALLED_LIST:
                    if (tpaPayload != null) {
                        captureFingerprintFromInstalledList(tpaPayload);
                    }
                    synchronized (waiterLock) {
                        if (waitingTpa0) {
                            waiterTpa0 = tpaPayload != null ? tpaPayload : new byte[0];
                            waiterLock.notifyAll();
                        }
                    }
                    break;
                case TPA_ID_INSTALL_APP:
                    synchronized (waiterLock) {
                        if (waitingTpa1) {
                            waiterTpa1 = tpaPayload != null ? tpaPayload : new byte[0];
                            waiterLock.notifyAll();
                        }
                    }
                    break;
                case TPA_ID_REPORT_INSTALL_RESULT:
                    synchronized (waiterLock) {
                        if (waitingTpa2) {
                            waiterTpa2 = tpaPayload != null ? tpaPayload : new byte[0];
                            waiterLock.notifyAll();
                        }
                    }
                    break;
                case TPA_ID_GET_STATUS:
                    handleIncomingStatusQuery(tpaPayload, gen);
                    break;
                case TPA_ID_RECV_MESSAGE:
                    handleIncomingAppMessage(tpaPayload);
                    break;
                default:
                    break;
            }
        }
    }

    private void performAuthHandshake(byte[] authKey, int gen) throws IOException, GeneralSecurityException {
        SecureRandom rng = new SecureRandom();
        byte[] phoneNonce = new byte[16];
        rng.nextBytes(phoneNonce);

        // 1/26 TX: Account.30 = AppVerify { 1: phoneNonce[16] }
        byte[] appVerify = encodeLengthDelimited(1, phoneNonce);
        byte[] account26 = encodeLengthDelimited(30, appVerify);
        byte[] wp26 = encodeWearPacket(WP_TYPE_ACCOUNT, ACCOUNT_ID_VERIFY,
                WP_FIELD_ACCOUNT, account26);

        synchronized (waiterLock) {
            waiterAccount26 = null;
            waitingAccount26 = true;
        }
        log("[Auth 1/26] TX AppVerify (" + wp26.length + "B)");
        if (!sendPlaintextPb(wp26, gen)) {
            synchronized (waiterLock) {
                waitingAccount26 = false;
            }
            throw new IOException("Failed to send Account 1/26 AppVerify");
        }

        byte[] rsp26 = awaitWaiter(() -> waiterAccount26, HANDSHAKE_TIMEOUT_MS, gen);
        synchronized (waiterLock) {
            waitingAccount26 = false;
        }
        if (rsp26 == null) {
            throw new IOException("Timed out waiting for Account 1/26 DeviceVerify");
        }

        // Parse Account.31 = DeviceVerify { 1: watchNonce[16], 2: watchHmac[32] }
        List<ProtoField> acc26Fields = parseProtoFields(rsp26);
        byte[] devVerifyBytes = findBytesField(acc26Fields, 31);
        if (devVerifyBytes == null) {
            throw new IOException("Missing DeviceVerify (Account.31)");
        }
        List<ProtoField> dvFields = parseProtoFields(devVerifyBytes);
        byte[] watchNonce = findBytesField(dvFields, 1);
        byte[] watchHmac = findBytesField(dvFields, 2);
        if (watchNonce == null || watchNonce.length != 16 || watchHmac == null || watchHmac.length != 32) {
            throw new IOException("Malformed DeviceVerify nonces/HMAC");
        }

        // HKDF-SHA256: salt = phoneNonce || watchNonce, ikm = authKey16, info = "miwear-auth", 64B OKM
        byte[] salt = concat(phoneNonce, watchNonce);
        byte[] okm = hkdfSha256(salt, authKey, "miwear-auth".getBytes(StandardCharsets.UTF_8), 64);

        byte[] dk = Arrays.copyOfRange(okm, 0, 16);
        byte[] ek = Arrays.copyOfRange(okm, 16, 32);
        byte[] dn = Arrays.copyOfRange(okm, 32, 36);
        byte[] en = Arrays.copyOfRange(okm, 36, 40);

        // Verify watchHmac == HMAC-SHA256(decKey, watchNonce || phoneNonce)
        byte[] expectedWatchHmac = hmacSha256(dk, concat(watchNonce, phoneNonce));
        if (!MessageDigest.isEqual(watchHmac, expectedWatchHmac)) {
            throw new IOException("Band HMAC verification failed (wrong encryptKey?)");
        }
        log("[Auth 1/26] Device HMAC verified");

        // Compute phoneHmac = HMAC-SHA256(encKey, phoneNonce || watchNonce)
        byte[] phoneHmac = hmacSha256(ek, concat(phoneNonce, watchNonce));

        // Proto2 CompanionDevice { 1: 0 (MUST emit zero!), 3: "MAXAPACITY", 4: 0xFFFFFFFFL }
        byte[] companionDev = concat(
                encodeVarintField(1, 0L),
                encodeString(3, "MAXAPACITY"),
                encodeVarintField(4, 0xFFFFFFFFL));

        // Encrypt CompanionDevice with AES-128-CCM (nonce12 = encNonce[0..4] || 0x00*8, 4-byte tag, empty AAD)
        byte[] nonce12 = new byte[12];
        System.arraycopy(en, 0, nonce12, 0, 4);
        byte[] ccmOut = aesCcmEncrypt(ek, nonce12, companionDev, new byte[0], 4);

        // 1/27 TX: Account.32 = AppConfirm { 1: phoneHmac, 2: ccmOut }
        byte[] appConfirm = concat(
                encodeLengthDelimited(1, phoneHmac),
                encodeLengthDelimited(2, ccmOut));
        byte[] account27 = encodeLengthDelimited(32, appConfirm);
        byte[] wp27 = encodeWearPacket(WP_TYPE_ACCOUNT, ACCOUNT_ID_CONFIRM,
                WP_FIELD_ACCOUNT, account27);

        synchronized (waiterLock) {
            waiterAccount27 = null;
            waitingAccount27 = true;
        }
        log("[Auth 1/27] TX AppConfirm (" + wp27.length + "B)");
        if (!sendPlaintextPb(wp27, gen)) {
            synchronized (waiterLock) {
                waitingAccount27 = false;
            }
            throw new IOException("Failed to send Account 1/27 AppConfirm");
        }

        byte[] rsp27 = awaitWaiter(() -> waiterAccount27, HANDSHAKE_TIMEOUT_MS, gen);
        synchronized (waiterLock) {
            waitingAccount27 = false;
        }
        if (rsp27 == null) {
            throw new IOException("Timed out waiting for Account 1/27 DeviceConfirm");
        }

        // Parse Account.33 = DeviceConfirm { 1: confirm_result == true }
        List<ProtoField> acc27Fields = parseProtoFields(rsp27);
        byte[] devConfirmBytes = findBytesField(acc27Fields, 33);
        if (devConfirmBytes == null) {
            throw new IOException("Missing DeviceConfirm (Account.33)");
        }
        List<ProtoField> dcFields = parseProtoFields(devConfirmBytes);
        long confirmResult = findVarintField(dcFields, 1, 0L);
        if (confirmResult != 1L) {
            throw new IOException("Band rejected auth confirm (result=" + confirmResult + ")");
        }

        this.decKey = dk;
        this.encKey = ek;
        this.decNonce = dn;
        this.encNonce = en;
        log("[Auth 1/27] Auth confirmed (result=1)");
    }

    private void requestInstalledList(int gen) {
        try {
            log("[Apps 20/0] Requesting installed app list");
            byte[] wp = encodeWearPacket(WP_TYPE_THIRDPARTY_APP, TPA_ID_GET_INSTALLED_LIST,
                    WP_FIELD_THIRDPARTY_APP, new byte[0]);
            synchronized (waiterLock) {
                waiterTpa0 = null;
                waitingTpa0 = true;
            }
            if (sendEncryptedPb(wp, gen)) {
                byte[] rsp = awaitWaiter(() -> waiterTpa0, 4000, gen);
                if (rsp == null) {
                    log("[Apps 20/0] Timed out waiting for installed list");
                }
            }
            synchronized (waiterLock) {
                waitingTpa0 = false;
            }
        } catch (Exception e) {
            log("[Apps 20/0] GET_INSTALLED_LIST failed: " + e.getMessage());
        }
    }

    private void captureFingerprintFromInstalledList(byte[] tpaPayload) {
        List<String> seenApps = new ArrayList<>();
        byte[] found = findFingerprintInProtoTree(tpaPayload, BAND_APP_PACKAGE, 0, seenApps);
        if (!seenApps.isEmpty()) {
            log("[Apps 20/0] Installed apps (" + seenApps.size() + "): " + seenApps);
        } else {
            log("[Apps 20/0] Empty/unparsed installed list (" + tpaPayload.length + "B): "
                    + bytesToHexPrefix(tpaPayload, 16));
        }
        if (found != null && found.length > 0) {
            appFingerprint = found;
            log("[Apps 20/0] Captured raw fingerprint for " + BAND_APP_PACKAGE
                    + " fpLen=" + found.length + " (" + bytesToHexPrefix(found, 16) + ")");
        }
    }

    static byte[] findFingerprintInProtoTree(byte[] bytes, String targetPkg, int depth) {
        return findFingerprintInProtoTree(bytes, targetPkg, depth, null);
    }

    private static byte[] findFingerprintInProtoTree(
            byte[] bytes, String targetPkg, int depth, List<String> seenApps) {
        if (bytes == null || bytes.length == 0 || depth > 4) {
            return null;
        }
        List<ProtoField> fields = parseProtoFields(bytes);
        byte[] f1 = null;
        byte[] f2 = null;
        byte[] f3 = null;
        for (ProtoField f : fields) {
            if (f.wireType == 2 && f.bytesValue != null) {
                if (f.fieldNumber == 1 && f1 == null) {
                    f1 = f.bytesValue;
                } else if (f.fieldNumber == 2 && f2 == null) {
                    f2 = f.bytesValue;
                } else if (f.fieldNumber == 3 && f3 == null) {
                    f3 = f.bytesValue;
                }
            }
        }

        byte[] matched = null;
        boolean f1IsPkgString = f1 != null && isPrintableAscii(f1);
        if (f1 != null && f1.length > 0) {
            String pkg = new String(f1, StandardCharsets.UTF_8);
            byte[] fp = selectFingerprintBytes(f2, f3);
            if (seenApps != null && f1IsPkgString && (fp != null || pkg.indexOf('.') > 0)) {
                seenApps.add(pkg + " fpLen=" + (fp != null ? fp.length : 0));
            }
            if (targetPkg != null && targetPkg.equals(pkg) && fp != null) {
                matched = fp;
                if (seenApps == null) {
                    return matched;
                }
            }
        }

        for (ProtoField f : fields) {
            if (f.wireType == 2 && f.bytesValue != null && f.bytesValue.length >= 4) {
                if (f.fieldNumber == 1 && f1IsPkgString) {
                    continue;
                }
                if (matched != null && f.bytesValue == matched) {
                    continue;
                }
                byte[] nested = findFingerprintInProtoTree(
                        f.bytesValue, targetPkg, depth + 1, seenApps);
                if (nested != null && matched == null) {
                    matched = nested;
                    if (seenApps == null) {
                        return matched;
                    }
                }
            }
        }
        return matched;
    }

    private static byte[] selectFingerprintBytes(byte[] f2, byte[] f3) {
        if (f2 != null && f2.length >= 16 && f2.length <= 32) {
            return f2;
        }
        if (f3 != null && f3.length >= 16 && f3.length <= 32) {
            return f3;
        }
        if (f2 != null && f2.length > 0) {
            return f2;
        }
        if (f3 != null && f3.length > 0) {
            return f3;
        }
        return null;
    }

    private void handleIncomingStatusQuery(byte[] tpaPayload, int gen) {
        String pkg = BAND_APP_PACKAGE;
        byte[] fp = appFingerprint;
        if (tpaPayload != null) {
            List<ProtoField> outer = parseProtoFields(tpaPayload);
            byte[] basicInfoBytes = findBytesField(outer, 5);
            if (basicInfoBytes == null) {
                for (ProtoField f : outer) {
                    if (f.wireType == 2 && f.bytesValue != null) {
                        basicInfoBytes = f.bytesValue;
                        break;
                    }
                }
            }
            if (basicInfoBytes != null) {
                List<ProtoField> inner = parseProtoFields(basicInfoBytes);
                String p = findStringField(inner, 1);
                byte[] innerFp = findBytesField(inner, 2);
                if (p != null && !p.isEmpty()) pkg = p;
                if (innerFp != null && innerFp.length > 0) {
                    fp = innerFp;
                    if (BAND_APP_PACKAGE.equals(pkg)
                            && (appFingerprint == null || appFingerprint.length == 0)) {
                        appFingerprint = innerFp;
                        log("[Apps 20/6] Captured raw fingerprint from 20/6 query fpLen="
                                + innerFp.length);
                    }
                }
            }
        }

        final String replyPkg = pkg;
        final byte[] replyFp = fp;
        // Dispatch 20/7 off the reader thread so we never block reader ACK processing.
        Thread replyThread = new Thread(() -> {
            if (gen != sessionGen.get() || closing || readerDead) {
                return;
            }
            try {
                byte[] tpa = encodeTpaPhoneAppStatus(replyPkg, replyFp, 1); // status = 1 (CONNECTED)
                byte[] wp = encodeWearPacket(WP_TYPE_THIRDPARTY_APP, TPA_ID_SEND_STATUS,
                        WP_FIELD_THIRDPARTY_APP, tpa);
                sendEncryptedPb(wp, gen);
                log("[Apps 20/7] Auto-replied 20/7 CONNECTED for " + replyPkg
                        + " (fpLen=" + (replyFp != null ? replyFp.length : 0) + ")");
            } catch (Exception e) {
                log("[Apps 20/7] 20/7 auto-reply failed: " + e.getMessage());
            }
        }, "XiaomiBandSpp-20-7");
        replyThread.setDaemon(true);
        replyThread.start();
    }

    private void handleIncomingAppMessage(byte[] tpaPayload) {
        if (tpaPayload == null || tpaPayload.length == 0) {
            return;
        }
        String json = extractAppMessageJson(tpaPayload);
        if (json != null && !json.isEmpty() && listener != null) {
            try {
                listener.onMessage(json);
            } catch (RuntimeException ignored) {
            }
        }
    }

    static String extractAppMessageJson(byte[] tpaPayload) {
        if (tpaPayload == null || tpaPayload.length == 0) {
            return null;
        }
        List<ProtoField> outer = parseProtoFields(tpaPayload);
        byte[] msgBytes = findBytesField(outer, 9);
        boolean isField9 = (msgBytes != null);
        if (msgBytes == null) msgBytes = findBytesField(outer, 8);
        if (msgBytes == null && !outer.isEmpty() && outer.get(0).wireType == 2) {
            msgBytes = outer.get(0).bytesValue;
        }
        if (msgBytes == null) {
            return null;
        }
        List<ProtoField> inner = parseProtoFields(msgBytes);
        byte[] f2 = findBytesField(inner, 2);
        byte[] f3 = findBytesField(inner, 3);
        byte[] data;
        if (isField9 && f2 != null && f3 == null) {
            data = f2;
        } else if (f3 != null) {
            data = f3;
        } else {
            data = f2;
        }
        return data != null ? new String(data, StandardCharsets.UTF_8) : null;
    }

    // =========================================================================
    // L1 / L2 Transport I/O
    // =========================================================================

    private boolean sendPlaintextPb(byte[] wearPacket, int gen) {
        byte[] l2 = new byte[2 + wearPacket.length];
        l2[0] = (byte) L2_CH_PB;
        l2[1] = (byte) L2_OP_WRITE;
        System.arraycopy(wearPacket, 0, l2, 2, wearPacket.length);
        return sendL1DataWithAck(l2, gen);
    }

    private boolean sendEncryptedPb(byte[] wearPacket, int gen) throws GeneralSecurityException {
        byte[] ek = encKey;
        if (ek == null || gen != sessionGen.get()) {
            return false;
        }
        byte[] cipher = aesCtrCrypt(ek, wearPacket);
        byte[] l2 = new byte[2 + cipher.length];
        l2[0] = (byte) L2_CH_PB;
        l2[1] = (byte) L2_OP_WRITE_ENC;
        System.arraycopy(cipher, 0, l2, 2, cipher.length);
        return sendL1DataWithAck(l2, gen);
    }

    private boolean sendL1DataWithAck(byte[] l2Payload, int gen) {
        synchronized (dataSendLock) {
            if (readerDead || closing || gen != sessionGen.get() || outStream == null) {
                return false;
            }
            int seq = txSeq.getAndIncrement() & 0xFF;
            byte[] frame = buildL1Frame(L1_TYPE_DATA, seq, l2Payload);

            for (int attempt = 0; attempt < L1_MAX_RETRIES; attempt++) {
                if (readerDead || closing || gen != sessionGen.get()) {
                    return false;
                }
                synchronized (ackLock) {
                    pendingAckSeq = seq;
                    ackResult = 0;
                }
                try {
                    writeRaw(frame);
                } catch (IOException e) {
                    log("[L1Start] L1 DATA write error: " + e.getMessage());
                    return false;
                }

                long deadline = System.currentTimeMillis() + L1_ACK_TIMEOUT_MS;
                synchronized (ackLock) {
                    while (!closing && !readerDead && gen == sessionGen.get() && ackResult == 0) {
                        long rem = deadline - System.currentTimeMillis();
                        if (rem <= 0) {
                            break;
                        }
                        try {
                            ackLock.wait(rem);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    }
                    int res = ackResult;
                    pendingAckSeq = -1;
                    if (res == 1) {
                        return true;
                    }
                    if (readerDead || closing || gen != sessionGen.get()) {
                        return false;
                    }
                }
                log("[L1Start] L1 DATA seq=" + seq + " retry " + (attempt + 1) + "/" + L1_MAX_RETRIES);
            }
            return false;
        }
    }

    private void onL1Ack(int seq, boolean ok, int gen) {
        if (gen != sessionGen.get()) {
            return;
        }
        synchronized (ackLock) {
            if (pendingAckSeq == seq) {
                ackResult = ok ? 1 : -1;
                ackLock.notifyAll();
            }
        }
    }

    private void sendL1Ack(int seq) {
        byte[] ack = {
                (byte) 0xA5, (byte) 0xA5, (byte) L1_TYPE_ACK, (byte) (seq & 0xFF),
                0x00, 0x00, 0x00, 0x00
        };
        try {
            writeRaw(ack);
        } catch (IOException ignored) {
        }
    }

    private void writeRaw(byte[] data) throws IOException {
        synchronized (rawWriteLock) {
            OutputStream os = outStream;
            if (os == null) {
                throw new IOException("Socket closed");
            }
            os.write(data);
            os.flush();
        }
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new EOFException("Unexpected EOF after " + off + "/" + len + " bytes");
            }
            off += n;
        }
        return buf;
    }

    private interface ByteSupplier {
        byte[] get();
    }

    private byte[] awaitWaiter(ByteSupplier supplier, long timeoutMs, int gen) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (waiterLock) {
            while (true) {
                byte[] val = supplier.get();
                if (val != null) {
                    return val;
                }
                if (readerDead || closing || gen != sessionGen.get()) {
                    return null;
                }
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) {
                    return null;
                }
                try {
                    waiterLock.wait(rem);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    private void wakeAllWaiters(int gen) {
        if (gen != sessionGen.get()) {
            return;
        }
        wakeAllWaiters();
    }

    private void wakeAllWaiters() {
        synchronized (ackLock) {
            ackLock.notifyAll();
        }
        synchronized (waiterLock) {
            waiterLock.notifyAll();
        }
    }

    private static void closeSocketQuietly(BluetoothSocket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    // =========================================================================
    // Bluetooth Device Discovery & Mi Fitness Credential Parser
    // =========================================================================

    /**
     * Scans bonded Bluetooth devices preferring "Band 11" > "Xiaomi Smart Band" > "Xiaomi".
     */
    static Credentials findBondedBand(Context context) {
        BluetoothDevice device = findBondedBandDevice(context);
        if (device == null) {
            return null;
        }
        String addr = device.getAddress() != null ? device.getAddress() : "";
        String name = safeDeviceName(device);
        return new Credentials(addr, "", name);
    }

    private static BluetoothDevice findBondedBandDevice(Context context) {
        BluetoothAdapter adapter = getBluetoothAdapter(context);
        if (adapter == null) {
            return null;
        }
        Set<BluetoothDevice> bonded;
        try {
            bonded = adapter.getBondedDevices();
        } catch (SecurityException e) {
            return null;
        }
        if (bonded == null || bonded.isEmpty()) {
            return null;
        }

        BluetoothDevice best = null;
        int bestScore = 0;
        for (BluetoothDevice d : bonded) {
            String name = safeDeviceName(d);
            String lower = name.toLowerCase(Locale.US);
            int score = 0;
            if (lower.contains("band 11")) {
                score = 300;
            } else if (lower.contains("xiaomi smart band")) {
                score = 200;
            } else if (lower.contains("xiaomi") || lower.contains("mi smart band")
                    || lower.contains("mi band")) {
                score = 100;
            }
            if (score > bestScore) {
                bestScore = score;
                best = d;
            }
        }
        return best;
    }

    private BluetoothDevice resolveDevice(String macOrSuffix) {
        BluetoothAdapter adapter = getBluetoothAdapter(context);
        if (adapter == null) {
            return null;
        }
        if (macOrSuffix != null && !macOrSuffix.trim().isEmpty()) {
            String clean = macOrSuffix.trim().toUpperCase(Locale.US);
            if (BluetoothAdapter.checkBluetoothAddress(clean)) {
                try {
                    return adapter.getRemoteDevice(clean);
                } catch (IllegalArgumentException ignored) {
                }
            }
            // Match partial/masked MAC suffix against bonded devices (e.g. XX:XX:XX:XX:B5:10 -> B5:10).
            try {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null) {
                    String tail = extractMacTail(clean);
                    for (BluetoothDevice d : bonded) {
                        String addr = d.getAddress();
                        if (addr != null && !tail.isEmpty()
                                && addr.toUpperCase(Locale.US).endsWith(tail)) {
                            return d;
                        }
                    }
                }
            } catch (SecurityException ignored) {
            }
        }
        return findBondedBandDevice(context);
    }

    static String extractMacTail(String macOrSuffix) {
        if (macOrSuffix == null) {
            return "";
        }
        String clean = macOrSuffix.trim().toUpperCase(Locale.US);
        String tail = clean.replaceAll("^(?:[X*]{2}:)+", "");
        return tail.replace("*", "");
    }

    private static BluetoothAdapter getBluetoothAdapter(Context context) {
        if (context != null) {
            BluetoothManager mgr = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
            if (mgr != null && mgr.getAdapter() != null) {
                return mgr.getAdapter();
            }
        }
        return BluetoothAdapter.getDefaultAdapter();
    }

    private static String safeDeviceName(BluetoothDevice d) {
        if (d == null) return "";
        try {
            String n = d.getName();
            return n != null ? n : "";
        } catch (SecurityException e) {
            return "";
        }
    }

    /**
     * Parses Mi Fitness log text for Xiaomi Band credentials.
     * Strictly matches {@code "encryptKey":"<32-hex>"} first (never matches
     * {@code beaconKey}, {@code irqKey}, or {@code token}).
     */
    static Credentials parseMiFitnessLog(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }

        Matcher keyMatcher = PAT_ENCRYPT_KEY.matcher(text);
        Credentials best = null;

        while (keyMatcher.find()) {
            String keyHex = keyMatcher.group(1).toLowerCase(Locale.US);
            int start = Math.max(0, keyMatcher.start() - 600);
            int end = Math.min(text.length(), keyMatcher.end() + 600);
            String window = text.substring(start, end);

            String mac = extractMac(window);
            if (mac == null) {
                mac = extractMac(text);
            }
            String name = extractDeviceName(window);
            if (name == null) {
                name = extractDeviceName(text);
            }
            if (name == null) {
                name = "Xiaomi Smart Band 11";
            }

            Credentials candidate = new Credentials(mac != null ? mac : "", keyHex, name);
            if (best == null || (isFullMac(candidate.mac) && !isFullMac(best.mac))) {
                best = candidate;
            }
            if (isFullMac(best.mac) && best.name.toLowerCase(Locale.US).contains("band 11")) {
                return best;
            }
        }

        return best;
    }

    /**
     * Parses Mi Fitness log bytes — automatically handles plain UTF-8 text,
     * ZIP archives (e.g. {@code XiaomiFit.device.log.zip}), and GZIP streams.
     */
    static Credentials parseMiFitnessBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }

        // ZIP archive?
        if (bytes.length >= 4 && bytes[0] == 'P' && bytes[1] == 'K'
                && bytes[2] == 0x03 && bytes[3] == 0x04) {
            Credentials best = null;
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (!entry.isDirectory()) {
                        String content = readStreamUtf8Capped(zis, 8 * 1024 * 1024);
                        Credentials c = parseMiFitnessLog(content);
                        if (c != null) {
                            if (best == null || (isFullMac(c.mac) && !isFullMac(best.mac))) {
                                best = c;
                            }
                            if (isFullMac(best.mac)) {
                                return best;
                            }
                        }
                    }
                    zis.closeEntry();
                }
            } catch (IOException ignored) {
            }
            return best;
        }

        // GZIP stream?
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0x1F && (bytes[1] & 0xFF) == 0x8B) {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
                return parseMiFitnessLog(readStreamUtf8Capped(gis, 8 * 1024 * 1024));
            } catch (IOException ignored) {
                return null;
            }
        }

        return parseMiFitnessLog(new String(bytes, StandardCharsets.UTF_8));
    }

    private static String extractMac(String text) {
        Matcher m1 = PAT_NAMED_MAC.matcher(text);
        if (m1.find()) {
            return m1.group(1).toUpperCase(Locale.US);
        }
        Matcher m2 = PAT_ANY_MAC.matcher(text);
        if (m2.find()) {
            return m2.group(1).toUpperCase(Locale.US);
        }
        Matcher m3 = PAT_PARTIAL_MAC.matcher(text);
        if (m3.find()) {
            return m3.group(1).trim().toUpperCase(Locale.US);
        }
        return null;
    }

    private static String extractDeviceName(String text) {
        Matcher m = PAT_DEVICE_NAME.matcher(text);
        if (m.find()) {
            String n = m.group(1).trim();
            if (!n.isEmpty()) {
                return n;
            }
        }
        return null;
    }

    private static boolean isFullMac(String mac) {
        return mac != null && PAT_ANY_MAC.matcher(mac).matches();
    }

    private static String readStreamUtf8Capped(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while (total < maxBytes && (n = in.read(buf, 0, Math.min(buf.length, maxBytes - total))) >= 0) {
            if (n > 0) {
                out.write(buf, 0, n);
                total += n;
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    // =========================================================================
    // Package-Private Static Crypto, Framing & Protobuf Primitives (JVM-Testable)
    // =========================================================================

    /**
     * CRC-16/ARC (poly 0xA001 reflected, init 0x0000, xorout 0x0000).
     * Check vector: {@code crc16Arc("123456789".getBytes()) == 0xBB3D}.
     */
    static int crc16Arc(byte[] data) {
        return data == null ? 0 : crc16Arc(data, 0, data.length);
    }

    static int crc16Arc(byte[] data, int off, int len) {
        int crc = 0x0000;
        for (int i = off; i < off + len; i++) {
            crc ^= (data[i] & 0xFF);
            for (int b = 0; b < 8; b++) {
                if ((crc & 1) != 0) {
                    crc = (crc >>> 1) ^ 0xA001;
                } else {
                    crc >>>= 1;
                }
            }
        }
        return crc & 0xFFFF;
    }

    /** Builds an 8-byte LE L1 SPP v2 frame: {@code A5 A5 | type|frx | seq | lenLE16 | crc16ArcLE16 | payload}. */
    static byte[] buildL1Frame(int typeAndFrx, int seq, byte[] payload) {
        int len = payload != null ? payload.length : 0;
        int crc = len > 0 ? crc16Arc(payload) : 0;
        byte[] frame = new byte[8 + len];
        frame[0] = (byte) 0xA5;
        frame[1] = (byte) 0xA5;
        frame[2] = (byte) (typeAndFrx & 0xFF);
        frame[3] = (byte) (seq & 0xFF);
        frame[4] = (byte) (len & 0xFF);
        frame[5] = (byte) ((len >>> 8) & 0xFF);
        frame[6] = (byte) (crc & 0xFF);
        frame[7] = (byte) ((crc >>> 8) & 0xFF);
        if (len > 0) {
            System.arraycopy(payload, 0, frame, 8, len);
        }
        return frame;
    }

    /** RFC 5869 HKDF-SHA256 (Extract + Expand). */
    static byte[] hkdfSha256(byte[] salt, byte[] ikm, byte[] info, int outLen)
            throws GeneralSecurityException {
        byte[] effectiveSalt = (salt != null && salt.length > 0) ? salt : new byte[32];
        byte[] prk = hmacSha256(effectiveSalt, ikm);

        byte[] infoBytes = info != null ? info : new byte[0];
        int n = (outLen + 31) / 32;
        if (n > 255) {
            throw new IllegalArgumentException("HKDF output length too large: " + outLen);
        }

        byte[] okm = new byte[outLen];
        byte[] prev = new byte[0];
        int pos = 0;
        for (int i = 1; i <= n; i++) {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(prev);
            mac.update(infoBytes);
            mac.update((byte) i);
            prev = mac.doFinal();
            int copy = Math.min(prev.length, outLen - pos);
            System.arraycopy(prev, 0, okm, pos, copy);
            pos += copy;
        }
        return okm;
    }

    static byte[] hmacSha256(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    /**
     * Pure-Java RFC 3610 AES-CCM encryption over standard {@code AES/ECB/NoPadding}
     * so it works identically on both Android API 31-35 and plain OpenJDK JVMs
     * (including 4-byte tags and 12-byte nonces).
     *
     * @return {@code ciphertext || tag} ({@code plaintext.length + tagLen} bytes)
     */
    static byte[] aesCcmEncrypt(byte[] key, byte[] nonce, byte[] plaintext, byte[] aad, int tagLen)
            throws GeneralSecurityException {
        if (nonce == null || nonce.length < 7 || nonce.length > 13) {
            throw new IllegalArgumentException("Invalid CCM nonce length");
        }
        if (tagLen < 4 || tagLen > 16 || (tagLen & 1) != 0) {
            throw new IllegalArgumentException("Invalid CCM tag length: " + tagLen);
        }

        byte[] pt = plaintext != null ? plaintext : new byte[0];
        byte[] ad = aad != null ? aad : new byte[0];
        int lField = 15 - nonce.length; // L in [2..8], L=3 for 12-byte nonce

        Cipher ecb = Cipher.getInstance("AES/ECB/NoPadding");
        ecb.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));

        // 1. CBC-MAC authentication tag T.
        byte[] b0 = new byte[16];
        int flags = ((ad.length > 0 ? 1 : 0) << 6)
                | (((tagLen - 2) / 2) << 3)
                | (lField - 1);
        b0[0] = (byte) flags;
        System.arraycopy(nonce, 0, b0, 1, nonce.length);
        long ptLen = pt.length;
        for (int i = 0; i < lField; i++) {
            b0[15 - i] = (byte) ((ptLen >>> (8 * i)) & 0xFFL);
        }

        byte[] x = ecb.doFinal(b0);

        if (ad.length > 0) {
            ByteArrayOutputStream aadBuf = new ByteArrayOutputStream(ad.length + 6);
            if (ad.length < 0xFF00) {
                aadBuf.write((ad.length >>> 8) & 0xFF);
                aadBuf.write(ad.length & 0xFF);
            } else {
                aadBuf.write(0xFF);
                aadBuf.write(0xFE);
                aadBuf.write((ad.length >>> 24) & 0xFF);
                aadBuf.write((ad.length >>> 16) & 0xFF);
                aadBuf.write((ad.length >>> 8) & 0xFF);
                aadBuf.write(ad.length & 0xFF);
            }
            aadBuf.write(ad, 0, ad.length);
            byte[] aadPadded = aadBuf.toByteArray();
            x = cbcMacBlocks(ecb, x, aadPadded);
        }

        if (pt.length > 0) {
            x = cbcMacBlocks(ecb, x, pt);
        }

        // 2. Counter-mode encryption of tag (A_0) and plaintext (A_1..).
        byte[] ctr = new byte[16];
        ctr[0] = (byte) (lField - 1);
        System.arraycopy(nonce, 0, ctr, 1, nonce.length);

        byte[] s0 = ecb.doFinal(ctr);
        byte[] out = new byte[pt.length + tagLen];

        long counter = 1L;
        for (int off = 0; off < pt.length; off += 16) {
            for (int i = 0; i < lField; i++) {
                ctr[15 - i] = (byte) ((counter >>> (8 * i)) & 0xFFL);
            }
            byte[] si = ecb.doFinal(ctr);
            int n = Math.min(16, pt.length - off);
            for (int j = 0; j < n; j++) {
                out[off + j] = (byte) (pt[off + j] ^ si[j]);
            }
            counter++;
        }

        for (int j = 0; j < tagLen; j++) {
            out[pt.length + j] = (byte) (x[j] ^ s0[j]);
        }
        return out;
    }

    private static byte[] cbcMacBlocks(Cipher ecb, byte[] x, byte[] data)
            throws GeneralSecurityException {
        byte[] block = new byte[16];
        for (int off = 0; off < data.length; off += 16) {
            int n = Math.min(16, data.length - off);
            for (int i = 0; i < 16; i++) {
                byte d = i < n ? data[off + i] : 0;
                block[i] = (byte) (x[i] ^ d);
            }
            x = ecb.doFinal(block);
        }
        return x;
    }

    /**
     * Post-auth SPP v2 per-packet {@code AES/CTR/NoPadding} with {@code IV = key}.
     * Symmetric for both TX ({@code encKey}) and RX ({@code decKey}).
     */
    static byte[] aesCtrCrypt(byte[] key, byte[] input) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(key));
        return cipher.doFinal(input);
    }

    /** Encodes a proto2 {@code WearPacket { 1: type, 2: id, <payloadFieldNum>: payloadBytes }}. */
    static byte[] encodeWearPacket(int type, int id, int payloadFieldNum, byte[] payloadBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(16 + (payloadBytes != null ? payloadBytes.length : 0));
        writeVarintField(out, 1, type);
        writeVarintField(out, 2, id);
        if (payloadFieldNum > 0 && payloadBytes != null) {
            writeLengthDelimited(out, payloadFieldNum, payloadBytes);
        }
        return out.toByteArray();
    }

    /** Decodes raw proto2 wire fields (varint, 64-bit, length-delimited, 32-bit). */
    static List<ProtoField> parseProtoFields(byte[] data) {
        return data == null ? new ArrayList<>() : parseProtoFields(data, 0, data.length);
    }

    static List<ProtoField> parseProtoFields(byte[] data, int off, int len) {
        List<ProtoField> out = new ArrayList<>();
        int pos = off;
        int end = off + len;

        while (pos < end) {
            long[] tagRes = readVarint(data, pos, end);
            if (tagRes == null) break;
            long tag = tagRes[0];
            pos = (int) tagRes[1];

            int fieldNum = (int) (tag >>> 3);
            int wireType = (int) (tag & 0x07);
            if (fieldNum <= 0) break;

            if (wireType == 0) {
                long[] v = readVarint(data, pos, end);
                if (v == null) break;
                out.add(new ProtoField(fieldNum, 0, v[0], null));
                pos = (int) v[1];
            } else if (wireType == 1) {
                if (pos + 8 > end) break;
                long v = 0;
                for (int i = 0; i < 8; i++) {
                    v |= ((long) (data[pos + i] & 0xFF)) << (8 * i);
                }
                out.add(new ProtoField(fieldNum, 1, v, Arrays.copyOfRange(data, pos, pos + 8)));
                pos += 8;
            } else if (wireType == 2) {
                long[] l = readVarint(data, pos, end);
                if (l == null) break;
                int blen = (int) l[0];
                pos = (int) l[1];
                if (blen < 0 || pos + blen > end) break;
                out.add(new ProtoField(fieldNum, 2, 0, Arrays.copyOfRange(data, pos, pos + blen)));
                pos += blen;
            } else if (wireType == 5) {
                if (pos + 4 > end) break;
                long v = (data[pos] & 0xFFL)
                        | ((data[pos + 1] & 0xFFL) << 8)
                        | ((data[pos + 2] & 0xFFL) << 16)
                        | ((data[pos + 3] & 0xFFL) << 24);
                out.add(new ProtoField(fieldNum, 5, v, Arrays.copyOfRange(data, pos, pos + 4)));
                pos += 4;
            } else {
                break;
            }
        }
        return out;
    }

    static byte[] hexToBytes(String hex) {
        if (hex == null || (hex.length() & 1) != 0) {
            throw new IllegalArgumentException("Hex string must have even length");
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hex char at " + (i * 2));
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    // =========================================================================
    // Protobuf & Utility Helpers
    // =========================================================================

    /**
     * Parses the SPP protocol version byte from a 7-byte SPP v1 header
     * ({@code channel, flags, lenLE16, opCode, serial, dataType}) and its payload.
     * Returns {@code -1} if the header or payload length is invalid.
     */
    static int parseSppV1Version(byte[] hdr7, byte[] payload) {
        if (hdr7 == null || hdr7.length < 7 || payload == null) {
            return -1;
        }
        int frameLen = (hdr7[2] & 0xFF) | ((hdr7[3] & 0xFF) << 8);
        if (frameLen < 3 || frameLen > 1024) {
            return -1;
        }
        int expectedPayloadLen = frameLen - 3;
        if (payload.length != expectedPayloadLen || payload.length == 0) {
            return -1;
        }
        return payload[0] & 0xFF;
    }

    /**
     * Parses the SPP protocol version byte from a complete SPP v1 frame
     * ({@code BA DC FE | hdr[7] | payload[len-3] | EF}).
     */
    static int parseSppV1FrameVersion(byte[] fullFrame) {
        if (fullFrame == null || fullFrame.length < 11) {
            return -1;
        }
        if ((fullFrame[0] & 0xFF) != 0xBA
                || (fullFrame[1] & 0xFF) != 0xDC
                || (fullFrame[2] & 0xFF) != 0xFE) {
            return -1;
        }
        if ((fullFrame[fullFrame.length - 1] & 0xFF) != 0xEF) {
            return -1;
        }
        byte[] hdr7 = Arrays.copyOfRange(fullFrame, 3, 10);
        int frameLen = (hdr7[2] & 0xFF) | ((hdr7[3] & 0xFF) << 8);
        if (frameLen < 3 || frameLen > 1024) {
            return -1;
        }
        int payloadLen = frameLen - 3;
        if (fullFrame.length != 3 + 7 + payloadLen + 1) {
            return -1;
        }
        byte[] payload = Arrays.copyOfRange(fullFrame, 10, 10 + payloadLen);
        return parseSppV1Version(hdr7, payload);
    }

    /**
     * Builds a MASS upload blob:
     * {@code [0x00][0x40][md5(16)][sliceData.length u32 LE][sliceData][crc32(header+data) u32 LE]}.
     */
    static byte[] buildMassBlob(byte[] rpkBytes, int offset) {
        byte[] src = rpkBytes != null ? rpkBytes : new byte[0];
        int safeOffset = Math.max(0, Math.min(offset, src.length));
        byte[] sliceData = Arrays.copyOfRange(src, safeOffset, src.length);
        byte[] md5Hash;
        try {
            md5Hash = md5(src);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }

        ByteArrayOutputStream headerAndDataBuf = new ByteArrayOutputStream(22 + sliceData.length);
        headerAndDataBuf.write(0x00);
        headerAndDataBuf.write(MASS_DATA_TYPE_RPK);
        headerAndDataBuf.write(md5Hash, 0, md5Hash.length);
        writeIntLE(headerAndDataBuf, sliceData.length);
        headerAndDataBuf.write(sliceData, 0, sliceData.length);
        byte[] headerAndData = headerAndDataBuf.toByteArray();

        long blobCrc = BandProtocol.crc32(headerAndData);
        ByteArrayOutputStream massBlob = new ByteArrayOutputStream(headerAndData.length + 4);
        massBlob.write(headerAndData, 0, headerAndData.length);
        writeIntLE(massBlob, (int) blobCrc);
        return massBlob.toByteArray();
    }

    static byte[] encodeBasicInfo(String pkg, byte[] fp) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeString(out, 1, pkg);
        writeLengthDelimited(out, 2, fp == null ? new byte[0] : fp);
        return out.toByteArray();
    }

    /** Encodes ThirdpartyApp { 2: AppInstaller.Request { 1: pkg, 2: versionCode, 3: packageSize } }. */
    static byte[] encodeTpaInstallRequest(String pkg, int versionCode, int packageSize) {
        byte[] installReq = concat(
                encodeString(1, pkg),
                encodeVarintField(2, Integer.toUnsignedLong(versionCode)),
                encodeVarintField(3, Integer.toUnsignedLong(packageSize)));
        return encodeLengthDelimited(2, installReq);
    }

    /** Encodes ThirdpartyApp { 6: LaunchInfo { 1: BasicInfo { 1: pkg, 2: fp }, 2: uri } }. */
    static byte[] encodeTpaLaunchApp(String pkg, byte[] fp, String uri) {
        byte[] info = encodeBasicInfo(pkg, fp);
        byte[] launchInfo = concat(
                encodeLengthDelimited(1, info),
                encodeString(2, uri != null ? uri : ""));
        return encodeLengthDelimited(6, launchInfo);
    }

    /** Encodes ThirdpartyApp { 8: PhoneAppStatus { 1: BasicInfo { 1: pkg, 2: fp }, 2: status } }. */
    static byte[] encodeTpaPhoneAppStatus(String pkg, byte[] fp, int status) {
        byte[] basicInfo = encodeBasicInfo(pkg, fp);
        byte[] phoneAppStatus = concat(
                encodeLengthDelimited(1, basicInfo),
                encodeVarintField(2, status));
        return encodeLengthDelimited(8, phoneAppStatus);
    }

    /** Encodes MessageContent { 1: BasicInfo { 1: pkg, 2: fp }, 2: content }. */
    static byte[] encodeTpaMessage(String pkg, byte[] fp, byte[] content) {
        byte[] basicInfo = encodeBasicInfo(pkg, fp);
        byte[] data = content != null ? content : new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream(16 + basicInfo.length + data.length);
        writeLengthDelimited(out, 1, basicInfo);
        writeLengthDelimited(out, 2, data);
        return out.toByteArray();
    }

    private static byte[] encodeVarintField(int fieldNum, long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(12);
        writeVarintField(out, fieldNum, value);
        return out.toByteArray();
    }

    private static byte[] encodeString(int fieldNum, String value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeString(out, fieldNum, value);
        return out.toByteArray();
    }

    static byte[] encodeLengthDelimited(int fieldNum, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(10 + value.length);
        writeLengthDelimited(out, fieldNum, value);
        return out.toByteArray();
    }

    private static void writeVarintField(ByteArrayOutputStream out, int fieldNum, long value) {
        writeVarint(out, ((long) fieldNum << 3));
        writeVarint(out, value);
    }

    private static void writeString(ByteArrayOutputStream out, int fieldNum, String s) {
        writeLengthDelimited(out, fieldNum, s.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeLengthDelimited(ByteArrayOutputStream out, int fieldNum, byte[] b) {
        writeVarint(out, ((long) fieldNum << 3) | 2L);
        writeVarint(out, b.length);
        out.write(b, 0, b.length);
    }

    private static void writeVarint(ByteArrayOutputStream out, long v) {
        long u = v;
        while ((u & ~0x7FL) != 0L) {
            out.write((int) ((u & 0x7FL) | 0x80L));
            u >>>= 7;
        }
        out.write((int) u);
    }

    private static long[] readVarint(byte[] data, int pos, int end) {
        long result = 0;
        int shift = 0;
        while (pos < end && shift < 64) {
            int b = data[pos++] & 0xFF;
            result |= ((long) (b & 0x7F)) << shift;
            if ((b & 0x80) == 0) {
                return new long[]{result, pos};
            }
            shift += 7;
        }
        return null;
    }

    private static long findVarintField(List<ProtoField> fields, int fieldNum, long defVal) {
        for (ProtoField f : fields) {
            if (f.fieldNumber == fieldNum && f.wireType == 0) {
                return f.varintValue;
            }
        }
        return defVal;
    }

    private static byte[] findBytesField(List<ProtoField> fields, int fieldNum) {
        for (ProtoField f : fields) {
            if (f.fieldNumber == fieldNum && f.wireType == 2) {
                return f.bytesValue;
            }
        }
        return null;
    }

    private static String findStringField(List<ProtoField> fields, int fieldNum) {
        byte[] b = findBytesField(fields, fieldNum);
        return b != null ? new String(b, StandardCharsets.UTF_8) : null;
    }

    private static int extractFirstVarint(byte[] tpaPayload, int defVal) {
        List<ProtoField> outer = parseProtoFields(tpaPayload);
        for (ProtoField f : outer) {
            if (f.wireType == 2 && f.bytesValue != null) {
                List<ProtoField> inner = parseProtoFields(f.bytesValue);
                for (ProtoField in : inner) {
                    if (in.wireType == 0) {
                        return (int) in.varintValue;
                    }
                }
            } else if (f.wireType == 0) {
                return (int) f.varintValue;
            }
        }
        return defVal;
    }

    static int extractInstallResultCode(byte[] tpaPayload) {
        if (tpaPayload == null || tpaPayload.length == 0) {
            return -1;
        }
        List<ProtoField> outer = parseProtoFields(tpaPayload);
        byte[] resBytes = findBytesField(outer, 4);
        if (resBytes != null) {
            List<ProtoField> inner = parseProtoFields(resBytes);
            long c1 = findVarintField(inner, 1, -1);
            if (c1 >= 0) {
                return (int) c1;
            }
        }
        for (ProtoField f : outer) {
            if (f.wireType == 2 && f.bytesValue != null) {
                List<ProtoField> inner = parseProtoFields(f.bytesValue);
                long c1 = findVarintField(inner, 1, -1);
                if (c1 >= 0) {
                    return (int) c1;
                }
            } else if (f.wireType == 0) {
                return (int) f.varintValue;
            }
        }
        return 0;
    }

    private static final class ManifestMeta {
        final String pkg;
        final int versionCode;

        ManifestMeta(String pkg, int versionCode) {
            this.pkg = pkg;
            this.versionCode = versionCode;
        }
    }

    private static ManifestMeta parseRpkManifest(byte[] rpkBytes) {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(rpkBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (!entry.isDirectory() && (name.equals("manifest.json") || name.endsWith("/manifest.json"))) {
                    String jsonText = readStreamUtf8Capped(zis, 256 * 1024);
                    JSONObject obj = new JSONObject(jsonText);
                    String pkg = obj.optString("package", BAND_APP_PACKAGE);
                    int vc = obj.optInt("versionCode", 114514);
                    return new ManifestMeta(pkg, vc);
                }
                zis.closeEntry();
            }
        } catch (IOException | JSONException ignored) {
        }
        return null;
    }

    private static byte[] md5(byte[] data) throws GeneralSecurityException {
        MessageDigest md = MessageDigest.getInstance("MD5");
        return md.digest(data);
    }

    private static void writeIntLE(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) {
            if (p != null) total += p.length;
        }
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] p : parts) {
            if (p != null && p.length > 0) {
                System.arraycopy(p, 0, out, pos, p.length);
                pos += p.length;
            }
        }
        return out;
    }

    private static boolean isPrintableAscii(byte[] b) {
        if (b == null || b.length == 0) return false;
        for (byte c : b) {
            int u = c & 0xFF;
            if (u < 0x20 || u > 0x7E) return false;
        }
        return true;
    }

    private static String bytesToHexPrefix(byte[] data, int maxLen) {
        if (data == null || data.length == 0) {
            return "<empty>";
        }
        int n = Math.min(data.length, maxLen);
        StringBuilder sb = new StringBuilder(n * 3 + 4);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(' ');
            int v = data[i] & 0xFF;
            sb.append(HEX_CHARS[v >>> 4]).append(HEX_CHARS[v & 0x0F]);
        }
        if (data.length > n) {
            sb.append(" ...");
        }
        return sb.toString();
    }

    private void setState(int newState, String msg, int gen) {
        if (gen != sessionGen.get()) {
            return;
        }
        setStateForce(newState, msg);
    }

    private void setStateForce(int newState, String msg) {
        state = newState;
        if (listener != null) {
            try {
                listener.onStateChanged(newState, msg != null ? msg : "");
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void log(String line) {
        if (line == null) {
            return;
        }
        try {
            Log.i("XiaomiBandSpp", line);
        } catch (Throwable ignored) {
        }
        if (listener != null) {
            try {
                listener.onLog(line);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void notifyInstallProgress(int pct, String status) {
        if (listener != null) {
            try {
                listener.onInstallProgress(pct, status != null ? status : "");
            } catch (RuntimeException ignored) {
            }
        }
    }
}
