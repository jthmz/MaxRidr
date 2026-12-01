package com.maxapacity.ride;

import android.app.*;
import android.content.*;
import android.net.*;
import android.net.nsd.*;
import android.os.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.security.SecureRandom;

/** A rider opts in on the home phone. Listen only on its current Wi-Fi address. */
public final class PhoneDeck extends Service {
    static volatile String address = "";
    static volatile String status = "Starting receiver";
    static volatile boolean running;
    private static final SecureRandom random = new SecureRandom();
    private static String code = "";
    private static long expires;
    private static int attempts;
    private volatile boolean closing;
    private volatile ServerSocket listener;
    private final ExecutorService workers = new ThreadPoolExecutor(0, 6, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>());

    static synchronized String newCode() {
        code = String.format(Locale.US, "%06d", random.nextInt(1000000));
        expires = SystemClock.elapsedRealtime() + 300000;
        attempts = 5;
        return code;
    }

    static synchronized boolean acceptCode(String guess) {
        if (attempts <= 0 || SystemClock.elapsedRealtime() >= expires) return false;
        attempts--;
        if (!code.equals(guess)) return false;
        attempts = 0;
        return true;
    }

    /** A riding phone this Deck lets in. */
    static final class Phone {
        /** What its key comes to once hashed: also the name of the folder its rides are kept in. */
        final String id;
        final String name;
        /** When it was paired, or 0 for one paired before that was kept. */
        final long pairedAt;
        /** When it last came to send rides, or 0 if it never has. */
        final long seenAt;

        Phone(String id, String name, long pairedAt, long seenAt) {
            this.id = id;
            this.name = name;
            this.pairedAt = pairedAt;
            this.seenAt = seenAt;
        }
    }

    /** The inbox is on screen, so a ride that lands needs no notice left for it. */
    static volatile boolean watched;
    /** The riding phone that paired last, for the screen showing the code to say so. */
    static volatile String lastPaired = "";
    private static final java.util.concurrent.atomic.AtomicLong pairings =
            new java.util.concurrent.atomic.AtomicLong();

    /** Goes up each time a riding phone is paired. */
    static long pairings() {
        return pairings.get();
    }

    /**
     * Lets a riding phone in from now on and keeps what it calls itself.
     *
     * @param id what {@link PhoneDeckRequest} makes of the key it was handed
     * @return false if that could not be kept, in which case it is not paired
     */
    static boolean pair(Context context, String id, String name) {
        String called = name == null ? "" : name.trim();
        if (called.length() > 80) called = called.substring(0, 80);
        SharedPreferences.Editor keep = context.getSharedPreferences("home-deck", 0).edit()
                .putBoolean("paired-" + id, true).putLong("since-" + id, System.currentTimeMillis());
        if (!called.isEmpty()) keep.putString("device-" + id, called);
        if (!keep.commit()) return false;
        lastPaired = called.isEmpty() ? "your riding phone" : called;
        pairings.incrementAndGet();
        return true;
    }

    /** The riding phones paired with this Deck: the one seen most recently first. */
    static List<Phone> phones(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("home-deck", 0);
        List<Phone> out = new ArrayList<>();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (!entry.getKey().startsWith("paired-") || !Boolean.TRUE.equals(entry.getValue())) continue;
            String id = entry.getKey().substring("paired-".length());
            out.add(new Phone(id, prefs.getString("device-" + id, "Riding phone"),
                    prefs.getLong("since-" + id, 0), prefs.getLong("seen-" + id, 0)));
        }
        out.sort((a, b) -> a.seenAt != b.seenAt ? Long.compare(b.seenAt, a.seenAt)
                : a.pairedAt != b.pairedAt ? Long.compare(b.pairedAt, a.pairedAt)
                : a.id.compareTo(b.id));
        return out;
    }

    /** Stops letting a riding phone in. The rides it sent stay, and so does its name. */
    static void unpair(Context context, String id) {
        context.getSharedPreferences("home-deck", 0).edit().remove("paired-" + id).apply();
    }

    /** Takes an {@link #unpair} back: the phone's key works again. */
    static void repair(Context context, String id) {
        context.getSharedPreferences("home-deck", 0).edit().putBoolean("paired-" + id, true).apply();
    }

    static void enable(Context context, boolean enabled) {
        context.getSharedPreferences("home-deck", 0).edit().putBoolean("enabled", enabled).apply();
        Intent service = new Intent(context, PhoneDeck.class);
        if (enabled) context.startForegroundService(service);
        else context.stopService(service);
    }

    public static final class BootReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                    && context.getSharedPreferences("home-deck", 0).getBoolean("enabled", false)) {
                context.startForegroundService(new Intent(context, PhoneDeck.class));
            }
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("phone-deck", "Home Deck",
                NotificationManager.IMPORTANCE_LOW));
        startForeground(8791, new Notification.Builder(this, "phone-deck")
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle("This phone is your home Deck")
                .setContentText("Receiving paired riders on Wi-Fi").setOngoing(true).build());
        address = "";
        status = "Starting receiver";
        running = true;
        new Thread(this::receive, "home-deck").start();
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) { return START_STICKY; }

    @Override public void onDestroy() {
        closing = true;
        running = false;
        synchronized (PhoneDeck.class) { attempts = 0; }
        ServerSocket server = listener;
        if (server != null) try { server.close(); } catch (IOException ignored) {}
        workers.shutdownNow();
        super.onDestroy();
    }

    private InetAddress wifiAddress() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        Network network = cm.getActiveNetwork();
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null;
        LinkProperties link = cm.getLinkProperties(network);
        if (link != null) for (LinkAddress item : link.getLinkAddresses()) {
            if (item.getAddress() instanceof Inet4Address) return item.getAddress();
        }
        return null;
    }

    private void receive() {
        while (!closing) {
            InetAddress ip = wifiAddress();
            if (ip == null) status = "Waiting for Wi-Fi";
            else try (ServerSocket server = new ServerSocket()) {
                listener = server;
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(ip, 8791));
                server.setSoTimeout(2000);
                NsdManager nsd = getSystemService(NsdManager.class);
                NsdServiceInfo info = new NsdServiceInfo();
                info.setServiceName("MAXAPACITY Phone Deck");
                info.setServiceType("_maxdeck._tcp");
                info.setPort(8791);
                NsdManager.RegistrationListener registration = new NsdManager.RegistrationListener() {
                    public void onServiceRegistered(NsdServiceInfo s) {}
                    public void onServiceUnregistered(NsdServiceInfo s) {}
                    public void onRegistrationFailed(NsdServiceInfo s, int error) {}
                    public void onUnregistrationFailed(NsdServiceInfo s, int error) {}
                };
                nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration);
                try {
                    address = ip.getHostAddress() + ":8791";
                    status = "Ready to receive";
                    while (!closing && ip.equals(wifiAddress())) {
                        try {
                            Socket socket = server.accept();
                            if (ip.equals(socket.getInetAddress())) socket.close();
                            else try {
                                workers.execute(() -> PhoneDeckRequest.handle(this, socket));
                            } catch (RejectedExecutionException busy) { socket.close(); }
                        } catch (SocketTimeoutException ignored) {}
                    }
                } finally {
                    address = "";
                    status = "Waiting for Wi-Fi";
                    nsd.unregisterService(registration);
                }
            } catch (IOException | RuntimeException e) {
                status = "Retrying Wi-Fi";
            }
            if (!closing) SystemClock.sleep(2000);
        }
    }
}
