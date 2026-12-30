package com.maxapacity.ride;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Insets;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognizerIntent;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * MAXAPACITY home screen. The dashboard (speedometer, trip stats, the ride
 * button, the bike link and four ride-app shortcuts) is always underneath;
 * every other destination is a {@link Panel} layered over it, and anything
 * that interrupts is a {@link Sheet}.
 */
public final class RideActivity extends Activity
        implements RideState.Listener, LocationListener, Host, Strava.Screen {

    private static final String DEFAULT_MAPS_PACKAGE = "app.organicmaps";
    private static final int SLOT_COUNT = 4;
    private static final int REQ_LOCATION = 1;
    private static final int REQ_NOTIFY = 2;
    private static final int REQ_SPEECH = 3;
    private static final int REQ_BLUETOOTH = 4;
    private static final int REQ_SMS = 5;
    static final int REQ_HEALTH = 6;
    private static final int REQ_BAND_LOG = 7;
    private static final int REQ_BAND_RPK = 8;

    /** Sustained speed that starts a ride on its own (about 11 km/h, 7 mph). */
    private static final float AUTO_START_MPS = 3f;
    private static final int AUTO_START_FIXES = 5;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            render();
            handler.postDelayed(this, 1000);
        }
    };

    private SharedPreferences prefs;
    private LocationManager locationManager;
    private boolean listening;
    private boolean resumed;
    private boolean startAfterGrant;
    private Runnable afterLocation;
    private Runnable afterBluetooth;
    private int fastFixes;
    /** Cleared by a manual End ride until the bike has come to a stop. */
    private boolean autoStartArmed = true;

    private FrameLayout frame;
    private Ui.Pill gpsStatus;
    private GaugeView gauge;
    private TextView tripValue;
    private TextView topValue;
    private TextView timeValue;
    private TextView avgValue;
    private TextView stopsValue;
    private TextView climbValue;
    private FrameLayout rideButtonSlot;
    private LinearLayout rideButton;
    private boolean rideButtonRecording;
    private LinearLayout bikeStrip;
    private String bikeStripKey = "";
    private LinearLayout slotRow;
    private View statsCard;
    /** The row along the dashboard's foot that leads to the other screens. */
    private LinearLayout dock;
    private View gear;
    private GestureDetector gestures;

    /** The welcome or the what's-new sheet while it is up. */
    private Sheet greeting;
    /** A greeting has been shown, or there was none to show, since this screen was built. */
    private boolean greeted;
    /** This time in front belongs to something else: a launch that named a screen, or a crash to tell of. */
    private boolean spokenFor;
    private final Runnable greet = this::greet;
    private final Runnable wentHome = this::sayWhatWentHome;

    private AppDrawer drawer;
    private RidesPanel rides;
    private BandPanel band;
    private RideDetailPanel rideDetail;
    private CopilotView copilot;
    private BikePanel bike;
    private TunePanel tune;
    private DeckView deck;
    private FullDeck fullDeck;
    /** The "looking for your Deck" sheet while it is open, so finding the Deck can move it on. */
    private Sheet deckLooking;
    private final Deck.Listener deckChanged = this::onDeckChanged;
    /** Keeps looking while that sheet is up: a cable plugged in announces nothing. */
    private final Runnable deckRelook = new Runnable() {
        @Override
        public void run() {
            if (deckLooking == null || Sheet.current() != deckLooking) return;
            // Spaced out by the link itself: a look every time, the whole network now and then.
            Deck.get(RideActivity.this).search(false);
            handler.postDelayed(this, 4000);
        }
    };
    private SettingsPanel settings;
    /** Back to front. Back closes the front-most open one. */
    private final List<Panel> panels = new ArrayList<>();

    /** Keeps the drawer in step with installs, removals and updates. */
    private final BroadcastReceiver packageChanges = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            drawer.invalidateApps();
            renderSlots();
        }
    };

    private final Runnable bikeChanged = this::renderBikeStrip;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.init(this);
        prefs = Units.prefs(this);
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);
        RideStore.purgeRemoved(this);
        WhatsNew.arrive(this);
        setContentView(buildUi());
        Strava.setScreen(this);
        spokenFor = namesAScreen(getIntent());
        if (CrashLog.read(this) != null) {
            // Posted so the message bar is laid out over a finished screen.
            handler.post(() -> say("The app closed unexpectedly last time", "DETAILS",
                    this::showLastCrash));
            spokenFor = true;
        }
        // Only on a fresh start: a rebuilt screen should not jump back to
        // whatever it was first launched into.
        if (savedInstanceState == null) {
            Panel wanted = screenNamedBy(getIntent());
            if (wanted != null) wanted.open();
        }

        gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onFling(MotionEvent down, MotionEvent up, float vx, float vy) {
                if (down == null || Math.abs(vy) < Math.abs(vx) * 1.5f) return false;
                if (Sheet.current() != null || Tour.current() != null) return false;
                float dy = up.getY() - down.getY();
                Panel top = topPanel();
                if (top == null && dy < -dp(72)) {
                    drawer.open();
                    return true;
                }
                if (top == drawer && dy > dp(72) && drawer.atTop()) {
                    drawer.close();
                    return true;
                }
                return false;
            }
        });

        IntentFilter packages = new IntentFilter();
        packages.addAction(Intent.ACTION_PACKAGE_ADDED);
        packages.addAction(Intent.ACTION_PACKAGE_REMOVED);
        packages.addAction(Intent.ACTION_PACKAGE_CHANGED);
        packages.addDataScheme("package");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(packageChanges, packages, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(packageChanges, packages);
        }
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(packageChanges);
        // Screens that were open are listening to the bike link, the updater
        // or the network; let each of them let go before this one is discarded.
        for (Panel p : panels) if (p.isOpen()) p.onClose();
        Strava.clearScreen(this);
        copilot.shutdown();
        super.onDestroy();
    }

    /** Swipe up anywhere on the dashboard opens the drawer; swipe down closes it. */
    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        gestures.onTouchEvent(event);
        return super.dispatchTouchEvent(event);
    }

    /**
     * Home pressed while already home: back to the dashboard. A launch that
     * names a screen goes to that screen instead.
     */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        Sheet.dismissCurrent();
        Tour.dismissCurrent();
        spokenFor = namesAScreen(intent);
        Panel wanted = screenNamedBy(intent);
        for (Panel p : panels) if (p != wanted) p.close();
        if (wanted != null) wanted.open();
    }

    /**
     * The screen an intent asks for with the extra "open", or null for the
     * dashboard. Lets a shortcut, or the on-phone test script, go straight to
     * a screen:
     *
     *   adb shell am start -n com.maxapacity.ride/.RideActivity --es open settings
     *
     * It only shows a screen; nothing is changed or sent by opening one.
     */
    private Panel screenNamedBy(Intent intent) {
        String name = intent == null ? null : intent.getStringExtra("open");
        if (name == null) return null;
        switch (name) {
            case "apps":
                return drawer;
            case "rides":
                return rides;
            case "band":
                return band;
            case "copilot":
                return copilot;
            case "bike":
                return bike;
            case "tune":
                return tune;
            case "deck":
                return deck;
            case "fulldeck":
                return fullDeck;
            case "settings":
                return settings;
            default:
                return null;
        }
    }

    /** True for a launch that asks for a screen by name, the dashboard ("home") included. */
    private static boolean namesAScreen(Intent intent) {
        return intent != null && intent.getStringExtra("open") != null;
    }

    @Override
    protected void onResume() {
        super.onResume();
        RideState.get().addListener(this);
        startPassiveGps();
        // Rides recorded without signal go up once the phone is back online.
        Strava.uploadPending(this);
        Health.sync(this);
        // Restart the gesture service if the system stopped it.
        if (ChopService.isEnabled(this)) startChopService();
        renderSlots();
        gauge.setFx(prefs.getBoolean("fx", true));
        resumed = true;
        updateDial();
        Bike.get(this).addListener(bikeChanged);
        Bike.get(this).resume();
        Deck.get(this).addListener(deckChanged);
        Deck.get(this).attach(this);
        if (deckLooking != null) handler.postDelayed(deckRelook, 4000);
        for (Panel p : panels) if (p.isOpen()) p.onHostResume();
        Updater.autoCheck(this, this);
        handler.post(tick);
        // Through the screen itself, so it waits until the screen is in its
        // window: a sheet put up before that is not counted as showing, and
        // the first thing to ask after it would lose track of it.
        frame.post(greet);
        // After the greeting, so a sheet it puts up is seen and this waits its turn.
        frame.post(wentHome);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(tick);
        frame.removeCallbacks(greet);
        frame.removeCallbacks(wentHome);
        resumed = false;
        spokenFor = false;
        updateDial();
        for (Panel p : panels) if (p.isOpen()) p.onHostPause();
        Deck.get(this).detach(this);
        Deck.get(this).removeListener(deckChanged);
        handler.removeCallbacks(deckRelook);
        Bike.get(this).removeListener(bikeChanged);
        // The bike link stays up during a ride so telemetry keeps flowing
        // with the screen off; otherwise it is dropped to save both batteries.
        if (!RideState.get().isRecording()) Bike.get(this).pause();
        Updater.installIfQuiet(this);
        RideState.get().removeListener(this);
        stopPassiveGps();
    }

    /** Home screen: Back steps out of a sheet, then the tour, then a screen, and stops at the dashboard. */
    @Override
    public void onBackPressed() {
        if (Sheet.dismissCurrent()) return;
        if (Tour.dismissCurrent()) return;
        Panel top = topPanel();
        if (top != null) top.close();
    }

    /** The dial animates only while it is actually on show. */
    private void updateDial() {
        gauge.setRunning(resumed && topPanel() == null);
    }

    private Panel topPanel() {
        for (int i = panels.size() - 1; i >= 0; i--) {
            if (panels.get(i).isOpen()) return panels.get(i);
        }
        return null;
    }

    // ---- Host --------------------------------------------------------------

    @Override
    public ViewGroup frame() {
        return frame;
    }

    @Override
    public void say(String message) {
        say(message, null, null);
    }

    @Override
    public void say(String message, String action, Runnable run) {
        // On the dashboard a message sits above the dock, so the way to the other
        // screens stays in reach while it shows. A screen has nothing along its foot.
        Snack.show(frame, message, action, run,
                topPanel() == null && dock != null ? dock.getHeight() : 0);
    }

    @Override
    public void launch(Intent intent) {
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            say("Nothing installed can open that");
        }
    }

    @Override
    public void settingsChanged() {
        gauge.setFx(prefs.getBoolean("fx", true));
        render();
    }

    @Override
    public void showRide(JSONObject ride) {
        rideDetail.show(ride);
    }

    @Override
    public void showReceivedRide(DeckInbox.Ride ride) {
        rideDetail.showReceived(ride);
    }

    @Override
    public void ridesChanged() {
        if (rides.isOpen()) rides.refresh();
    }

    @Override
    public void showBike() {
        bike.open();
    }

    void showTune() {
        tune.open();
    }

    @Override
    public void allowNotices() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
        }
    }

    @Override
    public void showFullDeck() {
        fullDeck.open();
    }

    // ---- Welcome, tour and what's new ---------------------------------------

    /**
     * Once each time the home screen is built, when nothing else is in the
     * way: the offer of a tour to someone new, or what an update brought.
     *
     * It waits for a plain arrival at the dashboard. A launch that names a
     * screen is someone driving the app from outside (a shortcut, or the
     * on-phone test script, which would otherwise answer the welcome before
     * the rider ever saw it), and a crash has its own thing to say; in both
     * cases the greeting keeps for the next time the app comes to the front.
     */
    private void greet() {
        if (greeted || !resumed || spokenFor || !frame.isAttachedToWindow()) return;
        if (RideState.get().isRecording() || Sheet.current() != null || Tour.current() != null
                || topPanel() != null) {
            return;
        }
        greeted = true;
        if (!prefs.getBoolean(Tour.OFFERED, false)) {
            // Answered once it has gone, whichever way the rider closed it.
            greeting = new Sheet(frame, "Welcome to MAXAPACITY Ride",
                    "This is the bike's home screen: your speed, your rides, the bike's"
                            + " battery and controller, and your apps. A one-minute tour shows"
                            + " where everything is. It stays in Settings for whenever you want"
                            + " it.")
                    .action("Not now", Ui.SECONDARY, true, null)
                    .action("Start tour", Ui.PRIMARY, true, this::showTour)
                    .onDismiss(() -> {
                        prefs.edit().putBoolean(Tour.OFFERED, true).apply();
                        greetingOver();
                    })
                    .show();
            return;
        }
        List<WhatsNew.Note> news = WhatsNew.unseen(this);
        if (news.isEmpty()) return;
        greeting = WhatsNew.news(this, news)
                .onDismiss(() -> {
                    WhatsNew.markSeen(this);
                    greetingOver();
                })
                .show();
    }

    /** True while the welcome, the what's-new sheet or the tour has the screen, or is about to. */
    private boolean greetingUp() {
        if (Tour.current() != null || (greeting != null && Sheet.current() == greeting)) return true;
        return !greeted && (!prefs.getBoolean(Tour.OFFERED, false)
                || !WhatsNew.unseen(this).isEmpty());
    }

    private void greetingOver() {
        greeting = null;
        // A Deck that turned up meanwhile was held back so as not to be lost under the sheet.
        offerDeck();
        sayWhatWentHome();
    }

    /**
     * Rides that went home while the app was off screen are said the next time
     * it is in front, where the rider is looking. Under the welcome or a sheet
     * it would go unseen, so it waits for them to go.
     */
    private void sayWhatWentHome() {
        if (!resumed || greetingUp() || Sheet.current() != null) return;
        int rides = Deck.get(this).takeArrivedAway();
        if (rides == 0) return;
        say(rides == 1 ? "1 ride went home while you were away"
                : rides + " rides went home while you were away", "VIEW", deck::open);
    }

    /** A walk round the dashboard, one part at a time. */
    @Override
    public void showTour() {
        Sheet.dismissCurrent();
        for (Panel p : panels) p.close();
        new Tour(frame)
                .stop(gauge, "Speed",
                        "Your speed, from GPS. Tap the dial to switch between mph and km/h. If"
                                + " the tag at the top says LOCATION OFF, tap it to allow"
                                + " location.")
                .stop(statsCard, "The ride so far",
                        "Distance, time moving, top and average speed, stops and climb. They"
                                + " count while a ride is recording.")
                .stop(rideButtonSlot, "Recording a ride",
                        "Rides record by themselves: one starts once you are moving and ends"
                                + " after ten minutes stopped. This button starts or ends one by"
                                + " hand. Settings can turn the automatic part off.")
                .stop(bikeStrip, "Your bike",
                        "Link the battery and the controller over Bluetooth to see charge,"
                                + " power and temperature here, and to tune the controller. No"
                                + " bike nearby? The Bike screen has a demo bike to try.")
                .stop(slotRow, "Ride apps",
                        "Four apps one tap away while riding. Tap an empty slot to choose one."
                                + " Press and hold a slot to change it.")
                .stop(dock, "Everything else",
                        "Apps is every app on the phone, and swiping up opens it too. Rides is"
                                + " your ride history. Band streams an always-on map to a Xiaomi"
                                + " Band 11. Copilot answers questions, typed or spoken. Deck sends"
                                + " your rides home by themselves, to a spare phone you leave there"
                                + " or to a MAXAPACITY Deck on a Mac.")
                .stop(gear, "Settings",
                        "Strava, the crash alert, units and updates are in here. So is this"
                                + " tour, whenever you want it again.")
                .onEnd(this::greetingOver)
                .show();
    }

    /** Every note on what updates have brought, newest first. */
    @Override
    public void showWhatsNew() {
        WhatsNew.history(this).show();
    }

    @Override
    public void listen() {
        try {
            startActivityForResult(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PROMPT, "Ask Copilot"), REQ_SPEECH);
        } catch (ActivityNotFoundException e) {
            say("Voice input needs a speech recognition app, such as the Google app");
        }
    }

    @Override
    public void pickBandLog() {
        openBandDocument(REQ_BAND_LOG);
    }

    @Override
    public void pickBandRpk() {
        openBandDocument(REQ_BAND_RPK);
    }

    private void openBandDocument(int requestCode) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, requestCode);
        } catch (ActivityNotFoundException e) {
            say("No file picker is installed");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQ_SPEECH) {
            ArrayList<String> heard = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (heard != null && !heard.isEmpty()) copilot.ask(heard.get(0), true);
            return;
        }
        if (requestCode == REQ_BAND_LOG || requestCode == REQ_BAND_RPK) {
            Uri uri = data.getData();
            if (uri == null) return;
            byte[] bytes = readDocumentBytes(uri);
            if (bytes == null || bytes.length == 0) {
                say("Could not read that file");
                return;
            }
            BandLink link = BandLink.get(this);
            if (requestCode == REQ_BAND_LOG) {
                XiaomiBandSpp.Credentials creds = link.importMiFitnessBytes(bytes);
                if (creds != null && creds.encryptKeyHex != null
                        && !creds.encryptKeyHex.isEmpty()) {
                    String suffix = (creds.mac != null && !creds.mac.isEmpty())
                            ? " (" + creds.mac + ")" : "";
                    say("Imported Band 11 key" + suffix);
                } else {
                    say("No Band 11 encryptKey found in that file");
                }
            } else {
                link.installRpkBytes(bytes);
                say("Installing Band app (" + Math.max(1, bytes.length / 1024) + " KB)");
            }
        }
    }

    private byte[] readDocumentBytes(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > 32 * 1024 * 1024) return null;
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException | SecurityException e) {
            return null;
        }
    }

    @Override
    public void editGeminiKey() {
        final EditText key = Ui.input(this, "API key", true);
        key.setText(prefs.getString("gemini_key", ""));
        new Sheet(frame, "Gemini API key",
                "Copilot answers with Google Gemini. Create a free key at"
                        + " aistudio.google.com/apikey and paste it here. It is stored only on"
                        + " this phone.")
                .view(key)
                .action("Cancel", Ui.SECONDARY, true, null)
                .action("Save", Ui.PRIMARY, true, () -> {
                    prefs.edit().putString("gemini_key", key.getText().toString().trim())
                            .apply();
                    copilot.refreshEmptyState();
                    settings.refresh();
                    say(Gemini.hasKey(this) ? "Copilot is ready" : "Copilot key removed");
                })
                .show();
    }

    @Override
    public void showLastCrash() {
        final String note = CrashLog.read(this);
        if (note == null) return;
        // The first lines say what failed and where; the rest is for whoever fixes it.
        String[] lines = note.split("\n");
        StringBuilder head = new StringBuilder();
        for (int i = 0; i < Math.min(lines.length, 14); i++) head.append(lines[i]).append('\n');
        TextView text = Ui.small(this, head.toString().trim(), Ui.TEXT_2);
        text.setTypeface(Ui.mono);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, Ui.T_LABEL);
        text.setTextIsSelectable(true);
        text.setBackground(Ui.panel(this, Ui.BG, Ui.HAIRLINE, 10));
        text.setPadding(dp(12), dp(12), dp(12), dp(12));
        new Sheet(frame, "What went wrong",
                "The app stopped unexpectedly. This note says where. Share it with whoever"
                        + " looks after the app so it can be fixed. It holds the app version,"
                        + " the phone model and the error, nothing else.")
                .view(text)
                .action("Dismiss", Ui.SECONDARY, true, () -> {
                    CrashLog.clear(this);
                    settings.refresh();
                })
                .action("Share", Ui.PRIMARY, true, () -> launch(Intent.createChooser(
                        new Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_SUBJECT, "MAXAPACITY Ride crash")
                                .putExtra(Intent.EXTRA_TEXT, note), null)))
                .show();
    }

    /**
     * The Deck link. The phone finds the Deck by itself, by its announcement
     * or by asking the network, and all it wants is the 6-digit code. When
     * that does not happen, every other way in is one tap from here.
     */
    @Override
    public void editDeckConnection() {
        final Deck d = Deck.get(this);
        deckLooking = null;
        if (d.state() == Deck.LINKED) deckLinkedSheet();
        else if (d.state() == Deck.FOUND) deckCodeSheet();
        else deckLookingSheet();
    }

    private void deckLinkedSheet() {
        final Deck d = Deck.get(this);
        final int waiting = d.ridesWaiting();
        String rides = !d.uploads()
                ? " Ride upload is switched off on the Deck, so rides stay on this phone. Set"
                + " uploads to true in the Deck's config.json to send them home."
                : waiting == 1 ? " 1 ride is waiting to go home."
                : waiting > 1 ? " " + waiting + " rides are waiting to go home."
                : RideStore.load(this).length() == 0 ? " Rides go home by themselves after each"
                + " one." : " Every ride on this phone is on your Deck.";
        Sheet sheet = new Sheet(frame, "Deck linked",
                (d.viaUsb() ? "This phone reaches your Mac down the USB cable."
                        : "This phone reaches your Deck on this network, at " + d.address() + ".")
                        + rides);
        if (d.uploads() && waiting > 0) {
            sheet.item(Icons.CLOUD_UPLOAD, "Send rides now",
                    "They also go by themselves when you get home", false,
                    () -> d.offload((ok, message) -> {
                        if (!ok && message == null) say("The Deck went out of reach");
                    }));
        }
        if (!d.phoneDeck()) {
            sheet.item(Icons.MONITOR, "Open the full Deck",
                    "Everything the Car Thing shows, with all its controls", false, this::showFullDeck);
        }
        sheet.item(Icons.MONITOR, "Make this phone my Deck", "Receive rides here on home Wi-Fi.",
                false, deck::startReceiver);
        if (d.uploads() && d.ridesHome() > 0) {
            sheet.item(Icons.REFRESH_CW, "Send every ride again",
                    "For a Deck that has lost some. Rides it still holds are not sent twice", false,
                    () -> d.sendAllAgain((ok, message) -> say(ok ? "Every ride is home"
                            : message == null ? "The Deck went out of reach" : message)));
        }
        sheet.item(Icons.INFO, "Link report", "What this phone sees, to share if you need help",
                false, this::deckReportSheet);
        // The cable needs no pairing, so there is nothing to forget.
        if (!d.viaUsb()) {
            sheet.item(Icons.UNLINK, "Forget this Deck", "It will want a new code to pair again",
                    true, () -> {
                        final String key = d.key();
                        d.forget();
                        say("This phone has forgotten the Deck", "UNDO", () -> d.remember(key));
                    });
        }
        sheet.action("Done", Ui.SECONDARY, true, null).show();
    }

    private void deckLookingSheet() {
        final Deck d = Deck.get(this);
        d.search(false);
        handler.removeCallbacks(deckRelook);
        handler.postDelayed(deckRelook, 4000);
        deckLooking = new Sheet(frame, "Link your Deck", deckLookingText(d))
                .item(Icons.LINK, "Type or paste the address",
                        "The Deck shows it under Add a screen", false, this::deckAddressSheet)
                .item(Icons.USB, "Use a USB cable", "No Wi-Fi and no code needed", false,
                        this::deckUsbSheet)
                .item(Icons.LIST_CHECKS, "What to check",
                        "Four things that keep a phone from finding the Deck", false,
                        this::deckChecksSheet)
                .item(Icons.INFO, "Link report",
                        "What this phone tried, to share if you need help", false,
                        this::deckReportSheet)
                .action("Close", Ui.SECONDARY, true, null)
                .action("Search again", Ui.PRIMARY, false, () -> Deck.get(this).search(true))
                .show();
    }

    /** What the looking sheet says right now. It is rewritten as the search moves on. */
    private static String deckLookingText(Deck d) {
        if (!d.onNetwork()) {
            return "Connect both phones to the same Wi-Fi. For a Mac Deck, join its network"
                    + " or connect by USB.";
        }
        if (d.state() == Deck.LOOKING || d.searching()) {
            return "Searching this Wi-Fi for your Deck. That takes a few seconds.";
        }
        String me = d.phoneAddress();
        return "No Deck has answered on this Wi-Fi yet." + (me.isEmpty() ? ""
                : " This phone is at " + me + ".") + " The moment one answers, this moves on by"
                + " itself.";
    }

    private void deckCodeSheet() {
        final EditText code = Ui.input(this, "6-digit code", false);
        code.setInputType(InputType.TYPE_CLASS_NUMBER);
        code.setFilters(new InputFilter[] {new InputFilter.LengthFilter(6)});
        final Runnable pair = () -> {
            String digits = code.getText().toString().replaceAll("\\D", "");
            if (digits.length() != 6) {
                say("The code is six digits", "RETRY", this::deckCodeSheet);
                return;
            }
            Deck.get(this).pair(digits, (ok, message) -> {
                if (ok) {
                    say(message);
                    // Rides go home with the phone in a pocket: let it say when they have.
                    allowNotices();
                } else {
                    say(message, "RETRY", this::editDeckConnection);
                }
            });
        };
        final Sheet sheet = new Sheet(frame, "Deck found",
                "Enter the six digits shown on your home Deck.")
                .view(code)
                .item(Icons.INFO, "Code not working?",
                        "A code pairs one screen and lasts five minutes", false,
                        this::deckCodeHelp)
                .action("Cancel", Ui.SECONDARY, true, null)
                .action("Pair", Ui.PRIMARY, true, pair);
        // The sixth digit is the whole code: no need to reach for the button.
        code.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable text) {
                if (text.length() == 6 && Sheet.current() == sheet) {
                    Sheet.dismissCurrent();
                    pair.run();
                }
            }
        });
        sheet.show();
    }

    private void deckCodeHelp() {
        new Sheet(frame, "If the code does not work",
                "On a home phone, tap Pair a riding phone for a fresh code. On a Mac, scanning the QR code"
                        + " with the camera pairs the phone's browser instead, and that uses the"
                        + " code up. On the Deck, open Add a screen again, or tap New code, and"
                        + " type the new one here.")
                .action("Back", Ui.SECONDARY, true, this::editDeckConnection)
                .show();
    }

    /** For a network that will not let the phone find the Deck: its address, typed or pasted. */
    private void deckAddressSheet() {
        final EditText address = Ui.input(this, "Such as 192.168.1.20", false);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        String typed = prefs.getString("deck_host", "");
        // Most of the Deck's address is the same as this phone's, so start with that part.
        address.setText(typed.isEmpty() ? Deck.sharedStart(Deck.get(this).phoneAddress())
                : typed);
        address.setSelection(address.getText().length());
        new Sheet(frame, "Type the Deck's address",
                "The Deck shows its address under Add a screen: tap the clock on the Deck to get"
                        + " there. A link copied from there works too, code and all.")
                .view(address)
                .action("Back", Ui.SECONDARY, true, this::editDeckConnection)
                .action("Paste", Ui.SECONDARY, false, () -> {
                    CharSequence copied = clipboardText();
                    if (copied == null || copied.toString().trim().isEmpty()) {
                        say("Nothing has been copied");
                        return;
                    }
                    address.setText(copied.toString().trim());
                    address.setSelection(address.getText().length());
                })
                .action("Look", Ui.PRIMARY, true, () -> deckLookAt(address.getText().toString()))
                .show();
    }

    /** Looks for a Deck at a typed or pasted address. If the text held its code too, pairs. */
    void deckLookAt(final String text) {
        final String code = Deck.codeIn(text);
        Deck.get(this).useAddress(text, (ok, message) -> {
            if (!ok) {
                say(message, "RETRY", this::deckAddressSheet);
            } else if (message != null) {
                say(message);
            } else if (code.isEmpty()) {
                deckCodeSheet();
            } else {
                Deck.get(this).pair(code, (paired, said) -> {
                    if (paired) {
                        say(said);
                        allowNotices();
                    } else {
                        say(said, "RETRY", this::editDeckConnection);
                    }
                });
            }
        });
    }

    private CharSequence clipboardText() {
        try {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            ClipData clip = clipboard == null ? null : clipboard.getPrimaryClip();
            return clip == null || clip.getItemCount() == 0 ? null
                    : clip.getItemAt(0).coerceToText(this);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void deckUsbSheet() {
        new Sheet(frame, "Link over a USB cable",
                "1. On the Mac, set usbScreens to true in the Deck's config.json and restart the"
                        + " Deck.\n2. On this phone, turn on USB debugging: Settings, About"
                        + " phone, tap Build number seven times, then Developer options.\n3."
                        + " Plug the phone into the Mac and allow the Mac when the phone asks."
                        + "\n\nThe Deck then links by itself within a few seconds. No code is"
                        + " needed, and rides go home down the cable.")
                .action("Back", Ui.SECONDARY, true, this::editDeckConnection)
                .show();
    }

    private void deckChecksSheet() {
        String me = Deck.get(this).phoneAddress();
        new Sheet(frame, "If the phone cannot find the Deck",
                "1. The Mac is awake and the Deck is running. The Car Thing lights up when it"
                        + " is.\n2. On the Deck, tap the clock, then Add a screen. If it says"
                        + " that is switched off, set remote to true in the Deck's config.json"
                        + " on the Mac and restart the Deck.\n3. Phone and Mac are on the same"
                        + " router." + (me.isEmpty() ? "" : " This phone is at " + me + ".")
                        + " The Deck shows its own address under Add a screen, and the first"
                        + " three numbers should match.\n4. Guest Wi-Fi and some mesh systems"
                        + " keep devices apart. Use the main Wi-Fi, or a USB cable.")
                .action("Back", Ui.SECONDARY, true, this::editDeckConnection)
                .show();
    }

    /** Where the link stands and what led there, to read or to send to whoever is helping. */
    private void deckReportSheet() {
        final String report = Deck.get(this).report();
        TextView text = Ui.small(this, report, Ui.TEXT_2);
        text.setTypeface(Ui.mono);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, Ui.T_LABEL);
        text.setTextIsSelectable(true);
        text.setBackground(Ui.panel(this, Ui.BG, Ui.HAIRLINE, 10));
        text.setPadding(dp(12), dp(12), dp(12), dp(12));
        new Sheet(frame, "Link report",
                "Where the link stands and what this phone tried. It names addresses on your"
                        + " home network and this phone's model, and nothing else.")
                .view(text)
                .action("Back", Ui.SECONDARY, true, this::editDeckConnection)
                .action("Share", Ui.PRIMARY, true, () -> launch(Intent.createChooser(
                        new Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_SUBJECT, "MAXAPACITY Deck link report")
                                .putExtra(Intent.EXTRA_TEXT, report), null)))
                .show();
    }

    /** The link came up, dropped or moved. */
    private void onDeckChanged() {
        settings.refresh();
        deck.linkChanged();
        fullDeck.linkChanged();
        offerDeck();
        // Someone waiting on the "looking" sheet is taken straight to the next step.
        if (deckLooking == null || Sheet.current() != deckLooking) return;
        Deck d = Deck.get(this);
        if (d.state() == Deck.FOUND) {
            deckLooking = null;
            deckCodeSheet();
        } else if (d.state() == Deck.LINKED) {
            deckLooking = null;
            Sheet.dismissCurrent();
            say("Linked to your Deck");
        } else {
            deckLooking.setMessage(deckLookingText(d));
        }
    }

    /** The first time a Deck turns up, say so: nobody should have to go looking for it. */
    private void offerDeck() {
        Deck found = Deck.get(this);
        if (found.state() != Deck.FOUND
                || found.address().equals(prefs.getString("deck_offered", ""))) {
            return;
        }
        // Under the welcome or the tour it would go unseen, and a sheet sliding up
        // takes a message bar down with it: it is said once they are done.
        if (greetingUp()) return;
        prefs.edit().putString("deck_offered", found.address()).apply();
        if (Sheet.current() == null) {
            say("Your Deck is on this network", "PAIR", this::editDeckConnection);
        }
    }

    @Override
    public void editCrashAlert() {
        final EditText number = Ui.input(this, "Phone number", false);
        number.setInputType(InputType.TYPE_CLASS_PHONE);
        number.setText(prefs.getString(RideService.CRASH_CONTACT, ""));
        new Sheet(frame, "Crash alert",
                "If a hard hit during a ride is followed by the bike not moving, the phone"
                        + " sounds an alarm for 30 seconds. Tap I'm OK to cancel. Otherwise it"
                        + " texts your location to this number. It needs a SIM that can send"
                        + " texts, and it can miss a crash or raise a false alarm. Leave the"
                        + " number empty to turn it off.")
                .view(number)
                .action("Cancel", Ui.SECONDARY, true, null)
                .action("Save", Ui.PRIMARY, true, () -> {
                    String n = number.getText().toString().trim();
                    prefs.edit().putString(RideService.CRASH_CONTACT, n).apply();
                    settings.refresh();
                    if (n.isEmpty()) return;
                    List<String> wanted = new ArrayList<>();
                    if (checkSelfPermission(Manifest.permission.SEND_SMS)
                            != PackageManager.PERMISSION_GRANTED) {
                        wanted.add(Manifest.permission.SEND_SMS);
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED) {
                        wanted.add(Manifest.permission.POST_NOTIFICATIONS);
                    }
                    if (wanted.isEmpty()) say("Crash alert is on from your next ride");
                    else requestPermissions(wanted.toArray(new String[0]), REQ_SMS);
                })
                .show();
    }

    /**
     * One tap when the build carries its own Strava application: straight to
     * Strava's Authorize button, in the Strava app if it is installed. A
     * build without one asks for the rider's own application first.
     */
    @Override
    public void connectStrava(String thenSend) {
        Strava.sendOnceConnected(this, thenSend);
        if (Strava.hasBuiltInApp(this)) {
            launch(new Intent(Intent.ACTION_VIEW, Strava.begin(this, false)));
            return;
        }
        final EditText id = Ui.input(this, "Client ID", false);
        id.setInputType(InputType.TYPE_CLASS_NUMBER);
        id.setText(prefs.getString("strava_client_id", ""));
        final EditText secret = Ui.input(this, "Client Secret", true);
        secret.setText(prefs.getString("strava_client_secret", ""));
        LinearLayout form = Ui.column(this);
        form.addView(id);
        form.addView(secret, Ui.top(this, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)), 8));
        new Sheet(frame, "Connect Strava",
                "Create an API application at strava.com/settings/api with Authorization"
                        + " Callback Domain set to localhost, then enter its Client ID and"
                        + " Client Secret. Rides upload on their own after that.")
                .view(form)
                .action("Cancel", Ui.SECONDARY, true, null)
                .action("Connect", Ui.PRIMARY, false, () -> {
                    String clientId = id.getText().toString().trim();
                    String clientSecret = secret.getText().toString().trim();
                    if (clientId.isEmpty() || clientSecret.isEmpty()) {
                        say("Both the Client ID and Client Secret are needed");
                        return;
                    }
                    Sheet.dismissCurrent();
                    Strava.saveApp(this, clientId, clientSecret);
                    launch(new Intent(Intent.ACTION_VIEW, Strava.begin(this, true)));
                })
                .show();
    }

    @Override
    public void stravaChanged() {
        settings.refresh();
        ridesChanged();
    }

    @Override
    public void stravaSignIn(boolean ok, String message) {
        stravaChanged();
        final int earlier = ok ? Strava.unsentCount(this) : 0;
        if (earlier == 0) {
            say(message);
            return;
        }
        // Rides from before the rider connected: theirs to send or not.
        new Sheet(frame, "Strava connected",
                "New rides upload on their own from now on. You also have " + earlier
                        + (earlier == 1 ? " earlier ride" : " earlier rides")
                        + " on this phone. Send " + (earlier == 1 ? "it" : "them")
                        + " to Strava too?")
                .action("Not now", Ui.SECONDARY, true, null)
                .action(earlier == 1 ? "Send it" : "Send them", Ui.PRIMARY, true, () -> {
                    Strava.queueUnsent(this);
                    ridesChanged();
                    say("Sending " + earlier + (earlier == 1 ? " ride" : " rides")
                            + " to Strava");
                })
                .show();
    }

    /** The phone shows its own Health Connect screen; nothing is typed. */
    @Override
    public void connectHealth() {
        requestPermissions(Health.PERMISSIONS, REQ_HEALTH);
    }

    /** Pin from the drawer: first free ride-app slot, or ask which to replace. */
    @Override
    public void pin(final ComponentName app) {
        for (int i = 0; i < SLOT_COUNT; i++) {
            if (slotIntent(i) == null) {
                setSlot(i, app.flattenToString(), "Pinned to ride apps");
                return;
            }
        }
        PackageManager pm = getPackageManager();
        Sheet sheet = new Sheet(frame, "Ride apps are full", "Choose one to replace.");
        for (int i = 0; i < SLOT_COUNT; i++) {
            final int slot = i;
            ResolveInfo info = pm.resolveActivity(slotIntent(i), 0);
            String name = info == null ? "Slot " + (i + 1) : info.loadLabel(pm).toString();
            sheet.item(Icons.PIN, "Replace " + name, null, false,
                    () -> setSlot(slot, app.flattenToString(), "Pinned to ride apps"));
        }
        sheet.show();
    }

    /** Changes a slot and offers to put back what was there. */
    private void setSlot(final int slot, String value, String message) {
        final String key = "slot" + slot;
        final boolean had = prefs.contains(key);
        final String before = prefs.getString(key, null);
        prefs.edit().putString(key, value).apply();
        renderSlots();
        say(message, "UNDO", () -> {
            if (had) prefs.edit().putString(key, before).apply();
            else prefs.edit().remove(key).apply();
            renderSlots();
        });
    }

    // ---- Permissions -------------------------------------------------------

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestLocation(boolean thenStart) {
        startAfterGrant = thenStart;
        List<String> wanted = new ArrayList<>();
        wanted.add(Manifest.permission.ACCESS_FINE_LOCATION);
        wanted.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        requestPermissions(wanted.toArray(new String[0]), REQ_LOCATION);
    }

    @Override
    public void withLocation(Runnable then) {
        if (hasLocationPermission()) {
            then.run();
            return;
        }
        afterLocation = then;
        requestLocation(false);
    }

    @Override
    public void withBluetooth(Runnable then) {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                == PackageManager.PERMISSION_GRANTED) {
            then.run();
            return;
        }
        afterBluetooth = then;
        requestPermissions(new String[] {Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT}, REQ_BLUETOOTH);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
            int[] grantResults) {
        if (requestCode == REQ_BLUETOOTH) {
            Runnable then = afterBluetooth;
            afterBluetooth = null;
            boolean granted = grantResults.length > 0;
            for (int r : grantResults) granted &= r == PackageManager.PERMISSION_GRANTED;
            if (granted && then != null) then.run();
            else if (!granted) say("Allow Nearby devices to link the battery and controller");
            return;
        }
        if (requestCode == REQ_SMS) {
            if (checkSelfPermission(Manifest.permission.SEND_SMS)
                    == PackageManager.PERMISSION_GRANTED) {
                say("Crash alert is on from your next ride");
            } else {
                // Without it nothing could be sent, so do not leave it looking on.
                prefs.edit().remove(RideService.CRASH_CONTACT).apply();
                settings.refresh();
                say("Crash alert is off: allow SMS so it can text your contact");
            }
            return;
        }
        if (requestCode == REQ_HEALTH) {
            if (Health.allowed(this)) {
                Health.setOn(this, true);
                say(RideStore.load(this).length() > 0
                        ? "Health Connect is on. Your rides are being added"
                        : "Health Connect is on. Rides are added as you save them");
            } else {
                say("Health Connect was not allowed", "OPEN",
                        () -> launch(Health.manageIntent(this)));
            }
            settings.refresh();
            return;
        }
        if (requestCode != REQ_LOCATION) return;
        boolean granted = hasLocationPermission();
        Runnable then = afterLocation;
        afterLocation = null;
        if (granted && startAfterGrant) {
            startRide();
        } else if (granted) {
            startPassiveGps();
            if (then != null) then.run();
        } else {
            say("Location is needed for speed and ride recording");
        }
        startAfterGrant = false;
        render();
    }

    // ---- GPS ---------------------------------------------------------------

    /** Live speed while no ride is recording; RideService feeds state otherwise. */
    private void startPassiveGps() {
        if (listening || RideState.get().isRecording() || !hasLocationPermission()) return;
        try {
            locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 1000L, 0f, this);
            listening = true;
        } catch (SecurityException | IllegalArgumentException e) {
            listening = false;
        }
    }

    private void stopPassiveGps() {
        if (!listening) return;
        locationManager.removeUpdates(this);
        listening = false;
    }

    @Override
    public void onLocationChanged(Location location) {
        RideState.get().onLocation(location);
        maybeAutoStart(location);
    }

    /** Starts recording after a few seconds of sustained riding speed. */
    private void maybeAutoStart(Location l) {
        boolean fast = l.hasSpeed() && l.getSpeed() >= AUTO_START_MPS
                && (!l.hasAccuracy() || l.getAccuracy() <= 25f);
        fastFixes = fast ? fastFixes + 1 : 0;
        if (!l.hasSpeed() || l.getSpeed() < 1f) autoStartArmed = true;
        if (fastFixes >= AUTO_START_FIXES && autoStartArmed
                && !RideState.get().isRecording()
                && prefs.getBoolean("auto_start", true)) {
            fastFixes = 0;
            startRide();
            say("Ride started automatically");
        }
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

    // ---- Ride --------------------------------------------------------------

    @Override
    public void beginRide() {
        if (!RideState.get().isRecording()) toggleRide();
    }

    private void toggleRide() {
        if (RideState.get().isRecording()) {
            confirmEndRide();
        } else if (hasLocationPermission()) {
            startRide();
        } else {
            requestLocation(true);
        }
    }

    private void startRide() {
        stopPassiveGps();
        try {
            startForegroundService(new Intent(this, RideService.class)
                    .setAction(RideService.ACTION_START));
        } catch (RuntimeException e) {
            say("Could not start ride recording");
            startPassiveGps();
        }
    }

    /** Ending cannot be undone, so it asks first, with what is about to be saved. */
    private void confirmEndRide() {
        RideState s = RideState.get();
        new Sheet(frame, "End this ride?",
                Units.distance(this, s.distanceM()) + " " + Units.distanceLabel(this)
                        + " in " + Units.duration(s.movingMs()) + " moving."
                        + (Strava.isConnected(this) ? " It will be saved and sent to Strava."
                        : " It will be saved to this phone."))
                .action("Keep riding", Ui.SECONDARY, true, null)
                .action("End ride", Ui.DANGER_OUTLINE, true, this::endRide)
                .show();
    }

    private void endRide() {
        String result = RideStore.finish(this);
        autoStartArmed = false;
        fastFixes = 0;
        stopService(new Intent(this, RideService.class));
        startPassiveGps();
        if (RideStore.load(this).length() > 0 && result.startsWith("Ride saved")) {
            say(result, "VIEW", () -> rides.open());
        } else {
            say(result);
        }
        render();
    }

    // ---- Flashlight gesture ------------------------------------------------

    @Override
    public void setChopEnabled(boolean enabled) {
        prefs.edit().putBoolean(ChopService.PREF, enabled).apply();
        if (enabled) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                        new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
            }
            startChopService();
            say("Chop the phone twice to switch the flashlight. Paused during rides");
        } else {
            stopService(new Intent(this, ChopService.class));
        }
    }

    private void startChopService() {
        try {
            startForegroundService(new Intent(this, ChopService.class));
        } catch (RuntimeException e) {
            // Background-start restriction; retried on the next resume.
        }
    }

    @Override
    public void onRideStateChanged() {
        render();
    }

    // ---- Rendering ---------------------------------------------------------

    private void render() {
        RideState state = RideState.get();
        boolean recording = state.isRecording();

        // The service can end a ride on its own, so the flag follows the state.
        if (recording) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            startPassiveGps();
        }

        if (!hasLocationPermission()) {
            gpsStatus.set("LOCATION OFF", Ui.DANGER);
        } else if (state.isPaused()) {
            gpsStatus.set("PAUSED", Ui.WARN);
        } else if (state.hasFix()) {
            gpsStatus.set(recording ? "RECORDING" : "GPS LOCKED", Ui.OK);
        } else {
            gpsStatus.set("SEARCHING GPS", Ui.WARN);
        }

        gauge.setMetric(Units.metric(this));
        gauge.setSpeed(state.speedMps(), state.hasFix());
        gauge.setTopSpeed(recording ? state.topSpeedMps() : 0f);
        gauge.setContentDescription(state.hasFix()
                ? Units.speed(this, state.speedMps()) + " " + Units.speedLabel(this)
                : "Speed unavailable, no GPS fix");

        String speedUnit = Units.speedLabel(this).toLowerCase(java.util.Locale.US);
        tripValue.setText(Ui.withUnit(Units.distance(this, state.distanceM()),
                Units.distanceLabel(this)));
        timeValue.setText(Units.duration(state.movingMs()));
        topValue.setText(Ui.withUnit(Units.speed(this, state.topSpeedMps()), speedUnit));
        avgValue.setText(Ui.withUnit(Units.speed(this, state.avgSpeedMps()), speedUnit));
        stopsValue.setText(String.valueOf(state.stops()));
        climbValue.setText(Ui.withUnit(Units.climb(this, state.climbM()),
                Units.climbLabel(this)));

        // Also on the one-second tick, so a reading that went stale drops off.
        renderBikeStrip();

        if (rideButton == null || rideButtonRecording != recording) {
            rideButtonRecording = recording;
            rideButton = recording
                    ? Ui.button(this, "END RIDE", Icons.SQUARE, Ui.DANGER_OUTLINE)
                    : Ui.button(this, "START RIDE", Icons.PLAY, Ui.PRIMARY);
            rideButton.setOnClickListener(v -> toggleRide());
            rideButtonSlot.removeAllViews();
            rideButtonSlot.addView(rideButton, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
    }

    /** The powertrain at a glance; rebuilt only when what it shows changes. */
    private void renderBikeStrip() {
        Bike link = Bike.get(this);
        AntBms.Data b = link.battery();
        Fardriver.Live c = link.controller();
        gauge.setPower(b != null || c != null, link.powerW(), link.peakPowerW());
        String key = link.summaryKey();
        if (key.equals(bikeStripKey)) return;
        bikeStripKey = key;
        bikeStrip.removeAllViews();

        if (b == null && c == null) {
            // Nothing live: say what to do, or what the link is doing.
            boolean linked = link.anyConfigured();
            bikeStrip.addView(Ui.icon(this, Icons.BLUETOOTH, 20, Ui.TEXT_2));
            LinearLayout text = Ui.column(this);
            TextView t = Ui.body(this, linked ? "Bike link" : "Link your bike", Ui.TEXT);
            t.setSingleLine(true);
            text.addView(t);
            TextView d = Ui.small(this, !linked ? "Live battery, power and tuning"
                    : link.batteryLinked() ? link.batteryStatus() : link.controllerStatus(),
                    Ui.TEXT_3);
            d.setSingleLine(true);
            d.setEllipsize(TextUtils.TruncateAt.END);
            text.addView(d, Ui.top(this, Ui.matchWrap(), 2));
            bikeStrip.addView(text, Ui.left(this, Ui.weighted(), 12));
            bikeStrip.addView(Ui.icon(this, Icons.CHEVRON_RIGHT, 20, Ui.TEXT_3));
            return;
        }

        int soc = b != null ? b.soc : c.soc;
        addBikeCell("BATTERY", soc < 0 ? null : String.valueOf(soc), "%",
                b != null && b.hasProblem() ? Ui.DANGER
                        : soc >= 0 && soc <= 15 ? Ui.DANGER : soc >= 0 && soc <= 30 ? Ui.WARN
                        : Ui.TEXT, true);
        float kw = link.powerW() / 1000f;
        addBikeCell("POWER", String.format(java.util.Locale.US, "%.1f", Math.abs(kw)), "kW",
                kw < -0.05f ? Ui.OK : Ui.TEXT, false);
        // The hotter of controller and battery, since either can cut power.
        int temp = Integer.MIN_VALUE;
        if (c != null) temp = Math.max(temp, c.mosfetTempC);
        if (b != null) temp = Math.max(temp, Math.max(b.maxTempC(), b.mosfetTempC));
        addBikeCell("TEMP", temp == Integer.MIN_VALUE ? null : String.valueOf(temp), "\u00B0C",
                temp >= 85 ? Ui.DANGER : temp >= 70 ? Ui.WARN : Ui.TEXT, false);
        boolean fault = c != null && c.faults != 0;
        // The pretend bike says so in the cell that would otherwise name the mode.
        if (link.demo() && !fault) {
            addBikeCell("BIKE", "Demo", "", Ui.WARN, false);
        } else {
            addBikeCell(fault ? "FAULT" : "MODE",
                    c == null ? null : fault ? "!" : c.speedModeName(),
                    "", fault ? Ui.DANGER : Ui.TEXT, false);
        }
        bikeStrip.addView(Ui.icon(this, Icons.CHEVRON_RIGHT, 20, Ui.TEXT_3));
    }

    private void addBikeCell(String name, String value, String unit, int color, boolean first) {
        if (!first) {
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    Math.max(1, dp(1)), ViewGroup.LayoutParams.MATCH_PARENT);
            rlp.setMargins(0, dp(6), dp(12), dp(6));
            bikeStrip.addView(Ui.divider(this), rlp);
        }
        LinearLayout cell = Ui.column(this);
        cell.addView(Ui.label(this, name));
        TextView v = Ui.value(this, "", 17);
        if (value == null) {
            v.setText("--");
            v.setTextColor(Ui.TEXT_3);
        } else {
            v.setText(Ui.withUnit(value, unit));
            v.setTextColor(color);
        }
        cell.addView(v, Ui.top(this, Ui.matchWrap(), 6));
        bikeStrip.addView(cell, Ui.weighted());
    }

    // ---- UI construction ---------------------------------------------------

    private View buildUi() {
        final LinearLayout root = Ui.column(this);

        // Layers, back to front: dashboard, screens, then sheets and messages.
        frame = new FrameLayout(this);
        frame.setBackgroundColor(Ui.BG);
        frame.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        drawer = new AppDrawer(this, this);
        rides = new RidesPanel(this, this);
        band = new BandPanel(this, this);
        rideDetail = new RideDetailPanel(this, this);
        copilot = new CopilotView(this, this);
        bike = new BikePanel(this, this);
        tune = new TunePanel(this, this);
        deck = new DeckView(this, this);
        fullDeck = new FullDeck(this, this);
        settings = new SettingsPanel(this, this);
        panels.add(drawer);
        panels.add(rides);
        panels.add(band);
        panels.add(copilot);
        panels.add(bike);
        panels.add(tune);
        panels.add(deck);
        panels.add(rideDetail);
        panels.add(fullDeck);
        panels.add(settings);
        for (Panel p : panels) {
            frame.addView(p, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            p.setOnToggle(this::updateDial);
        }

        frame.setOnApplyWindowInsetsListener((v, insets) -> {
            int system = WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout();
            Insets bars = insets.getInsets(system);
            Insets typing = insets.getInsets(system | WindowInsets.Type.ime());
            // The dashboard has nothing to type into, so it stays put behind
            // the keyboard; screens and sheets move up to stay reachable.
            root.setPadding(dp(16) + bars.left, dp(4) + bars.top,
                    dp(16) + bars.right, dp(12) + bars.bottom);
            for (Panel p : panels) {
                p.setPadding(dp(16) + typing.left, typing.top,
                        dp(16) + typing.right, typing.bottom);
            }
            Sheet.setInsets(typing.top, typing.bottom);
            Snack.setInsets(typing.top, typing.bottom);
            Tour.setInsets(typing.top, typing.bottom);
            return insets;
        });

        // Header: time and date on the left, GPS status and settings on the right.
        LinearLayout header = Ui.row(this);
        LinearLayout time = Ui.column(this);
        TextClock clock = new TextClock(this);
        clock.setFormat12Hour("h:mm");
        clock.setFormat24Hour("HH:mm");
        clock.setTextSize(TypedValue.COMPLEX_UNIT_SP, Ui.T_TITLE);
        clock.setTextColor(Ui.TEXT);
        clock.setTypeface(Ui.monoBold);
        clock.setFontFeatureSettings("tnum");
        clock.setIncludeFontPadding(false);
        time.addView(clock);
        TextClock date = new TextClock(this);
        date.setFormat12Hour("EEE d MMM");
        date.setFormat24Hour("EEE d MMM");
        date.setAllCaps(true);
        date.setTextSize(TypedValue.COMPLEX_UNIT_SP, Ui.T_LABEL);
        date.setTextColor(Ui.TEXT_3);
        date.setTypeface(Ui.mono);
        date.setLetterSpacing(0.1f);
        date.setIncludeFontPadding(false);
        time.addView(date, Ui.top(this, Ui.wrap(), 4));
        header.addView(time, Ui.weighted());
        gpsStatus = new Ui.Pill(this);
        gpsStatus.setOnClickListener(v -> {
            if (!hasLocationPermission()) requestLocation(false);
        });
        header.addView(gpsStatus, Ui.wrap());
        gear = Ui.iconButton(this, Icons.SETTINGS, "Settings");
        gear.setOnClickListener(v -> settings.open());
        header.addView(gear, Ui.left(this, new LinearLayout.LayoutParams(dp(48), dp(48)), 4));
        LinearLayout.LayoutParams headerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        headerLp.rightMargin = -dp(12); // the gear's glyph sits on the page margin
        root.addView(header, headerLp);

        // Speedometer. Takes the spare height; tap switches mph / km/h.
        gauge = new GaugeView(this);
        gauge.setOnClickListener(v -> {
            final boolean was = Units.metric(this);
            prefs.edit().putBoolean("metric", !was).apply();
            render();
            settings.refresh();
        });
        root.addView(gauge, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Trip stats: two rows of three inside one card.
        LinearLayout stats = Ui.column(this);
        stats.setBackground(Ui.panel(this, Ui.SURFACE, Ui.HAIRLINE, 16));
        stats.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout statsTop = Ui.row(this);
        tripValue = stat(statsTop, "TRIP");
        timeValue = stat(statsTop, "MOVING");
        topValue = stat(statsTop, "TOP");
        stats.addView(statsTop, Ui.matchWrap());
        View rule = Ui.divider(this);
        LinearLayout.LayoutParams ruleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        ruleLp.topMargin = dp(12);
        ruleLp.bottomMargin = dp(12);
        stats.addView(rule, ruleLp);
        LinearLayout statsBottom = Ui.row(this);
        avgValue = stat(statsBottom, "AVG");
        stopsValue = stat(statsBottom, "STOPS");
        climbValue = stat(statsBottom, "CLIMB");
        stats.addView(statsBottom, Ui.matchWrap());
        root.addView(stats, Ui.matchWrap());
        statsCard = stats;

        // Primary action.
        rideButtonSlot = new FrameLayout(this);
        root.addView(rideButtonSlot, Ui.top(this, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)), 12));

        // Bike link: battery and controller at a glance.
        bikeStrip = Ui.row(this);
        bikeStrip.setBackground(Ui.pressable(this, Ui.SURFACE, Ui.HAIRLINE, 16));
        bikeStrip.setPadding(dp(16), dp(8), dp(12), dp(8));
        bikeStrip.setOnClickListener(v -> bike.open());
        root.addView(bikeStrip, Ui.top(this, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(64)), 12));
        renderBikeStrip();

        // Ride apps: tap to open, long-press to change.
        slotRow = Ui.row(this);
        root.addView(slotRow, Ui.top(this, Ui.matchWrap(), 12));

        // Dock: the other destinations.
        dock = Ui.row(this);
        addDock(dock, Icons.LAYOUT_GRID, "Apps", v -> drawer.open());
        addDock(dock, Icons.ROUTE, "Rides", v -> rides.open());
        addDock(dock, Icons.WATCH, "Band", v -> band.open());
        addDock(dock, Icons.SPARKLES, "Copilot", v -> copilot.open());
        addDock(dock, Icons.MONITOR, "Deck", v -> deck.open());
        root.addView(dock, Ui.top(this, Ui.matchWrap(), 4));

        return frame;
    }

    private TextView stat(LinearLayout parent, String name) {
        LinearLayout col = Ui.column(this);
        col.addView(Ui.label(this, name), Ui.matchWrap());
        TextView v = Ui.value(this, "", Ui.T_TITLE);
        col.addView(v, Ui.top(this, Ui.matchWrap(), 8));
        parent.addView(col, Ui.weighted());
        return v;
    }

    private void addDock(LinearLayout parent, String icon, String name,
            View.OnClickListener click) {
        LinearLayout item = Ui.column(this);
        item.setGravity(Gravity.CENTER);
        item.setBackground(Ui.ghost(this, 12));
        item.addView(Ui.icon(this, icon, 22, Ui.TEXT));
        TextView l = Ui.small(this, name, Ui.TEXT_2);
        l.setTextSize(TypedValue.COMPLEX_UNIT_SP, Ui.T_LABEL);
        l.setSingleLine(true);
        l.setEllipsize(TextUtils.TruncateAt.END);
        l.setIncludeFontPadding(false);
        item.addView(l, Ui.top(this, Ui.wrap(), 6));
        item.setOnClickListener(click);
        item.setContentDescription(name);
        Ui.press(item);
        parent.addView(item, new LinearLayout.LayoutParams(0, dp(56), 1f));
    }

    private void renderSlots() {
        slotRow.removeAllViews();
        PackageManager pm = getPackageManager();
        for (int i = 0; i < SLOT_COUNT; i++) {
            final int slot = i;
            final Intent launch = slotIntent(slot);
            ResolveInfo info = launch == null ? null : pm.resolveActivity(launch, 0);
            LinearLayout t;
            if (info == null) {
                t = slotTile(null, "Add app");
                t.setOnClickListener(v -> showAppPicker(slot));
            } else {
                t = slotTile(info.loadIcon(pm), info.loadLabel(pm).toString());
                t.setOnClickListener(v -> launch(launch));
            }
            t.setOnLongClickListener(v -> {
                showAppPicker(slot);
                return true;
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(72), 1f);
            if (i > 0) lp.leftMargin = dp(8);
            slotRow.addView(t, lp);
        }
    }

    /** A filled slot shows the app; an empty one is a dashed outline with a plus. */
    private LinearLayout slotTile(Drawable appIcon, String name) {
        LinearLayout t = Ui.column(this);
        t.setGravity(Gravity.CENTER);
        ImageView icon = new ImageView(this);
        if (appIcon != null) {
            icon.setImageDrawable(appIcon);
            t.setBackground(Ui.pressable(this, Ui.SURFACE, Ui.HAIRLINE, 16));
            t.addView(icon, new LinearLayout.LayoutParams(dp(28), dp(28)));
        } else {
            icon.setImageDrawable(Icons.of(this, Icons.PLUS, Ui.TEXT_3));
            GradientDrawable dashed = new GradientDrawable();
            dashed.setCornerRadius(dp(16));
            dashed.setStroke(Math.max(1, dp(1)), Ui.HAIRLINE_HI, dp(4), dp(4));
            t.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x24FFFFFF), dashed,
                    Ui.panel(this, 0xFFFFFFFF, 0, 16)));
            t.addView(icon, new LinearLayout.LayoutParams(dp(20), dp(20)));
        }
        TextView l = Ui.small(this, name, appIcon == null ? Ui.TEXT_3 : Ui.TEXT_2);
        l.setTextSize(TypedValue.COMPLEX_UNIT_SP, Ui.T_LABEL);
        l.setSingleLine(true);
        l.setEllipsize(TextUtils.TruncateAt.END);
        l.setGravity(Gravity.CENTER);
        l.setIncludeFontPadding(false);
        l.setPadding(dp(4), 0, dp(4), 0);
        t.addView(l, Ui.top(this, Ui.matchWrap(), appIcon == null ? 8 : 6));
        t.setContentDescription(name);
        Ui.press(t);
        return t;
    }

    /** The app assigned to a slot, or the bundled maps app for an unset slot 0. */
    private Intent slotIntent(int slot) {
        String saved = prefs.getString("slot" + slot, null);
        if (saved != null) {
            ComponentName cn = ComponentName.unflattenFromString(saved);
            return cn == null ? null : AppDrawer.launchIntent(cn);
        }
        if (slot == 0) {
            return getPackageManager().getLaunchIntentForPackage(DEFAULT_MAPS_PACKAGE);
        }
        return null;
    }

    /** Pick the app for a slot, or clear it. */
    private void showAppPicker(final int slot) {
        Sheet sheet = new Sheet(frame, "Ride app " + (slot + 1),
                "Shown on the dashboard for one-tap access while riding.");
        if (slotIntent(slot) != null) {
            // An empty value (rather than removal) keeps slot 0 from falling
            // back to the bundled maps app again.
            sheet.item(Icons.X, "Clear this slot", null, true,
                    () -> setSlot(slot, "", "Slot cleared"));
        }
        List<AppDrawer.App> apps = drawer.apps();
        for (final AppDrawer.App app : apps) {
            sheet.item(app.icon, app.label, () -> setSlot(slot,
                    app.component.flattenToString(), app.label + " pinned"));
        }
        if (apps.isEmpty()) sheet.view(Ui.body(this, "No apps installed yet", Ui.TEXT_3));
        sheet.show();
    }

    private int dp(int v) {
        return Ui.dp(this, v);
    }
}
