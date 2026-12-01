package com.maxapacity.ride;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Deck mode: the MAXAPACITY Deck (the Mac service behind the Car Thing desk
 * dashboard) on the phone. Shows whether the Car Thing is linked, the channel,
 * the video pipeline, what Claude is working on and recent alerts, and sends
 * the Deck's own actions: Mac volume, mute and the Launch tiles.
 *
 * Talks to the Deck's /api/state and /api/action wherever {@link Deck} has found
 * it: on the home network once paired, or down a USB cable.
 */
final class DeckView extends Panel {

    private static final long POLL_MS = 2000;
    private static final long RELOOK_MS = 4000;

    private final Host host;
    private final LinearLayout content;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean loadedOnce;
    private int generation;
    /** What is on screen, so a poll that changes nothing does not rebuild it. */
    private String shownState = "";
    /** The link this screen was last built for. */
    private String showing = "";

    private final Runnable poll = this::fetchState;
    /**
     * While no Deck is linked, keep looking: a cable plugged in announces
     * nothing, and a network that drops the Deck's announcement has to be
     * asked directly (which the link spaces out by itself).
     */
    private final Runnable relook = new Runnable() {
        @Override
        public void run() {
            Deck.get(getContext()).search(false);
            main.postDelayed(this, RELOOK_MS);
        }
    };

    DeckView(Context context, Host host) {
        super(context, "Deck");
        this.host = host;
        View edit = Ui.iconButton(context, Icons.LINK, "Deck connection");
        edit.setOnClickListener(v -> {
            if (PhoneDeck.running) receiverDetails();
            else host.editDeckConnection();
        });
        setHeaderAction(edit);
        content = addScrollContent();
    }

    @Override
    protected void onOpen() {
        Deck.get(getContext()).search(false);
        stayAwake(true);
        restart();
    }

    @Override
    protected void onClose() {
        stayAwake(false);
        stopPolling();
        PhoneDeck.watched = false;
    }

    /**
     * A phone left on this screen on a charger is a desk display, so it stays
     * lit. On battery the screen times out as usual.
     */
    private void stayAwake(boolean showing) {
        BatteryManager battery = getContext().getSystemService(BatteryManager.class);
        setKeepScreenOn(showing && battery != null && battery.isCharging());
    }

    /** Stop talking to the Mac while the launcher is in the background. */
    @Override
    void onHostPause() {
        stopPolling();
        PhoneDeck.watched = false;
    }

    @Override
    void onHostResume() {
        stayAwake(true);
        restart();
    }

    /** Starts again from what the link is now. */
    void restart() {
        stopPolling();
        homeHolds = -1;
        receiverText = "";
        loadedOnce = false;
        shownState = "";
        if (PhoneDeck.running) {
            showReceiver();
            return;
        }
        Deck d = Deck.get(getContext());
        showing = key(d);
        if (d.state() == Deck.LINKED) {
            showLoading();
            fetchState();
            return;
        }
        if (d.state() == Deck.FOUND) showPair();
        else showEmpty();
        main.postDelayed(relook, RELOOK_MS);
    }

    /** The link came up, dropped or moved to another address, or rides moved on their way home. */
    void linkChanged() {
        Deck d = Deck.get(getContext());
        if (!isOpen()) return;
        if (!showing.equals(key(d))) {
            restart();
        } else if (syncBox != null && syncBox.getParent() == content && !syncKey(d).equals(shownSync)) {
            // Where the rides stand changed and nothing else did: only that card is redrawn,
            // so the rest of the screen keeps its place.
            fillSync(d);
        }
    }

    /** Everything about the link this screen draws from. */
    private static String key(Deck d) {
        return d.state() + " " + d.address() + " " + d.searching() + " " + d.onNetwork();
    }

    private void stopPolling() {
        generation++; // replies to requests already in flight are dropped
        main.removeCallbacks(poll);
        main.removeCallbacks(relook);
        main.removeCallbacks(receiverRefresh);
    }

    private String baseUrl() {
        return "http://" + Deck.get(getContext()).address();
    }

    // ---- Network ---------------------------------------------------------

    private void fetchState() {
        // The link went between polls: show what is true now instead of asking nobody.
        if (Deck.get(getContext()).state() != Deck.LINKED) {
            restart();
            return;
        }
        final int gen = generation;
        final String url = baseUrl() + "/api/state";
        final String token = Deck.get(getContext()).requestKey();
        // What the home phone holds is only compared with what this phone has sent when
        // nothing was on its way between the asking and the answer.
        final int sentAtAsk = Deck.get(getContext()).ridesHome();
        final boolean busyAtAsk = Deck.get(getContext()).sending();
        io.execute(() -> {
            JSONObject state = null;
            String error = null;
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(6000);
                if (!token.isEmpty()) conn.setRequestProperty("x-deck-token", token);
                int code = conn.getResponseCode();
                if (code == 401) {
                    error = "This phone is no longer paired with the Deck";
                } else if (code != 200) {
                    error = "The Deck answered with error " + code;
                } else {
                    state = new JSONObject(read(conn.getInputStream()));
                }
                conn.disconnect();
            } catch (IOException | RuntimeException e) {
                error = "The Deck stopped answering. Is the Mac awake and on this network?";
            } catch (JSONException e) {
                error = "The Deck sent something this app could not read";
            }
            final JSONObject fState = state;
            final String fError = error;
            main.post(() -> {
                if (gen != generation) return;
                if (fState != null) {
                    loadedOnce = true;
                    Deck d = Deck.get(getContext());
                    showState(fState, !busyAtAsk && !d.sending() && d.ridesHome() == sentAtAsk);
                } else {
                    if (!loadedOnce) {
                        showError(fError);
                    } else {
                        // Keep the last good screen; just say the link dropped.
                        status.set("RECONNECTING", Ui.WARN);
                    }
                    // Find out where the Deck is now; this screen follows the answer.
                    Deck.get(getContext()).refresh();
                }
                main.postDelayed(poll, POLL_MS);
            });
        });
    }

    private void act(final JSONObject action, String toast) {
        final String url = baseUrl() + "/api/action";
        final String token = Deck.get(getContext()).requestKey();
        if (toast != null) host.say(toast);
        io.execute(() -> {
            boolean ok;
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(6000);
                conn.setDoOutput(true);
                conn.setRequestMethod("POST");
                if (!token.isEmpty()) conn.setRequestProperty("x-deck-token", token);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(action.toString().getBytes(StandardCharsets.UTF_8));
                }
                ok = conn.getResponseCode() == 200;
                conn.disconnect();
            } catch (IOException | RuntimeException e) {
                ok = false;
            }
            if (!ok) {
                main.post(() -> host.say("The Mac did not get that. Check the Deck connection"));
            }
        });
    }

    private static JSONObject action(String type, String key, Object value) {
        try {
            JSONObject a = new JSONObject().put("t", type);
            if (key != null) a.put(key, value);
            return a;
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = stream.read(chunk)) > 0) buf.write(chunk, 0, n);
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    // ---- States ---------------------------------------------------------

    private void showEmpty() {
        Context c = getContext();
        Deck d = Deck.get(c);
        boolean busy = d.state() == Deck.LOOKING || d.searching();
        content.removeAllViews();
        if (d.everLinked()) {
            // A phone that has a Deck spends most of its life away from it. That is not a
            // fault to report: it says where the rides stand, and what happens when it is home.
            status.set(!d.onNetwork() ? "AWAY" : busy ? "SEARCHING" : "NOT IN REACH", Ui.TEXT_3);
            syncCard(d);
            LinearLayout group = Ui.column(c);
            group.setBackground(Ui.panel(c, Ui.SURFACE, Ui.HAIRLINE, 16));
            group.setClipToOutline(true);
            tapRow(group, Icons.LINK, "Deck connection", !d.onNetwork()
                    ? "Not on Wi-Fi. Your Deck is looked for when this phone is"
                    : busy ? "Looking for your Deck on this Wi-Fi"
                    : "No Deck has answered on this Wi-Fi", host::editDeckConnection);
            tapRow(group, Icons.MONITOR, "Make this phone my Deck",
                    "Receive rides here instead of sending them", this::startReceiver);
            content.addView(group, Ui.top(c, Ui.matchWrap(), 12));
            return;
        }
        status.set(!d.onNetwork() ? "NO WI-FI" : busy ? "SEARCHING" : "NOT FOUND", Ui.TEXT_3);
        role("Make this phone my Deck", "Leave this phone at home to receive rides over Wi-Fi.",
                Icons.MONITOR, this::startReceiver);
        role("Connect to my Deck", "Send rides from this phone when you get home.",
                Icons.LINK, host::editDeckConnection);
    }

    private void role(String title, String detail, String icon, Runnable action) {
        Context c = getContext();
        LinearLayout card = Ui.card(c);
        card.setBackground(Ui.pressable(c, Ui.SURFACE, Ui.HAIRLINE, 16));
        card.addView(Ui.icon(c, icon, 24, Ui.ACCENT));
        card.addView(Ui.title(c, title), Ui.top(c, Ui.matchWrap(), 12));
        card.addView(Ui.body(c, detail, Ui.TEXT_2), Ui.top(c, Ui.matchWrap(), 4));
        card.setOnClickListener(v -> action.run());
        content.addView(card, Ui.top(c, Ui.matchWrap(), content.getChildCount() == 0 ? 0 : 12));
    }

    void startReceiver() {
        PhoneDeck.enable(getContext(), true);
        // A ride that lands while nobody is looking is told with a notice.
        host.allowNotices();
        if (!isOpen()) open();
        stopPolling();
        showReceiver();
    }

    private void addHostButton() {
        role("Make this phone my Deck", "Receive rides here on home Wi-Fi.", Icons.MONITOR, this::startReceiver);
    }

    private final Runnable receiverRefresh = () -> {
        if (PhoneDeck.running) showReceiver();
        else restart();
    };
    /** The auto-sync card on screen, and what it was drawn from. */
    private LinearLayout syncBox;
    private String shownSync = "";
    /**
     * How many of this phone's rides the home phone said it holds, and how
     * many this phone had sent when it said so. -1 when it has not said, or
     * when this phone's own count has moved on since.
     */
    private int homeHolds = -1;
    private int homeSent;
    private String receiverText = "";
    /** The sheet showing a pairing code, while it is up. */
    private Sheet pairing;
    /** How many pairings there had been when this screen last said so. */
    private long pairingsSeen = PhoneDeck.pairings();
    private java.util.List<DeckInbox.Ride> inbox = java.util.Collections.emptyList();
    private long inboxRevision = -1;
    private boolean loadingInbox;
    private java.util.List<double[]> preview = java.util.Collections.emptyList();

    private void loadInbox() {
        long revision = PhoneDeckRequest.revision();
        if (loadingInbox || inboxRevision == revision) return;
        loadingInbox = true;
        Context c = getContext().getApplicationContext();
        io.execute(() -> {
            java.util.List<DeckInbox.Ride> entries = DeckInbox.load(c);
            java.util.List<double[]> track = entries.isEmpty() ? java.util.Collections.emptyList()
                    : RideDetailPanel.readTrack(entries.get(0).route);
            main.post(() -> {
                loadingInbox = false;
                inboxRevision = revision;
                inbox = entries;
                preview = track;
                receiverText = "";
                if (isOpen() && isShown() && PhoneDeck.running && hasWindowFocus()) showReceiver();
            });
        });
    }

    private static String time(Context c, long when) {
        return DateUtils.formatDateTime(c, when,
                DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_SHOW_DATE);
    }

    /** "today at 5:36 PM", or "Nov 30 at 5:36 PM" for another day. */
    static String when(Context c, long at) {
        String clock = DateUtils.formatDateTime(c, at, DateUtils.FORMAT_SHOW_TIME);
        if (DateUtils.isToday(at)) return "today at " + clock;
        return DateUtils.formatDateTime(c, at, DateUtils.FORMAT_SHOW_DATE
                | DateUtils.FORMAT_ABBREV_MONTH | DateUtils.FORMAT_NO_YEAR) + " at " + clock;
    }

    private static String rides(int n) {
        return n == 1 ? "1 ride" : n + " rides";
    }

    /** Everything the sync card draws from, so a poll that changes none of it rebuilds nothing. */
    private String syncKey(Deck d) {
        return d.sending() + d.progress() + d.ridesWaiting() + " " + d.ridesHome() + " "
                + d.lastSync() + d.problem() + d.state() + d.uploads() + " " + missingAtHome(d);
    }

    /**
     * How many rides this phone has sent that the home phone no longer holds:
     * a new home phone, or one that was wiped. Only said from a moment when
     * both counts stood still. Once this phone's count moves, by a ride going
     * home or one being deleted, what the home phone said is out of date and
     * nothing is claimed until it says again.
     */
    private int missingAtHome(Deck d) {
        if (homeHolds >= 0 && d.ridesHome() != homeSent) homeHolds = -1;
        if (homeHolds < 0 || d.state() != Deck.LINKED || d.sending()) return 0;
        return Math.max(0, homeSent - homeHolds);
    }

    /**
     * Where the riding phone's rides stand: all home, on their way, or
     * waiting, and when waiting, what for.
     */
    private void syncCard(Deck d) {
        Context c = getContext();
        syncBox = Ui.card(c);
        fillSync(d);
        content.addView(syncBox, Ui.top(c, Ui.matchWrap(), content.getChildCount() == 0 ? 0 : 12));
    }

    private void fillSync(final Deck d) {
        Context c = getContext();
        LinearLayout card = syncBox;
        card.removeAllViews();
        shownSync = syncKey(d);
        card.addView(Ui.label(c, "AUTO-SYNC"));
        int waiting = d.ridesWaiting();
        int home = d.ridesHome();
        int missing = missingAtHome(d);
        String headline;
        String detail = "";
        String trouble = "";
        if (d.sending()) {
            headline = d.progress();
        } else if (waiting == 0 && missing > 0) {
            headline = (missing == 1 ? "1 ride is" : missing + " rides are") + " missing at home";
            trouble = "This phone has sent " + rides(home) + ". Your home Deck holds "
                    + (homeHolds == 0 ? "none of them." : "only " + homeHolds + ".");
        } else if (waiting == 0) {
            headline = home == 0 ? "Nothing to send yet" : home == 1 ? "Your ride is home"
                    : "Every ride is home";
            detail = home == 0 ? "A ride goes home by itself once it is saved and this phone is on"
                    + " your Deck's Wi-Fi."
                    : rides(home) + " on your Deck" + (d.lastSync() > 0 ? ". Last sent "
                    + when(c, d.lastSync()) + "." : ".");
        } else {
            headline = rides(waiting) + " waiting";
            if (d.state() != Deck.LINKED) {
                detail = (waiting == 1 ? "It goes" : "They go") + " by " + (waiting == 1 ? "itself"
                        : "themselves") + " the next time this phone is on your Deck's Wi-Fi.";
            } else if (!d.uploads()) {
                trouble = "Ride upload is switched off on the Deck.";
            } else if (!d.problem().isEmpty()) {
                trouble = d.problem() + ".";
            } else {
                detail = "Your Deck is in reach.";
            }
        }
        TextView title = Ui.title(c, headline);
        title.setSingleLine(false);
        card.addView(title, Ui.top(c, Ui.matchWrap(), 8));
        if (!detail.isEmpty()) {
            card.addView(Ui.even(Ui.small(c, detail, Ui.TEXT_2)), Ui.top(c, Ui.matchWrap(), 4));
        }
        if (!trouble.isEmpty()) {
            card.addView(Ui.even(Ui.small(c, trouble, Ui.WARN)), Ui.top(c, Ui.matchWrap(), 4));
        }
        final Deck.Done said = (ok, why) -> host.say(ok ? "Every ride is home"
                : why == null ? "Your Deck is not in reach" : why);
        if (waiting > 0 && !d.sending()) {
            View now = Ui.button(c, "Sync now", Icons.REFRESH_CW, Ui.SECONDARY);
            now.setOnClickListener(v -> d.offload(said));
            card.addView(now, Ui.top(c, Ui.matchWrap(), 12));
        } else if (missing > 0 && !d.sending()) {
            // Every ride is offered again. The ones the Deck still holds do not travel twice.
            View again = Ui.button(c, "Send them again", Icons.REFRESH_CW, Ui.SECONDARY);
            again.setOnClickListener(v -> d.sendAllAgain(said));
            card.addView(again, Ui.top(c, Ui.matchWrap(), 12));
        }
    }

    private void inboxCards() {
        Context c = getContext();
        content.addView(Ui.label(c, "RIDE INBOX  ·  " + inbox.size()), Ui.top(c, Ui.matchWrap(), 24));
        boolean first = true;
        for (DeckInbox.Ride ride : inbox) {
            JSONObject r = ride.stats;
            LinearLayout card = Ui.card(c);
            card.setBackground(Ui.pressable(c, Ui.SURFACE, Ui.HAIRLINE, 16));
            card.addView(Ui.label(c, time(c, r.optLong("start"))));
            card.addView(Ui.title(c, Units.distance(c, r.optDouble("distanceM")) + " " + Units.distanceLabel(c)),
                    Ui.top(c, Ui.matchWrap(), 8));
            card.addView(Ui.small(c, ride.source + "  ·  " + Units.duration(r.optLong("movingMs")) + " moving", Ui.TEXT_2));
            if (first && preview.size() >= 2) {
                card.addView(new RideDetailPanel.RouteView(c, preview),
                        Ui.top(c, new LinearLayout.LayoutParams(-1, dp(116)), 12));
            }
            card.setOnClickListener(v -> host.showReceivedRide(ride));
            content.addView(card, Ui.top(c, Ui.matchWrap(), first ? 8 : 12));
            first = false;
        }
    }

    /** Whether this phone lets the receiver run in the background without holding it back. */
    private static boolean unrestricted(Context c) {
        PowerManager power = c.getSystemService(PowerManager.class);
        return power == null || power.isIgnoringBatteryOptimizations(c.getPackageName());
    }

    /** The code on show was used: put it away and say who is paired. */
    private void pairedJustNow() {
        long now = PhoneDeck.pairings();
        if (now == pairingsSeen) return;
        pairingsSeen = now;
        if (pairing != null && Sheet.current() == pairing) pairing.dismiss();
        pairing = null;
        host.say("Paired with " + PhoneDeck.lastPaired + ". Its rides will arrive here by"
                + " themselves");
    }

    private void showReceiver() {
        Context c = getContext();
        boolean ready = !PhoneDeck.address.isEmpty();
        String state = ready ? "Ready to receive" : PhoneDeck.status;
        // One word in the badge, so the screen's name beside it is not squeezed out on a
        // small phone. The card under it says the rest.
        status.set(ready ? "READY" : state.startsWith("Waiting") ? "NO WI-FI"
                : state.startsWith("Retrying") ? "RETRYING" : "STARTING", ready ? Ui.OK : Ui.WARN);
        SharedPreferences prefs = c.getSharedPreferences("home-deck", 0);
        long last = prefs.getLong("last-ride-at", 0);
        loadInbox();
        // The inbox is in front: a notice left about rides that came in has done its job.
        PhoneDeck.watched = true;
        if (prefs.getInt("unseen", 0) > 0) {
            prefs.edit().remove("unseen").apply();
            SyncNotice.clearReceived(c);
        }
        pairedJustNow();

        final List<PhoneDeck.Phone> phones = PhoneDeck.phones(c);
        boolean loaded = inboxRevision >= 0;
        boolean awake = unrestricted(c);
        String progress = PhoneDeckRequest.syncProgress();
        String headline;
        String detail = last > 0 && loaded ? "Last received " + when(c, last) + "." : "";
        boolean pairFirst = false;
        if (!ready) {
            headline = state;
            if (detail.isEmpty()) detail = "Rides come in once this phone is on your home Wi-Fi.";
        } else if (!progress.isEmpty()) {
            headline = progress;
        } else if (!loaded) {
            headline = "Listening for your riding phone";
        } else if (!inbox.isEmpty()) {
            headline = rides(inbox.size()) + " home";
        } else if (phones.isEmpty()) {
            pairFirst = true;
            headline = "Pair your riding phone";
            detail = "After that its rides arrive here by themselves, every time it comes home"
                    + " to this Wi-Fi.";
        } else {
            headline = "Listening for " + (phones.size() == 1 ? phones.get(0).name
                    : "your riding phones");
            detail = "Rides arrive here by themselves when " + (phones.size() == 1 ? "it comes"
                    : "they come") + " home to this Wi-Fi.";
        }
        StringBuilder key = new StringBuilder(headline).append('|').append(detail).append('|')
                .append(awake).append('|').append(inboxRevision);
        for (PhoneDeck.Phone p : phones) {
            key.append('|').append(p.id).append(p.name).append(p.seenAt);
        }
        String display = key.toString();
        if (!display.equals(receiverText)) {
            receiverText = display;
            content.removeAllViews();
            LinearLayout header = Ui.card(c);
            android.widget.ImageView logo = new android.widget.ImageView(c);
            logo.setImageResource(R.drawable.maxapacity_lockup);
            logo.setScaleType(android.widget.ImageView.ScaleType.FIT_START);
            logo.setContentDescription("MAXAPACITY");
            header.addView(logo, new LinearLayout.LayoutParams(dp(150), dp(42)));
            header.addView(Ui.label(c, "AUTO-SYNC"), Ui.top(c, Ui.matchWrap(), 12));
            TextView title = Ui.title(c, headline);
            title.setSingleLine(false);
            header.addView(title, Ui.top(c, Ui.matchWrap(), 8));
            if (!detail.isEmpty()) {
                header.addView(Ui.even(Ui.small(c, detail, Ui.TEXT_2)), Ui.top(c, Ui.matchWrap(), 4));
            }
            if (phones.isEmpty()) {
                // The one thing to do next is the one bright button. Once a phone is paired
                // the way to add another moves down beside it.
                View pair = Ui.button(c, "Pair a riding phone", Icons.LINK,
                        pairFirst ? Ui.PRIMARY : Ui.SECONDARY);
                pair.setOnClickListener(v -> pairingSheet());
                header.addView(pair, Ui.top(c, Ui.matchWrap(), 16));
            }
            content.addView(header, Ui.matchWrap());
            if (!awake) keepListeningCard();
            // With nothing received the header already says what will happen. An empty inbox
            // under it would only say the same again.
            if (!inbox.isEmpty()) inboxCards();
            if (!phones.isEmpty()) phoneRows(phones);
            if (!inbox.isEmpty()) content.addView(Support.card(c, host), Ui.top(c, Ui.matchWrap(), 16));
            View stop = Ui.button(c, "Stop receiving", Icons.UNLINK, Ui.SECONDARY);
            content.addView(stop, Ui.top(c, Ui.matchWrap(), 24));
            stop.setOnClickListener(v -> {
                PhoneDeck.enable(c, false);
                main.removeCallbacks(receiverRefresh);
                main.postDelayed(receiverRefresh, 300);
            });
        }
        main.removeCallbacks(receiverRefresh);
        main.postDelayed(receiverRefresh, 1000);
    }

    /**
     * Phones that save battery by putting background apps to sleep can put
     * the receiver to sleep with them. Shown only until the rider has let it
     * run freely.
     */
    private void keepListeningCard() {
        final Context c = getContext();
        LinearLayout card = Ui.card(c);
        LinearLayout head = Ui.row(c);
        head.addView(Ui.icon(c, Icons.TRIANGLE_ALERT, 16, Ui.WARN));
        head.addView(Ui.label(c, "KEEP IT LISTENING"), Ui.left(c, Ui.weighted(), 8));
        card.addView(head, Ui.matchWrap());
        card.addView(Ui.even(Ui.body(c, "To save battery, this phone may put the receiver to sleep,"
                + " and a ride would wait until it wakes. Let it run in the background without"
                + " that limit.", Ui.TEXT_2)), Ui.top(c, Ui.matchWrap(), 8));
        View allow = Ui.button(c, "Allow", Icons.SHIELD_CHECK, Ui.SECONDARY);
        allow.setOnClickListener(v -> host.launch(new Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + c.getPackageName()))));
        card.addView(allow, Ui.top(c, Ui.matchWrap(), 12));
        content.addView(card, Ui.top(c, Ui.matchWrap(), 12));
    }

    /** The riding phones this Deck lets in, each with what it has sent, and the way to add one. */
    private void phoneRows(List<PhoneDeck.Phone> phones) {
        Context c = getContext();
        final Map<String, Integer> sent = new HashMap<>();
        for (DeckInbox.Ride ride : inbox) sent.merge(ride.rider, 1, Integer::sum);
        content.addView(Ui.label(c, "RIDING PHONES  \u00B7  " + phones.size()),
                Ui.top(c, Ui.matchWrap(), 24));
        LinearLayout group = Ui.column(c);
        group.setBackground(Ui.panel(c, Ui.SURFACE, Ui.HAIRLINE, 16));
        group.setClipToOutline(true);
        for (final PhoneDeck.Phone p : phones) {
            final int count = sent.containsKey(p.id) ? sent.get(p.id) : 0;
            String detail = count == 0 ? "No rides from it yet" : rides(count)
                    + (p.seenAt > 0 ? "  \u00B7  last sync " + when(c, p.seenAt) : "");
            tapRow(group, Icons.SMARTPHONE, p.name, detail, () -> phoneSheet(p, count));
        }
        tapRow(group, Icons.PLUS, "Pair another phone", "Shows a code to enter on it",
                this::pairingSheet);
        content.addView(group, Ui.top(c, Ui.matchWrap(), 8));
    }

    /** A row in a group of them: what it is, a line under it, and a tap that goes somewhere. */
    private void tapRow(LinearLayout group, String icon, String name, String detail,
            final Runnable tap) {
        Context c = getContext();
        if (group.getChildCount() > 0) {
            LinearLayout.LayoutParams line = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
            line.leftMargin = dp(52);
            group.addView(Ui.divider(c), line);
        }
        LinearLayout row = Ui.row(c);
        row.setMinimumHeight(dp(64));
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        row.addView(Ui.icon(c, icon, 20, Ui.TEXT_2));
        LinearLayout text = Ui.column(c);
        TextView title = Ui.body(c, name, Ui.TEXT);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(title);
        TextView under = Ui.small(c, detail, Ui.TEXT_3);
        under.setSingleLine(true);
        under.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(under, Ui.top(c, Ui.matchWrap(), 2));
        row.addView(text, Ui.left(c, Ui.weighted(), 16));
        row.addView(Ui.icon(c, Icons.CHEVRON_RIGHT, 18, Ui.TEXT_3), Ui.left(c,
                new LinearLayout.LayoutParams(dp(18), dp(18)), 8));
        row.setBackground(Ui.ghost(c, 0));
        row.setContentDescription(name + ", " + detail);
        row.setOnClickListener(v -> tap.run());
        group.addView(row, Ui.matchWrap());
    }

    /** One riding phone: what it has sent, and the way to stop letting it in. */
    private void phoneSheet(final PhoneDeck.Phone p, int count) {
        final Context c = getContext();
        String facts = (p.pairedAt > 0 ? "Paired " + when(c, p.pairedAt) + ". " : "")
                + (count == 0 ? "No rides have come from it yet."
                : rides(count) + " received." + (p.seenAt > 0 ? " It last synced "
                + when(c, p.seenAt) + "." : ""));
        new Sheet(host.frame(), p.name, facts)
                .item(Icons.UNLINK, "Remove this phone", "It will need a new code to send rides"
                        + " here again. The rides it has sent stay.", true, () -> {
                    PhoneDeck.unpair(c, p.id);
                    redrawReceiver();
                    host.say(p.name + " can no longer send rides here", "UNDO", () -> {
                        PhoneDeck.repair(c, p.id);
                        redrawReceiver();
                    });
                })
                .action("Done", Ui.SECONDARY, true, null).show();
    }

    private void redrawReceiver() {
        receiverText = "";
        if (isOpen() && PhoneDeck.running) showReceiver();
    }

    private void pairingSheet() {
        Context c = getContext();
        String code = PhoneDeck.newCode();
        TextView digits = Ui.value(c, code.substring(0, 3) + " " + code.substring(3), 42);
        digits.setGravity(android.view.Gravity.CENTER);
        pairingsSeen = PhoneDeck.pairings();
        pairing = new Sheet(host.frame(), "Pair a riding phone", null)
                .view(digits)
                .view(Ui.body(c, "On the riding phone, open Deck and enter this code. Both phones"
                        + " have to be on this Wi-Fi. The code lasts five minutes.", Ui.TEXT_2))
                .action("Done", Ui.SECONDARY, true, null).show();
    }

    private void receiverDetails() {
        String last = getContext().getSharedPreferences("home-deck", 0).getString("last-file", "");
        String address = PhoneDeck.address;
        new Sheet(host.frame(), "Connection details", (address.isEmpty() ? PhoneDeck.status : address)
                + (last.isEmpty() ? "" : "\nLast file received: " + last))
                .action("Done", Ui.SECONDARY, true, null).show();
    }

    /** A Deck is in reach and only wants its code. */
    private void showPair() {
        status.set("FOUND", Ui.WARN);
        content.removeAllViews();
        content.addView(Ui.emptyState(getContext(), Icons.LINK, "Deck found",
                "On a phone Deck, tap Pair a riding phone. On a Mac Deck, tap Add a screen. Enter the code it"
                        + " shows.",
                "Enter code", Ui.PRIMARY, v -> host.editDeckConnection()));
        addHostButton();
    }

    /** Layout-matched placeholders rather than a spinner. */
    private void showLoading() {
        status.set("CONNECTING", Ui.WARN);
        content.removeAllViews();
        int[] heights = {132, 148, 120, 112};
        for (int i = 0; i < heights.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(heights[i]));
            if (i > 0) lp.topMargin = dp(12);
            content.addView(Ui.skeleton(getContext(), heights[i]), lp);
        }
    }

    private void showError(String text) {
        status.set("OFFLINE", Ui.DANGER);
        content.removeAllViews();
        content.addView(Ui.emptyState(getContext(), Icons.UNLINK, "Deck is out of reach", text,
                "Deck connection", Ui.SECONDARY, v -> host.editDeckConnection()));
        addHostButton();
    }

    void showState(JSONObject s) {
        showState(s, true);
    }

    /** @param steady no ride was on its way while the Deck was asked, so its counts can be compared */
    private void showState(JSONObject s, boolean steady) {
        // The Deck's own link to the Car Thing: "connected", "no Car Thing on USB", ...
        String link = s.optString("link", "unknown");
        boolean linked = "connected".equals(link);
        if (s.optBoolean("phoneDeck")) status.set("LINKED", Ui.OK);
        else status.set(linked ? "CAR THING LINKED" : "CAR THING OFF", linked ? Ui.OK : Ui.WARN);

        // Polled every two seconds: rebuild only when something actually changed,
        // so the screen does not flicker or lose its scroll position.
        Deck deck = Deck.get(getContext());
        // The sync card looks after itself: here when the home phone's count is news, and in
        // linkChanged when this phone's is. The rest follows what the Deck says.
        if (steady) {
            homeHolds = s.optBoolean("phoneDeck") && s.has("rides") ? s.optInt("rides") : -1;
            homeSent = deck.ridesHome();
        }
        String now = s.toString();
        if (now.equals(shownState)) {
            if (syncBox != null && syncBox.getParent() == content && !syncKey(deck).equals(shownSync)) {
                fillSync(deck);
            }
            return;
        }
        shownState = now;

        content.removeAllViews();
        if (s.optBoolean("phoneDeck")) {
            syncCard(deck);
            homeDeckCard(s);
            return;
        }
        addFullDeck();
        syncCard(deck);
        addChannel(s.optJSONObject("yt"));
        addPipeline(s.optJSONObject("board"));
        addClaude(s.optJSONArray("claude"));
        addAlerts(s.optJSONArray("alerts"));
        addMac(s);
        addApps(s.optJSONArray("apps"));
    }

    /**
     * The home phone at the other end, in its own words: what it is called
     * and how many of this phone's rides it holds.
     */
    private void homeDeckCard(JSONObject s) {
        Context c = getContext();
        LinearLayout card = Ui.card(c);
        LinearLayout head = Ui.row(c);
        head.addView(Ui.icon(c, Icons.SMARTPHONE, 16, Ui.TEXT_3));
        head.addView(Ui.label(c, "HOME DECK"), Ui.left(c, Ui.weighted(), 8));
        card.addView(head, Ui.matchWrap());
        String name = s.optString("name");
        TextView title = Ui.title(c, name.isEmpty() ? "Your home phone" : name);
        title.setSingleLine(false);
        card.addView(title, Ui.top(c, Ui.matchWrap(), 8));
        if (s.has("rides")) {
            int holds = s.optInt("rides");
            card.addView(Ui.small(c, holds == 0 ? "Holds no rides from this phone yet."
                    : "Holds " + rides(holds) + " from this phone.", Ui.TEXT_2),
                    Ui.top(c, Ui.matchWrap(), 4));
        }
        content.addView(card, Ui.top(c, Ui.matchWrap(), 12));
    }

    /** This screen is a glance. The whole Deck, with every control it has, is one tap away. */
    private void addFullDeck() {
        Context c = getContext();
        LinearLayout row = Ui.row(c);
        row.setBackground(Ui.pressable(c, Ui.SURFACE, Ui.HAIRLINE, 16));
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        row.addView(Ui.icon(c, Icons.MONITOR, 18, Ui.TEXT_2));
        LinearLayout text = Ui.column(c);
        text.addView(Ui.body(c, "Full Deck", Ui.TEXT));
        text.addView(Ui.even(Ui.small(c, "Everything the Car Thing shows, with all its"
                + " controls", Ui.TEXT_3)));
        row.addView(text, Ui.left(c, Ui.weighted(), 12));
        android.widget.ImageView go = Ui.icon(c, Icons.CHEVRON_RIGHT, 18, Ui.TEXT_3);
        ((LinearLayout.LayoutParams) go.getLayoutParams()).leftMargin = dp(8);
        row.addView(go);
        row.setOnClickListener(v -> host.showFullDeck());
        Ui.press(row);
        content.addView(row, Ui.matchWrap());
    }

    private void addChannel(JSONObject yt) {
        LinearLayout card = card(Icons.YOUTUBE, "CHANNEL");
        if (yt == null || !yt.optBoolean("ok")) {
            card.addView(note("Channel numbers are not available right now"));
            return;
        }
        Context c = getContext();
        TextView subs = Ui.value(c, "", 28);
        subs.setText(Ui.withUnit(yt.optString("subs"), "subscribers"));
        card.addView(subs);
        if (!yt.isNull("toGoal")) {
            card.addView(Ui.bar(c, yt.optInt("goalPct"), Ui.ACCENT), Ui.top(c, barParams(), 12));
            card.addView(Ui.small(c, String.format(Locale.US, "%,d to go to %,d",
                    yt.optInt("toGoal"), yt.optInt("goal")),
                    Ui.TEXT_3), Ui.top(c, Ui.matchWrap(), 8));
        }
        int day = yt.optInt("day");
        TextView views = Ui.small(c, (day >= 0 ? "+" : "") + String.format(Locale.US, "%,d", day)
                + " views in the last "
                + Math.round(yt.optDouble("daySpan", 24)) + " h", day > 0 ? Ui.OK : Ui.TEXT_2);
        card.addView(views, Ui.top(c, Ui.matchWrap(), 8));
    }

    private void addPipeline(JSONObject board) {
        LinearLayout card = card(Icons.LIST_CHECKS, "PIPELINE");
        if (board == null || board.has("error")) {
            card.addView(note("The board file could not be read on the Mac"));
            return;
        }
        Context c = getContext();
        JSONArray owed = board.optJSONArray("owed");
        JSONArray inflight = board.optJSONArray("inflight");
        JSONArray blocked = board.optJSONArray("blocked");
        int waiting = blocked == null ? 0 : blocked.length();
        LinearLayout row = Ui.row(c);
        row.addView(stat("VIDEOS", owed == null ? 0 : owed.length(), Ui.TEXT), Ui.weighted());
        row.addView(stat("IN FLIGHT", inflight == null ? 0 : inflight.length(), Ui.TEXT),
                Ui.weighted());
        // Amber only when something is actually waiting on the rider.
        row.addView(stat("WAITING ON YOU", waiting, waiting > 0 ? Ui.WARN : Ui.TEXT),
                Ui.weighted());
        card.addView(row, Ui.matchWrap());
        for (int i = 0; owed != null && i < Math.min(owed.length(), 4); i++) {
            JSONObject o = owed.optJSONObject(i);
            if (o == null) continue;
            card.addView(line(o.optString("title"), Ui.TEXT), Ui.top(c, Ui.matchWrap(), 16));
            card.addView(Ui.bar(c, o.optInt("pct"), Ui.ACCENT), Ui.top(c, barParams(), 8));
            card.addView(Ui.small(c, o.optString("status"), Ui.TEXT_3),
                    Ui.top(c, Ui.matchWrap(), 8));
        }
    }

    private void addClaude(JSONArray sessions) {
        LinearLayout card = card(Icons.BOT, "CLAUDE");
        if (sessions == null || sessions.length() == 0) {
            card.addView(note("No recent Claude sessions"));
            return;
        }
        Context c = getContext();
        for (int i = 0; i < Math.min(sessions.length(), 4); i++) {
            JSONObject s = sessions.optJSONObject(i);
            if (s == null) continue;
            card.addView(line(s.optString("title"), Ui.TEXT),
                    Ui.top(c, Ui.matchWrap(), i == 0 ? 0 : 16));
            int total = s.optInt("total");
            boolean working = s.optBoolean("working");
            if (total > 0) {
                card.addView(Ui.bar(c, 100 * s.optInt("done") / total,
                        working ? Ui.ACCENT : Ui.TEXT_3), Ui.top(c, barParams(), 8));
            }
            String text = working ? "Working" : "Idle " + s.optString("ago");
            if (total > 0) text += "  \u00B7  " + s.optInt("done") + "/" + total;
            String active = s.optString("active");
            if (!active.isEmpty() && !"null".equals(active)) text += "  \u00B7  " + active;
            TextView t = Ui.small(c, text, working ? Ui.OK : Ui.TEXT_3);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(t, Ui.top(c, Ui.matchWrap(), 8));
        }
    }

    private void addAlerts(JSONArray alerts) {
        if (alerts == null || alerts.length() == 0) return;
        LinearLayout card = card(Icons.BELL, "JUST HAPPENED");
        Context c = getContext();
        for (int i = 0; i < Math.min(alerts.length(), 4); i++) {
            JSONObject a = alerts.optJSONObject(i);
            if (a == null) continue;
            LinearLayout row = Ui.row(c);
            row.addView(line(a.optString("text"), Ui.TEXT), Ui.weighted());
            row.addView(Ui.small(c, a.optString("ago"), Ui.TEXT_3), Ui.left(c, Ui.wrap(), 12));
            card.addView(row, Ui.top(c, Ui.matchWrap(), i == 0 ? 0 : 8));
        }
    }

    private void addMac(JSONObject s) {
        LinearLayout card = card(Icons.LAPTOP, "MAC");
        Context c = getContext();
        JSONObject vol = s.optJSONObject("vol");
        boolean muted = vol != null && vol.optBoolean("muted");
        String level = vol == null || vol.isNull("v") ? "--" : String.valueOf(vol.optInt("v"));
        LinearLayout stats = Ui.row(c);
        LinearLayout v = Ui.column(c);
        v.addView(Ui.label(c, muted ? "VOLUME (MUTED)" : "VOLUME"));
        TextView vv = Ui.value(c, level, Ui.T_TITLE);
        if (muted) vv.setTextColor(Ui.TEXT_3);
        v.addView(vv, Ui.top(c, Ui.wrap(), 8));
        stats.addView(v, Ui.weighted());
        LinearLayout l = Ui.column(c);
        l.addView(Ui.label(c, "LOAD"));
        TextView lv = Ui.value(c, "", Ui.T_TITLE);
        lv.setText(Ui.withUnit(String.valueOf(s.optInt("load")), "%"));
        l.addView(lv, Ui.top(c, Ui.wrap(), 8));
        stats.addView(l, Ui.weighted());
        card.addView(stats, Ui.matchWrap());

        LinearLayout row = Ui.row(c);
        LinearLayout down = Ui.button(c, "DOWN", Icons.VOLUME_1, Ui.SECONDARY);
        down.setOnClickListener(x -> act(action("vol", "d", -6), null));
        row.addView(down, new LinearLayout.LayoutParams(0, dp(48), 1f));
        LinearLayout mute = Ui.button(c, muted ? "UNMUTE" : "MUTE", Icons.VOLUME_X, Ui.SECONDARY);
        mute.setOnClickListener(x -> act(action("mute", null, null), null));
        row.addView(mute, Ui.left(c, new LinearLayout.LayoutParams(0, dp(48), 1f), 8));
        LinearLayout up = Ui.button(c, "UP", Icons.VOLUME_2, Ui.SECONDARY);
        up.setOnClickListener(x -> act(action("vol", "d", 6), null));
        row.addView(up, Ui.left(c, new LinearLayout.LayoutParams(0, dp(48), 1f), 8));
        card.addView(row, Ui.top(c, Ui.matchWrap(), 16));
    }

    private void addApps(JSONArray apps) {
        if (apps == null || apps.length() == 0) return;
        LinearLayout card = card(Icons.ROCKET, "LAUNCH ON MAC");
        Context c = getContext();
        LinearLayout row = null;
        for (int i = 0; i < apps.length(); i++) {
            final JSONObject app = apps.optJSONObject(i);
            if (app == null) continue;
            if (i % 3 == 0) {
                row = Ui.row(c);
                card.addView(row, Ui.top(c, Ui.matchWrap(), i == 0 ? 0 : 8));
            }
            final String name = app.optString("label");
            LinearLayout tile = Ui.button(c, name.toUpperCase(Locale.US), null, Ui.SECONDARY);
            tile.setPadding(dp(8), 0, dp(8), 0);
            tile.setOnClickListener(v -> act(action("app", "key", app.optString("key")),
                    "Opening " + name + " on the Mac"));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
            if (i % 3 != 0) lp.leftMargin = dp(8);
            row.addView(tile, lp);
        }
        // Pad the last row so tiles keep the same width.
        for (int i = apps.length(); i % 3 != 0; i++) {
            row.addView(new View(c), Ui.left(c,
                    new LinearLayout.LayoutParams(0, dp(48), 1f), 8));
        }
    }

    // ---- View helpers ----------------------------------------------------

    private LinearLayout card(String icon, String name) {
        Context c = getContext();
        LinearLayout card = Ui.card(c);
        LinearLayout head = Ui.row(c);
        head.addView(Ui.icon(c, icon, 16, Ui.TEXT_3));
        head.addView(Ui.label(c, name), Ui.left(c, Ui.weighted(), 8));
        LinearLayout.LayoutParams hlp = Ui.matchWrap();
        hlp.bottomMargin = dp(16);
        card.addView(head, hlp);
        content.addView(card, Ui.top(c, Ui.matchWrap(), content.getChildCount() == 0 ? 0 : 12));
        return card;
    }

    private LinearLayout stat(String name, int count, int color) {
        Context c = getContext();
        LinearLayout col = Ui.column(c);
        col.addView(Ui.label(c, name));
        TextView v = Ui.value(c, String.valueOf(count), Ui.T_TITLE);
        v.setTextColor(color);
        col.addView(v, Ui.top(c, Ui.wrap(), 8));
        return col;
    }

    private TextView line(String text, int color) {
        TextView t = Ui.body(getContext(), text, color);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private TextView note(String text) {
        return Ui.small(getContext(), text, Ui.TEXT_3);
    }

    private LinearLayout.LayoutParams barParams() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
    }
}
