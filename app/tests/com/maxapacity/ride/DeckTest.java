package com.maxapacity.ride;

import static org.junit.Assert.*;

import android.content.Context;
import android.location.Location;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * The link to the Deck, end to end against a stand-in Deck on this machine:
 * the phone is let in over the cable, pairs with the code on the network,
 * sends each ride home once, and waits when home is not in reach.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class DeckTest {

  Context c;
  FakeDeck fake;
  /** Other things on the network that pick up but are not a Deck. */
  final List<ServerSocket> others = new ArrayList<>();

  @Before public void setUp() {
    c = RuntimeEnvironment.getApplication();
    Units.prefs(c).edit().clear().apply();
    c.getSharedPreferences("home-deck", 0).edit().clear().apply();
    File[] rides = RideStore.dir(c).listFiles();
    if (rides != null) for (File f : rides) f.delete();
    // What one test leaves in the app's own memory is not the next one's business.
    DeckJob.running = 0;
    PhoneDeck.watched = false;
    c.getSystemService(android.app.NotificationManager.class).cancelAll();
    c.getSystemService(android.app.job.JobScheduler.class).cancelAll();
  }

  @After public void tearDown() throws IOException {
    if (fake != null) fake.stop();
    for (ServerSocket s : others) s.close();
    Deck.usb = DeckLink.USB;
    Deck.neighbours = null;
  }

  @Test public void freshPhoneDeckPairsAndReceivesOnce() throws Exception {
    try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
      Thread receiver = new Thread(() -> {
        try {
          while (!server.isClosed()) PhoneDeckRequest.handle(c, server.accept());
        } catch (IOException closed) { /* test finished */ }
      });
      receiver.setDaemon(true);
      receiver.start();
      String address = "127.0.0.1:" + server.getLocalPort();
      assertEquals(DeckLink.UNPAIRED, DeckLink.probe(address, "").result);
      String code = PhoneDeck.newCode();
      DeckLink.Pairing pair = DeckLink.pair(address, code, "Bike");
      assertTrue(pair.ok);
      assertFalse(DeckLink.pair(address, code, "Other").ok);
      assertTrue(DeckLink.probe(address, pair.key).uploads);
      byte[] bytes = "<gpx/>".getBytes(StandardCharsets.UTF_8);
      DeckLink.Item item = new DeckLink.Item("ride.gpx", bytes.length, 0, "ride",
              () -> new java.io.ByteArrayInputStream(bytes));
      List<DeckLink.Item> items = java.util.Collections.singletonList(item);
      assertEquals(1, DeckLink.send(address, pair.key, "Bike", items).sentNow);
      DeckLink.Outcome repeat = DeckLink.send(address, pair.key, "Bike", items);
      assertEquals(0, repeat.sentNow);
      assertTrue(repeat.onMac.contains(item.name));
      android.content.SharedPreferences receipt = c.getSharedPreferences("home-deck", 0);
      assertEquals(0L, receipt.getLong("last-ride-at", 0));
      DeckLink.Item summary = new DeckLink.Item("ride.json", 2, 0, "ride",
              () -> new java.io.ByteArrayInputStream(new byte[]{123, 125}));
      items = java.util.Arrays.asList(item, summary);
      assertEquals(1, DeckLink.send(address, pair.key, "Bike", items).sentNow);
      long completed = receipt.getLong("last-ride-at", 0);
      assertTrue(completed > 0);
      assertEquals(0, DeckLink.send(address, pair.key, "Bike", items).sentNow);
      assertEquals(completed, receipt.getLong("last-ride-at", 0));
      File root = c.getExternalFilesDir("Received rides");
      try (java.util.stream.Stream<java.nio.file.Path> paths = Files.walk(root.toPath())) {
        assertArrayEquals(bytes, Files.readAllBytes(paths.filter(path ->
                path.getFileName().toString().equals(item.name)).findFirst().get()));
      }
    }
  }

  @Test public void twoRidesReachPhoneInboxOnceAfterWifiDropsMidUpload() throws Exception {
    List<String> names = seedRides(2);
    FakeDeck.onWifi(c);
    Deck.usb = "127.0.0.1:1";
    java.util.concurrent.atomic.AtomicBoolean offline = new java.util.concurrent.atomic.AtomicBoolean();
    java.util.Map<String,Integer> puts = new java.util.concurrent.ConcurrentHashMap<>();
    try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
      Thread receiver = new Thread(() -> {
        try {
          while (!server.isClosed()) {
            try (Socket peer = server.accept()) {
              if (offline.get()) continue;
              InputStream body = peer.getInputStream();
              ByteArrayOutputStream head = new ByteArrayOutputStream();
              int tail = 0;
              while (head.size() < 16384 && tail != 0x0d0a0d0a) {
                int b = body.read();
                if (b < 0) break;
                head.write(b);
                tail = (tail << 8) | b;
              }
              String first = head.toString("UTF-8").split("\r\n")[0];
              if (first.startsWith("PUT ")) {
                String name = android.net.Uri.parse(first.split(" ")[1]).getQueryParameter("name");
                int attempt = puts.merge(name, 1, Integer::sum);
                if (name.equals(names.get(1)) && attempt == 1) {
                  int half = (int) new File(RideStore.dir(c), name).length() / 2;
                  byte[] partial = new byte[half];
                  new java.io.DataInputStream(body).readFully(partial);
                  body = new ByteArrayInputStream(partial);
                  peer.close();
                  offline.set(true);
                }
              }
              InputStream request = new SequenceInputStream(new ByteArrayInputStream(head.toByteArray()), body);
              PhoneDeckRequest.handle(c, new Socket() {
                @Override public InputStream getInputStream() { return request; }
                @Override public OutputStream getOutputStream() throws IOException {
                  return peer.isClosed() ? new ByteArrayOutputStream() : peer.getOutputStream();
                }
                @Override public void setSoTimeout(int ms) throws java.net.SocketException {
                  if (!peer.isClosed()) peer.setSoTimeout(ms);
                }
              });
            }
          }
        } catch (IOException closed) { /* The fixture closes its listener at teardown. */ }
      });
      receiver.setDaemon(true);
      receiver.start();
      Deck d = Deck.start(c);
      d.useAddress("127.0.0.1:" + server.getLocalPort(), (ok, message) -> {});
      until("home Deck discovery", () -> d.state() == Deck.FOUND);
      d.pair(PhoneDeck.newCode(), (ok, message) -> {});
      until("one acknowledged ride and a dropped upload", () -> offline.get() && onMac() == 1);
      assertEquals(1, DeckInbox.load(c).size());
      assertEquals(1, d.ridesWaiting());
      offline.set(false);
      ShadowLooper.idleMainLooper(25, TimeUnit.SECONDS);
      d.refresh();
      until("automatic retry after reconnect", () -> onMac() == 2);
      assertEquals(0, d.ridesWaiting());
      assertEquals(true, offload(d)[0]);
      List<DeckInbox.Ride> received = DeckInbox.load(c);
      assertEquals(2, received.size());
      for (int i = 0; i < 2; i++) {
        String name = names.get(i);
        assertEquals(name, received.get(i).stats.getString("file"));
        assertArrayEquals(Files.readAllBytes(new File(RideStore.dir(c), name).toPath()),
                Files.readAllBytes(received.get(i).route.toPath()));
        assertEquals(Integer.valueOf(i + 1), puts.get(name));
        assertEquals(Integer.valueOf(1), puts.get(name.replace(".gpx", ".json")));
      }
      try (java.util.stream.Stream<java.nio.file.Path> paths =
              Files.walk(c.getExternalFilesDir("Received rides").toPath())) {
        assertEquals(4L, paths.filter(Files::isRegularFile).count());
      }
    }
  }

  /** Lets the background thread and the main thread's queue both move on. */
  static void until(String what, BooleanSupplier ok) throws Exception {
    for (int i = 0; i < 600 && !ok.getAsBoolean(); i++) {
      Thread.sleep(20);
      ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
    }
    assertTrue("timed out waiting for " + what, ok.getAsBoolean());
  }

  /** Saved rides, the way the recorder leaves them. */
  List<String> seedRides(int n) throws Exception {
    File dir = RideStore.dir(c);
    dir.mkdirs();
    JSONArray rides = new JSONArray();
    List<String> names = new ArrayList<>();
    for (int r = 0; r < n; r++) {
      List<RideState.Point> track = new ArrayList<>();
      for (int i = 0; i < 60; i++) {
        Location l = new Location("gps");
        l.setLatitude(40.56 + i * 0.0002);
        l.setLongitude(-111.63 + r * 0.01);
        l.setTime(1795478000000L + i * 1000L);
        track.add(new RideState.Point(l));
      }
      long start = 1795478000000L - (r + 1) * 86400000L - r * 61000L;
      File gpx = GpxWriter.write(dir, start, track);
      names.add(gpx.getName());
      rides.put(new JSONObject().put("start", start).put("file", gpx.getName())
          .put("distanceM", 9650.0 + 4100 * r).put("movingMs", 1490000L).put("elapsedMs", 1620000L)
          .put("topMps", 15.1).put("climbM", 96.0).put("stops", 2).put("leanLeft", 31).put("leanRight", 27)
          .put("strava", "uploaded"));
    }
    try (FileOutputStream out = new FileOutputStream(new File(dir, "index.json"))) {
      out.write(rides.toString().getBytes(StandardCharsets.UTF_8));
    }
    return names;
  }

  int onMac() {
    JSONArray rides = RideStore.load(c);
    int n = 0;
    for (int i = 0; i < rides.length(); i++) {
      if (RideStore.ON_MAC.equals(rides.optJSONObject(i).optString("deck"))) n++;
    }
    return n;
  }

  /** Runs an offload and waits for its answer: {ok, message}. */
  Object[] offload(Deck d) throws Exception {
    final Object[] answer = {null, null};
    d.offload((ok, message) -> {
      answer[0] = ok;
      answer[1] = message;
    });
    until("the offload to finish", () -> answer[0] != null);
    return answer;
  }

  @Test public void overTheCableNothingIsTypedAndEachRideGoesHomeOnce() throws Exception {
    fake = new FakeDeck(false);
    Deck.usb = fake.address();
    List<String> names = seedRides(3);
    Deck d = Deck.start(c);
    assertFalse(d.everLinked());

    Object[] first = offload(d);
    assertEquals("first offload: " + first[1], true, first[0]);
    assertEquals(Deck.LINKED, d.state());
    assertTrue(d.viaUsb());
    assertTrue(d.everLinked());
    assertEquals("a track and its numbers for each ride", 6, fake.stored.size());
    for (String name : names) {
      byte[] onPhone = Files.readAllBytes(new File(RideStore.dir(c), name).toPath());
      assertArrayEquals(name + " arrived byte for byte", onPhone, fake.stored.get(name));
      JSONObject numbers = new JSONObject(new String(
          fake.stored.get(name.replace(".gpx", ".json")), StandardCharsets.UTF_8));
      assertEquals(name, numbers.getString("file"));
      assertEquals(31, numbers.getInt("leanLeft"));
      assertFalse("how it fared on Strava is the phone's business", numbers.has("strava"));
    }
    for (String arrival : fake.arrivals) assertTrue(arrival, arrival.startsWith("ride from "));
    assertEquals(3, onMac());

    int before = fake.puts;
    Object[] second = offload(d);
    assertEquals(true, second[0]);
    assertEquals("nothing travels twice", before, fake.puts);
  }

  @Test public void onTheNetworkItAsksForTheCodeOnceThenSendsWithItsKey() throws Exception {
    fake = new FakeDeck(true);
    fake.code = "424242";
    Deck.usb = "127.0.0.1:1";           // no cable
    FakeDeck.onWifi(c);
    seedRides(2);
    final Deck d = Deck.start(c);

    final Object[] looked = {null, null};
    d.useAddress("http://" + fake.address() + "/#424242", (ok, message) -> {
      looked[0] = ok;
      looked[1] = message;
    });
    until("the Deck to be found", () -> looked[0] != null);
    assertEquals("found, and nothing to say but ask for the code: " + looked[1], true, looked[0]);
    assertNull(looked[1]);
    assertEquals(Deck.FOUND, d.state());
    assertFalse(d.everLinked());

    final Object[] wrong = {null, null};
    d.pair("000000", (ok, message) -> {
      wrong[0] = ok;
      wrong[1] = message;
    });
    until("the wrong code to be refused", () -> wrong[0] != null);
    assertEquals(false, wrong[0]);
    assertEquals("That is not the code on the Deck", wrong[1]);

    final Object[] right = {null, null};
    d.pair("424242", (ok, message) -> {
      right[0] = ok;
      right[1] = message;
    });
    until("pairing", () -> right[0] != null && d.state() == Deck.LINKED);
    assertEquals(true, right[0]);
    assertEquals(fake.key, d.requestKey());
    assertFalse(d.viaUsb());

    Object[] sent = offload(d);
    assertEquals("offload: " + sent[1], true, sent[0]);
    assertEquals(4, fake.stored.size());
    assertEquals(2, onMac());

    // Forgotten on the phone: the Deck is still there, and wants its code again.
    final String key = d.key();
    d.forget();
    until("the Deck to want its code again", () -> d.state() == Deck.FOUND);
    assertEquals("", d.requestKey());
    // And taken back while the Deck still knows this phone: linked again, no new code.
    d.remember(key);
    until("the forget to be undone", () -> d.state() == Deck.LINKED);
    assertEquals(fake.key, d.requestKey());
  }

  @Test public void aDeckTheNetworkHidesIsFoundByAskingTheNetwork() throws Exception {
    fake = new FakeDeck(true);
    fake.code = "424242";
    Deck.usb = "127.0.0.1:1";           // no cable
    FakeDeck.onWifi(c);
    final int[] asked = {0};
    Deck.neighbours = () -> {
      asked[0]++;
      return java.util.Arrays.asList("127.0.0.1:2", fake.address(), "127.0.0.1:3");
    };
    final Deck d = Deck.start(c);
    d.refresh();
    until("the first look to find nothing", () -> d.state() == Deck.NOT_FOUND);
    assertEquals("the network is not asked until someone wants the Deck", 0, asked[0]);

    d.search(true);
    assertTrue(d.searching());
    until("the search to find it", () -> d.state() == Deck.FOUND);
    assertFalse(d.searching());
    assertEquals(fake.address(), d.address());
    assertEquals("Found a Deck at " + fake.address(), d.searchNote());
    assertEquals(1, asked[0]);

    final Object[] right = {null};
    d.pair("424242", (ok, message) -> right[0] = ok);
    until("pairing", () -> right[0] != null && d.state() == Deck.LINKED);

    String report = d.report();
    assertTrue(report, report.contains("Link: linked at " + fake.address()));
    assertTrue(report, report.contains("Searching 3 addresses on this network"));
    assertTrue(report, report.contains("Paired key on this phone: yes"));
    assertFalse("the key itself is never in the report", report.contains(fake.key));
  }

  @Test public void aDeckThatMovedIsFoundAgainByItselfButOnlyOncePerNetwork() throws Exception {
    fake = new FakeDeck(true);
    fake.code = "424242";
    Deck.usb = "127.0.0.1:1";
    FakeDeck.onWifi(c);
    final Deck d = Deck.start(c);
    final Object[] looked = {null};
    d.useAddress(fake.address(), (ok, message) -> looked[0] = ok);
    until("the Deck to be found", () -> looked[0] != null);
    final Object[] paired = {null};
    d.pair("424242", (ok, message) -> paired[0] = ok);
    until("pairing", () -> paired[0] != null && d.state() == Deck.LINKED);
    final String key = fake.key;

    // The Mac is handed a new address: the old one goes quiet and the same Deck answers elsewhere.
    fake.stop();
    final FakeDeck moved = new FakeDeck(true);
    moved.key = key;
    final int[] asked = {0};
    Deck.neighbours = () -> {
      asked[0]++;
      return java.util.Arrays.asList(moved.address());
    };
    try {
      d.attach(null);                   // the app comes to the front
      until("the Deck to be found where it now is", () -> d.state() == Deck.LINKED && d.address().equals(moved.address()));
      assertEquals(1, asked[0]);
      assertEquals(key, d.requestKey());

      // Away from home, the same care must not turn into knocking on a network at every look.
      moved.stop();
      d.refresh();
      until("the Deck to go out of reach", () -> d.state() == Deck.NOT_FOUND);
      for (int i = 0; i < 5; i++) {
        d.refresh();
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS);
        Thread.sleep(30);
      }
      until("the looks to settle", () -> d.state() == Deck.NOT_FOUND);
      assertEquals("asked once per network unasked, not at every look", 1, asked[0]);
    } finally {
      moved.stop();
      d.detach(null);
    }
  }

  @Test public void searchingIsSpacedOutUnlessAskedForAndNeverHappensOnMobileData() throws Exception {
    Deck.usb = "127.0.0.1:1";
    final int[] asked = {0};
    Deck.neighbours = () -> {
      asked[0]++;
      return java.util.Arrays.asList("127.0.0.1:2");
    };
    final Deck d = Deck.start(c);
    d.search(true);                     // Robolectric's phone starts on mobile data
    until("the look", () -> d.state() == Deck.NOT_FOUND);
    assertEquals("mobile data never asks a network", 0, asked[0]);
    assertFalse(d.onNetwork());

    FakeDeck.onWifi(c);
    assertTrue(d.onNetwork());
    d.search(false);
    until("the first search", () -> !d.searching() && asked[0] == 1);
    for (int i = 0; i < 4; i++) {
      d.search(false);
      until("an unasked search to be let go", () -> !d.searching());
    }
    assertEquals("unasked, the network is asked once in a while, not every time", 1, asked[0]);
    d.search(true);
    until("the search that was asked for", () -> !d.searching() && asked[0] == 2);
    assertEquals("Asked 1 address on this network. No Deck answered", d.searchNote());
    assertEquals(Deck.NOT_FOUND, d.state());
  }

  @Test public void aLinkCopiedFromTheDeckCarriesItsCode() {
    assertEquals("123456", Deck.codeIn("http://192.168.1.20:8791/#123456"));
    assertEquals("123456", Deck.codeIn(" http://192.168.1.20:8791/#123 456 "));
    assertEquals("", Deck.codeIn("192.168.1.20"));
    assertEquals("", Deck.codeIn("http://192.168.1.20:8791/#12345"));
    assertEquals("", Deck.codeIn(null));
    assertEquals("192.168.1.", Deck.sharedStart("192.168.1.57"));
    assertEquals("", Deck.sharedStart(""));
    assertEquals("", Deck.sharedStart(null));
  }

  @Test public void ridesWaitWhenUploadIsOffOrHomeIsOutOfReach() throws Exception {
    fake = new FakeDeck(false);
    fake.uploads = false;
    Deck.usb = fake.address();
    seedRides(2);
    Deck d = Deck.start(c);

    Object[] off = offload(d);
    assertEquals(false, off[0]);
    assertEquals("Ride upload is switched off on the Deck", off[1]);
    assertEquals(0, fake.stored.size());
    assertEquals(0, onMac());

    fake.stop();
    fake = null;
    // Let the receiver departure reach the main thread before checking an
    // offload while away. A probe sent before shutdown can still answer.
    d.refresh();
    until("the stopped Deck to go out of reach", () -> d.state() == Deck.NOT_FOUND);
    Object[] away = offload(d);
    assertEquals(false, away[0]);
    assertNull("out of reach is not worth a message", away[1]);
    assertEquals(Deck.NOT_FOUND, d.state());
    assertEquals(0, onMac());
  }

  @Test public void mobileDataNeverReachesForTheDeck() throws Exception {
    fake = new FakeDeck(false);
    Deck.usb = "127.0.0.1:1";
    // Robolectric's phone starts on mobile data: the typed address is never tried.
    Units.prefs(c).edit().putString("deck_host", fake.address()).apply();
    seedRides(1);
    final Deck d = Deck.start(c);
    Object[] answer = offload(d);
    assertEquals(false, answer[0]);
    assertEquals(Deck.NOT_FOUND, d.state());
    assertEquals(0, fake.stored.size());
  }

  @Test public void anAddressTypedAnyWayComesOutTheSame() {
    assertEquals("192.168.1.20:8791", Deck.normalise("192.168.1.20"));
    assertEquals("192.168.1.20:8791", Deck.normalise(" http://192.168.1.20:8791/#123456 "));
    assertEquals("my-mac.local:8791", Deck.normalise("my-mac.local"));
    assertEquals("10.0.0.5:9000", Deck.normalise("10.0.0.5:9000"));
    assertEquals("", Deck.normalise("   "));
    assertEquals("", Deck.normalise(null));
  }

  // ---- Who counts as a Deck ----------------------------------------------------

  /** Something else on the network that picks up: it answers every request with these bytes, or never. */
  String other(final String answer) throws IOException {
    final ServerSocket s = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    others.add(s);
    Thread t = new Thread(() -> {
      while (!s.isClosed()) {
        try {
          final Socket c = s.accept();
          if (answer == null) continue;             // picks up and says nothing, ever
          byte[] body = answer.getBytes(StandardCharsets.UTF_8);
          OutputStream o = c.getOutputStream();
          c.getInputStream().read(new byte[2048]);
          o.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length
              + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
          o.write(body);
          o.flush();
          c.close();
        } catch (IOException e) {
          return;
        }
      }
    });
    t.setDaemon(true);
    t.start();
    return "127.0.0.1:" + s.getLocalPort();
  }

  @Test public void onlyTheDeckIsFoundAmongEverythingElseThatPicksUp() throws Exception {
    fake = new FakeDeck(true);                      // on the network: wants its code
    List<String> ask = new ArrayList<>();
    for (int port = 1; port <= 60; port++) ask.add("127.0.0.1:" + port);   // nobody home
    ask.add(other("{\"hello\":\"I am a printer\"}"));
    ask.add(other("<html>a router's own page</html>"));
    ask.add(fake.address());
    ask.add(other(null));
    ask.add(other("{\"error\":\"not paired\"}"));  // says a Deck's words, but not the way a Deck says them (200, not 401)

    long began = System.currentTimeMillis();
    List<DeckLink.Hit> hits = DeckLink.sweep(ask, DeckLink.SWEEP_CONNECT_MS);
    long took = System.currentTimeMillis() - began;

    assertEquals("exactly the Deck", 1, hits.size());
    assertEquals(fake.address(), hits.get(0).address);
    assertEquals(DeckLink.UNPAIRED, hits.get(0).result);
    assertTrue("something that picks up and says nothing does not hold the search up: " + took + " ms", took < 6000);
  }

  @Test public void aDeckOnTheCableSideAnswersWithoutAKeyAndIsStillFound() throws Exception {
    fake = new FakeDeck(false);                     // trusts whoever reaches it
    List<DeckLink.Hit> hits = DeckLink.sweep(java.util.Arrays.asList("127.0.0.1:1", fake.address()), DeckLink.SWEEP_CONNECT_MS);
    assertEquals(1, hits.size());
    assertEquals(DeckLink.HOME, hits.get(0).result);
  }

  @Test public void noKeyIsEverSentWhileSearching() throws Exception {
    // The stand-in records nothing about headers, so ask a listener that keeps what it was sent.
    final ServerSocket s = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    others.add(s);
    final StringBuilder heard = new StringBuilder();
    Thread t = new Thread(() -> {
      try {
        while (!s.isClosed()) {
          Socket c = s.accept();
          byte[] buf = new byte[4096];
          int n = c.getInputStream().read(buf);
          if (n > 0) synchronized (heard) { heard.append(new String(buf, 0, n, StandardCharsets.ISO_8859_1)); }
          c.getOutputStream().write("HTTP/1.1 401 X\r\nContent-Type: application/json\r\nContent-Length: 22\r\nConnection: close\r\n\r\n{\"error\":\"not paired\"}".getBytes(StandardCharsets.ISO_8859_1));
          c.close();
        }
      } catch (IOException e) {
        // closed
      }
    });
    t.setDaemon(true);
    t.start();
    List<DeckLink.Hit> hits = DeckLink.sweep(java.util.Arrays.asList("127.0.0.1:" + s.getLocalPort()), DeckLink.SWEEP_CONNECT_MS);
    assertEquals(1, hits.size());
    synchronized (heard) {
      assertTrue(heard.toString(), heard.toString().contains("GET /api/state"));
      assertFalse("no key goes to an address that has only just been found", heard.toString().toLowerCase().contains("x-deck-token"));
    }
  }

  // ---- Auto-sync: the runs the system makes, and what the rider is told -------

  /** The runs waiting with the system to send rides home. */
  List<android.app.job.JobInfo> runsAsked() {
    return c.getSystemService(android.app.job.JobScheduler.class).getAllPendingJobs();
  }

  /** The system starts its run, the way it does when the phone reaches Wi-Fi. Returns once it has ended. */
  DeckJob systemRun() throws Exception {
    DeckJob run = org.robolectric.Robolectric.buildService(DeckJob.class).create().get();
    assertTrue("the run goes on after it is started", run.onStartJob(null));
    until("the system's run to end", () -> org.robolectric.Shadows.shadowOf(run).getIsJobFinished());
    return run;
  }

  @Test public void aDeckThatKeepsRefusingIsLeftToTheSystemsOwnWaitsNotAskedAgainAtOnce() throws Exception {
    fake = new FakeDeck(false);
    fake.full = true;
    Deck.usb = fake.address();
    seedRides(2);
    Deck d = Deck.start(c);

    // Tried from the app itself: it fails, and the system is asked to come back for the rides.
    Object[] first = offload(d);
    assertEquals(false, first[0]);
    assertEquals("The offload drive is full", first[1]);
    assertEquals(0, onMac());
    assertEquals("one run asked of the system", 1, runsAsked().size());
    android.app.job.JobInfo asked = runsAsked().get(0);
    assertEquals("on Wi-Fi only", android.app.job.JobInfo.NETWORK_TYPE_UNMETERED, asked.getNetworkType());
    assertTrue("kept across a restart of the phone", asked.isPersisted());
    assertEquals(android.app.job.JobInfo.BACKOFF_POLICY_EXPONENTIAL, asked.getBackoffPolicy());
    assertEquals(120000L, asked.getInitialBackoffMillis());

    // The system's run meets the same full drive. Asking for another run from inside this
    // one would have the system stop it and start again at once, round and round for as
    // long as the drive is full. The run ends saying "come back", and the system waits.
    c.getSystemService(android.app.job.JobScheduler.class).cancelAll();
    int turnedAway = fake.turnedAway;
    DeckJob run = systemRun();
    assertTrue("the system is told to come back", org.robolectric.Shadows.shadowOf(run).getIsRescheduleNeeded());
    assertEquals("and nothing more is asked of it meanwhile", 0, runsAsked().size());
    assertEquals("the Deck was asked once in that run", turnedAway + 1, fake.turnedAway);
    assertEquals(0, DeckJob.running);

    // Room is made on the Deck. The run that comes back sends both and is done with.
    fake.full = false;
    DeckJob again = systemRun();
    assertFalse("nothing left to come back for", org.robolectric.Shadows.shadowOf(again).getIsRescheduleNeeded());
    assertEquals(2, onMac());
    assertEquals(0, d.ridesWaiting());
    assertEquals(2, d.ridesHome());
    assertEquals(0, runsAsked().size());
  }

  @Test public void aRunTheSystemCutsShortComesBackAndItsLateEndingIsNotMistakenForTheNextOne() throws Exception {
    Deck.usb = "127.0.0.1:1";           // away from home: nothing answers
    seedRides(1);
    Units.prefs(c).edit().putBoolean("deck_linked", true).apply();
    Deck.start(c);
    DeckJob run = org.robolectric.Robolectric.buildService(DeckJob.class).create().get();
    assertTrue(run.onStartJob(null));
    assertTrue(DeckJob.running != 0);
    assertTrue("cut short, it asks to come back", run.onStopJob(null));
    assertEquals(0, DeckJob.running);
    // Its look for the Deck still ends, a moment later. That is no longer anyone's answer.
    for (int i = 0; i < 40; i++) {
      Thread.sleep(20);
      ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
    }
    assertFalse("the stopped run does not answer the system a second time",
        org.robolectric.Shadows.shadowOf(run).getIsJobFinished());
  }

  @Test public void moreRidesThanOneBatchHoldsAllGoHomeInOneGo() throws Exception {
    fake = new FakeDeck(false);
    Deck.usb = fake.address();
    int rides = Deck.MAX_RIDES_A_RUN + 3;
    seedRides(rides);
    Deck d = Deck.start(c);

    Object[] sent = offload(d);
    assertEquals("one offload, not one for each batch: " + sent[1], true, sent[0]);
    assertEquals(rides, onMac());
    assertEquals(2 * rides, fake.stored.size());
    assertEquals(0, d.ridesWaiting());
    assertEquals("nothing left for the system to come back for", 0, runsAsked().size());
    // Said once, for all of them, not once a batch.
    android.app.Notification notice = org.robolectric.Shadows.shadowOf(
        c.getSystemService(android.app.NotificationManager.class)).getNotification(SyncNotice.SENT);
    assertNotNull("with the app off screen a notice is left", notice);
    assertEquals(rides + " rides are home", notice.extras.getString(android.app.Notification.EXTRA_TITLE));
    assertEquals("Every ride on this phone is on your Deck", notice.extras.getString(android.app.Notification.EXTRA_TEXT));
  }

  @Test public void ridesThatWentHomeOffScreenLeaveANoticeAndAreCountedUntilTheScreenSaysSo() throws Exception {
    fake = new FakeDeck(false);
    Deck.usb = fake.address();
    seedRides(2);
    Deck d = Deck.start(c);
    assertEquals(0, d.takeArrivedAway());
    assertEquals(true, offload(d)[0]);

    android.app.NotificationManager nm = c.getSystemService(android.app.NotificationManager.class);
    android.app.Notification notice = org.robolectric.Shadows.shadowOf(nm).getNotification(SyncNotice.SENT);
    assertNotNull(notice);
    assertEquals("2 rides are home", notice.extras.getString(android.app.Notification.EXTRA_TITLE));
    assertEquals("quiet: it is news, not an alarm", android.app.NotificationManager.IMPORTANCE_LOW,
        nm.getNotificationChannel(SyncNotice.CHANNEL).getImportance());
    android.content.Intent open = org.robolectric.Shadows.shadowOf(notice.contentIntent).getSavedIntent();
    assertEquals(RideActivity.class.getName(), open.getComponent().getClassName());
    assertEquals("a tap opens the Deck screen", "deck", open.getStringExtra("open"));

    // A third ride later the same day adds to the count: the notice is about everything
    // that went since the rider last looked.
    List<String> more = seedRides(3);
    RideStore.setOnMac(c, more.get(0));   // seeding starts the list again: the first two are home already
    RideStore.setOnMac(c, more.get(1));
    assertEquals(1, d.ridesWaiting());
    assertEquals(true, offload(d)[0]);
    notice = org.robolectric.Shadows.shadowOf(nm).getNotification(SyncNotice.SENT);
    assertEquals("3 rides are home", notice.extras.getString(android.app.Notification.EXTRA_TITLE));

    // The screen takes the count to say it, and the notice comes down.
    assertEquals(3, d.takeArrivedAway());
    assertNull(org.robolectric.Shadows.shadowOf(nm).getNotification(SyncNotice.SENT));
    assertEquals("said once", 0, d.takeArrivedAway());
    assertTrue(d.lastSync() > 0);
  }

  @Test public void aPhoneThatShowsNoNoticesStillKeepsTheCountForTheScreen() throws Exception {
    fake = new FakeDeck(false);
    Deck.usb = fake.address();
    seedRides(1);
    android.app.NotificationManager nm = c.getSystemService(android.app.NotificationManager.class);
    org.robolectric.Shadows.shadowOf(nm).setNotificationsEnabled(false);
    try {
      Deck d = Deck.start(c);
      assertEquals(true, offload(d)[0]);
      assertNull(org.robolectric.Shadows.shadowOf(nm).getNotification(SyncNotice.SENT));
      assertEquals("1 ride sent to your Deck", org.robolectric.shadows.ShadowToast.getTextOfLatestToast());
      assertEquals(1, d.takeArrivedAway());
    } finally {
      org.robolectric.Shadows.shadowOf(nm).setNotificationsEnabled(true);
    }
  }

  /** Every network change the app has asked to hear about is told of this one. */
  void networkChanges(boolean lost) {
    android.net.ConnectivityManager cm = c.getSystemService(android.net.ConnectivityManager.class);
    android.net.Network network = cm.getActiveNetwork();
    for (android.net.ConnectivityManager.NetworkCallback heard
        : new ArrayList<>(org.robolectric.Shadows.shadowOf(cm).getNetworkCallbacks())) {
      if (lost) heard.onLost(network);
      else heard.onCapabilitiesChanged(network, cm.getNetworkCapabilities(network));
    }
    // The link lets a new network settle for three seconds before it acts on it.
    ShadowLooper.idleMainLooper(4, TimeUnit.SECONDS);
  }

  @Test public void aChangeOfNetworkWithRidesOwedAsksTheSystemForAFreshRun() throws Exception {
    Deck.usb = "127.0.0.1:1";
    FakeDeck.onWifi(c);
    seedRides(1);
    Deck d = Deck.start(c);
    ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
    assertEquals("a phone that has never been let in by a Deck asks for nothing", 0, runsAsked().size());
    networkChanges(false);
    assertEquals(0, runsAsked().size());

    // Once it has a Deck, rides left on the phone from before get their run as the app starts.
    Units.prefs(c).edit().putBoolean("deck_linked", true).apply();
    d = Deck.start(c);
    ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
    assertEquals("asked for as the app starts", 1, runsAsked().size());

    // Joining a network is a new chance of being home: the system is asked afresh, so a
    // long wait built up by runs that failed elsewhere does not hold this one back.
    c.getSystemService(android.app.job.JobScheduler.class).cancelAll();
    networkChanges(false);
    assertEquals("asked afresh on joining a network", 1, runsAsked().size());
    c.getSystemService(android.app.job.JobScheduler.class).cancelAll();
    networkChanges(true);
    assertEquals("and on leaving one, ready for the next Wi-Fi", 1, runsAsked().size());

    // With nothing owed, a change of network asks for nothing.
    RideStore.setOnMac(c, RideStore.load(c).getJSONObject(0).getString("file"));
    c.getSystemService(android.app.job.JobScheduler.class).cancelAll();
    networkChanges(false);
    assertEquals(0, runsAsked().size());
    assertEquals(0, d.ridesWaiting());
  }

  /** Gives the test phone an address on its network, which is what a search starts from. */
  void phoneAt(String address, int prefix) throws Exception {
    android.net.ConnectivityManager cm = c.getSystemService(android.net.ConnectivityManager.class);
    android.net.LinkProperties link = new android.net.LinkProperties();
    android.net.LinkAddress own = android.net.LinkAddress.class
        .getConstructor(InetAddress.class, int.class).newInstance(InetAddress.getByName(address), prefix);
    link.setLinkAddresses(java.util.Collections.singletonList(own));
    org.robolectric.Shadows.shadowOf(cm).setLinkProperties(cm.getActiveNetwork(), link);
  }

  @Test public void offScreenADeckThatMovedIsLookedForOnItsOwnNetworkAndNowhereElse() throws Exception {
    fake = new FakeDeck(true);
    fake.code = "424242";
    Deck.usb = "127.0.0.1:1";
    FakeDeck.onWifi(c);
    phoneAt("127.0.0.57", 24);
    final Deck d = Deck.start(c);
    final Object[] looked = {null};
    d.useAddress(fake.address(), (ok, message) -> looked[0] = ok);
    until("the Deck to be found", () -> looked[0] != null);
    final Object[] paired = {null};
    d.pair("424242", (ok, message) -> paired[0] = ok);
    until("pairing", () -> paired[0] != null && d.state() == Deck.LINKED);
    final String key = fake.key;

    // The Deck is handed a new address while the phone is out. Nothing is typed, and the app
    // stays off screen: a ride saved on the way home still has to get in.
    fake.stop();
    final FakeDeck moved = new FakeDeck(true);
    moved.key = key;
    final int[] asked = {0};
    Deck.neighbours = () -> {
      asked[0]++;
      return java.util.Arrays.asList(moved.address());
    };
    try {
      d.refresh();
      until("the old address to go quiet", () -> d.state() == Deck.NOT_FOUND);
      List<String> names = seedRides(2);

      // On some other network that happens to hold nothing at the old address, the
      // neighbours are left alone.
      phoneAt("10.9.8.7", 24);
      Object[] elsewhere = offload(d);
      assertEquals(false, elsewhere[0]);
      assertEquals("a network the Deck was never on is not searched from a pocket", 0, asked[0]);

      // Back on the Deck's own network, its neighbours are asked, once.
      phoneAt("127.0.0.57", 24);
      Object[] home = offload(d);
      assertEquals("found where it now is, and the rides sent: " + home[1], true, home[0]);
      assertEquals(1, asked[0]);
      assertEquals(moved.address(), d.address());
      assertEquals(2, onMac());
      for (String name : names) assertTrue(name, moved.stored.containsKey(name));
    } finally {
      moved.stop();
    }
  }

  @Test public void twoAddressesAreOnOneNetworkOnlyWhenTheirNetworkPartsMatch() {
    assertTrue(DeckLink.sameNetwork("192.168.1.57", 24, "192.168.1.20:8791"));
    assertTrue(DeckLink.sameNetwork("192.168.1.57", 24, "192.168.1.20"));
    assertFalse(DeckLink.sameNetwork("192.168.1.57", 24, "192.168.2.20:8791"));
    assertTrue("a wider home network", DeckLink.sameNetwork("192.168.1.57", 22, "192.168.2.20:8791"));
    assertFalse(DeckLink.sameNetwork("192.168.1.57", 22, "192.168.4.20:8791"));
    assertTrue(DeckLink.sameNetwork("10.0.0.5", 8, "10.200.3.4:8791"));
    assertTrue("a prefix nobody gave counts as a home network of 254", DeckLink.sameNetwork("192.168.1.57", 0, "192.168.1.9:8791"));
    assertFalse("a name is on no network this can speak for", DeckLink.sameNetwork("192.168.1.57", 24, "my-mac.local:8791"));
    assertFalse(DeckLink.sameNetwork("192.168.1.57", 24, ""));
    assertFalse(DeckLink.sameNetwork("192.168.1.57", 24, null));
    assertFalse(DeckLink.sameNetwork("", 24, "192.168.1.20:8791"));
    assertTrue("one address is its own network", DeckLink.sameNetwork("192.168.1.57", 32, "192.168.1.57:8791"));
    assertFalse(DeckLink.sameNetwork("192.168.1.57", 32, "192.168.1.58:8791"));
  }

  // ---- The home phone: who it lets in, and what it says when a ride lands ------

  @Test public void theHomePhoneKnowsItsRidingPhonesSaysWhenARideLandsAndCanTurnOneAway() throws Exception {
    try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
      Thread receiver = new Thread(() -> {
        try {
          while (!server.isClosed()) PhoneDeckRequest.handle(c, server.accept());
        } catch (IOException closed) { /* test finished */ }
      });
      receiver.setDaemon(true);
      receiver.start();
      String address = "127.0.0.1:" + server.getLocalPort();
      assertTrue(PhoneDeck.phones(c).isEmpty());
      long pairings = PhoneDeck.pairings();

      DeckLink.Pairing pair = DeckLink.pair(address, PhoneDeck.newCode(), "Pixel 8");
      assertTrue(pair.ok);
      assertEquals("the screen showing the code can tell it was used", pairings + 1, PhoneDeck.pairings());
      assertEquals("Pixel 8", PhoneDeck.lastPaired);
      List<PhoneDeck.Phone> phones = PhoneDeck.phones(c);
      assertEquals(1, phones.size());
      PhoneDeck.Phone phone = phones.get(0);
      assertEquals("named from the moment it is paired, before it has sent anything", "Pixel 8", phone.name);
      assertTrue(phone.pairedAt > 0);
      assertEquals("it has not come to send anything yet", 0L, phone.seenAt);
      assertFalse("the key itself is not what it is filed under", phone.id.equals(pair.key));

      // A ride comes in with nobody looking at the inbox: a quiet notice is left.
      byte[] route = "<gpx/>".getBytes(StandardCharsets.UTF_8);
      byte[] numbers = "{\"file\":\"ride_1.gpx\",\"start\":1795478000000}".getBytes(StandardCharsets.UTF_8);
      List<DeckLink.Item> ride = java.util.Arrays.asList(
          new DeckLink.Item("ride_1.gpx", route.length, 0, "ride", () -> new ByteArrayInputStream(route)),
          new DeckLink.Item("ride_1.json", numbers.length, 0, "ride", () -> new ByteArrayInputStream(numbers)));
      assertEquals(2, DeckLink.send(address, pair.key, "Pixel 8", ride).sentNow);
      android.app.NotificationManager nm = c.getSystemService(android.app.NotificationManager.class);
      android.app.Notification notice = org.robolectric.Shadows.shadowOf(nm).getNotification(SyncNotice.RECEIVED);
      assertNotNull("a ride that lands unseen leaves a notice", notice);
      assertEquals("1 new ride", notice.extras.getString(android.app.Notification.EXTRA_TITLE));
      assertEquals("From Pixel 8. It is in the ride inbox", notice.extras.getString(android.app.Notification.EXTRA_TEXT));
      assertTrue("coming to send is what counts as being here", PhoneDeck.phones(c).get(0).seenAt > 0);
      List<DeckInbox.Ride> inbox = DeckInbox.load(c);
      assertEquals(1, inbox.size());
      assertEquals("each ride knows which phone it came from", phone.id, inbox.get(0).rider);

      // With the inbox in front, the next ride needs no notice: the screen shows it.
      nm.cancelAll();
      PhoneDeck.watched = true;
      byte[] numbers2 = "{\"file\":\"ride_2.gpx\",\"start\":1795479000000}".getBytes(StandardCharsets.UTF_8);
      List<DeckLink.Item> second = java.util.Arrays.asList(
          new DeckLink.Item("ride_2.gpx", route.length, 0, "ride", () -> new ByteArrayInputStream(route)),
          new DeckLink.Item("ride_2.json", numbers2.length, 0, "ride", () -> new ByteArrayInputStream(numbers2)));
      assertEquals(2, DeckLink.send(address, pair.key, "Pixel 8", second).sentNow);
      assertNull(org.robolectric.Shadows.shadowOf(nm).getNotification(SyncNotice.RECEIVED));
      PhoneDeck.watched = false;

      // Turned away: its key stops working, the rides it sent stay, and it keeps its name.
      PhoneDeck.unpair(c, phone.id);
      assertTrue(PhoneDeck.phones(c).isEmpty());
      assertEquals(DeckLink.UNPAIRED, DeckLink.probe(address, pair.key).result);
      assertEquals("This phone is no longer paired with the Deck",
          DeckLink.send(address, pair.key, "Pixel 8", ride).stopped);
      assertEquals(2, DeckInbox.load(c).size());

      // And taken back.
      PhoneDeck.repair(c, phone.id);
      assertEquals(DeckLink.HOME, DeckLink.probe(address, pair.key).result);
      assertEquals("Pixel 8", PhoneDeck.phones(c).get(0).name);
      assertEquals(pairings + 1, PhoneDeck.pairings());
    }
  }
}
