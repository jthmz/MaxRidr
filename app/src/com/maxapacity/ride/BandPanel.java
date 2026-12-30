package com.maxapacity.ride;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/**
 * Xiaomi Smart Band 11 wrist cockpit: always-on free-ride map preview (212x520
 * pill mirror), live ANT BMS battery/power telemetry overlay, direct SPP v2
 * connection controls, 1-tap .rpk sideloading and live diagnostics.
 */
final class BandPanel extends Panel {

    private static final int TRON_CYAN = 0xFF1FE0FA;

    private final Host host;
    private final LinearLayout content;
    private final Runnable stateChanged = this::refresh;

    private PillMirrorView mirror;
    private TextView modeCaption;
    private TextView frameTelemetry;
    private TextView bmsSummary;
    private TextView zoomReadout;
    private LinearLayout headingBtn;
    private LinearLayout aodBtn;
    private LinearLayout syncBtn;
    private LinearLayout demoBtn;

    private FrameLayout ctaSlot;
    private Boolean ctaShownActive;

    private TextView deviceNameView;
    private TextView connStatusView;
    private TextView macValueView;
    private TextView keyValueView;
    private LinearLayout installBox;
    private TextView installStatusView;
    private FrameLayout installBarSlot;
    private int lastShownInstallPct = -1;
    private FrameLayout connectSlot;
    private Boolean connectShownActive;
    private TextView installRowDetail;

    private TextView logCountView;
    private TextView logBodyView;

    BandPanel(Context context, Host host) {
        super(context, "Band 11");
        this.host = host;
        content = addScrollContent();
        buildLayout(context);
    }

    @Override
    protected void onOpen() {
        BandLink.get(getContext()).addListener(stateChanged);
        Bike.get(getContext()).addListener(stateChanged);
        refresh();
    }

    @Override
    protected void onClose() {
        BandLink.get(getContext()).removeListener(stateChanged);
        Bike.get(getContext()).removeListener(stateChanged);
    }

    @Override
    void onHostResume() {
        refresh();
    }

    // ---- Layout ------------------------------------------------------------

    private void buildLayout(Context c) {
        // 1. Hero Always-On Wrist Cockpit Card
        LinearLayout hero = Ui.card(c);
        LinearLayout heroRow = Ui.row(c);
        heroRow.setGravity(Gravity.CENTER_VERTICAL);

        mirror = new PillMirrorView(c);
        heroRow.addView(mirror, new LinearLayout.LayoutParams(
                dp(98), ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout right = Ui.column(c);
        modeCaption = Ui.label(c, "ALWAYS-ON FREE RIDE");
        right.addView(modeCaption, Ui.matchWrap());

        TextView noRoute = Ui.small(c, "No route needed", Ui.TEXT_2);
        noRoute.setSingleLine(true);
        noRoute.setEllipsize(TextUtils.TruncateAt.END);
        right.addView(noRoute, Ui.top(c, Ui.matchWrap(), 2));

        frameTelemetry = Ui.label(c, "Standby");
        frameTelemetry.setTextColor(Ui.TEXT_2);
        right.addView(frameTelemetry, Ui.top(c, Ui.matchWrap(), 10));

        bmsSummary = Ui.label(c, "GPS only");
        bmsSummary.setTextColor(Ui.TEXT_3);
        right.addView(bmsSummary, Ui.top(c, Ui.matchWrap(), 4));

        // Zoom row: - | Z16 | +
        LinearLayout zoomRow = Ui.row(c);
        LinearLayout zoomOut = chip(c, "\u2212", false, v -> {
            BandLink link = BandLink.get(getContext());
            link.setZoom(link.zoom() - 1);
        });
        zoomRow.addView(zoomOut, new LinearLayout.LayoutParams(0, dp(38), 1f));

        zoomReadout = Ui.value(c, "Z16", 15);
        zoomReadout.setGravity(Gravity.CENTER);
        zoomRow.addView(zoomReadout, new LinearLayout.LayoutParams(0, dp(38), 1.2f));

        LinearLayout zoomIn = chip(c, "+", false, v -> {
            BandLink link = BandLink.get(getContext());
            link.setZoom(link.zoom() + 1);
        });
        zoomRow.addView(zoomIn, new LinearLayout.LayoutParams(0, dp(38), 1f));
        right.addView(zoomRow, Ui.top(c, Ui.matchWrap(), 14));

        // Toggles row 1: HDG UP / NORTH UP | AOD ON / OFF
        LinearLayout toggleRow1 = Ui.row(c);
        headingBtn = chip(c, "HDG UP", true, v -> BandLink.get(getContext()).toggleHeadingUp());
        toggleRow1.addView(headingBtn, new LinearLayout.LayoutParams(0, dp(38), 1f));
        aodBtn = chip(c, "AOD ON", true, v -> BandLink.get(getContext()).toggleAodLock());
        LinearLayout.LayoutParams aodLp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        aodLp.leftMargin = dp(6);
        toggleRow1.addView(aodBtn, aodLp);
        right.addView(toggleRow1, Ui.top(c, Ui.matchWrap(), 8));

        // Toggles row 2: SYNC MAP | DEMO RIDE
        LinearLayout toggleRow2 = Ui.row(c);
        syncBtn = chip(c, "SYNC MAP", false, v -> {
            BandLink.get(getContext()).forceRefreshMap();
            host.say("Refreshing Band map");
        });
        toggleRow2.addView(syncBtn, new LinearLayout.LayoutParams(0, dp(38), 1f));
        demoBtn = chip(c, "DEMO RIDE", false, v -> {
            BandLink link = BandLink.get(getContext());
            boolean on = !link.demoMode();
            link.setDemoMode(on);
            host.say(on ? "Demo ride on" : "Demo ride off");
        });
        LinearLayout.LayoutParams demoLp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        demoLp.leftMargin = dp(6);
        toggleRow2.addView(demoBtn, demoLp);
        right.addView(toggleRow2, Ui.top(c, Ui.matchWrap(), 6));

        heroRow.addView(right, Ui.left(c, Ui.weighted(), 12));
        hero.addView(heroRow, Ui.matchWrap());
        content.addView(hero, Ui.matchWrap());

        // 2. Giant Primary CTA Button
        ctaSlot = new FrameLayout(c);
        content.addView(ctaSlot, Ui.top(c, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)), 12));

        // 3. Band 11 Connection & .rpk Card
        section(content, "BAND 11 CONNECTION");
        LinearLayout connCard = Ui.card(c);

        LinearLayout devRow = Ui.row(c);
        devRow.addView(Ui.icon(c, Icons.WATCH, 20, Ui.TEXT_2));
        LinearLayout devText = Ui.column(c);
        deviceNameView = Ui.body(c, "Xiaomi Smart Band 11", Ui.TEXT);
        deviceNameView.setSingleLine(true);
        deviceNameView.setEllipsize(TextUtils.TruncateAt.END);
        devText.addView(deviceNameView);
        connStatusView = Ui.small(c, "Not linked", Ui.TEXT_3);
        connStatusView.setSingleLine(true);
        connStatusView.setEllipsize(TextUtils.TruncateAt.END);
        devText.addView(connStatusView, Ui.top(c, Ui.matchWrap(), 2));
        devRow.addView(devText, Ui.left(c, Ui.weighted(), 12));
        connCard.addView(devRow, Ui.matchWrap());

        LinearLayout credsRow = Ui.row(c);
        LinearLayout macCol = Ui.column(c);
        macCol.addView(Ui.label(c, "MAC"));
        macValueView = Ui.small(c, "Not set", Ui.TEXT_2);
        macValueView.setTypeface(Ui.mono);
        macValueView.setSingleLine(true);
        macValueView.setEllipsize(TextUtils.TruncateAt.END);
        macCol.addView(macValueView, Ui.top(c, Ui.matchWrap(), 4));
        credsRow.addView(macCol, Ui.weighted());

        LinearLayout keyCol = Ui.column(c);
        keyCol.addView(Ui.label(c, "ENCRYPT KEY"));
        keyValueView = Ui.small(c, "Missing key", Ui.WARN);
        keyValueView.setSingleLine(true);
        keyValueView.setEllipsize(TextUtils.TruncateAt.END);
        keyCol.addView(keyValueView, Ui.top(c, Ui.matchWrap(), 4));
        credsRow.addView(keyCol, Ui.left(c, Ui.weighted(), 12));
        connCard.addView(credsRow, Ui.top(c, Ui.matchWrap(), 14));

        // Live .rpk install progress (shown while installing or after result)
        installBox = Ui.column(c);
        installStatusView = Ui.small(c, "", Ui.TEXT_2);
        installStatusView.setSingleLine(true);
        installStatusView.setEllipsize(TextUtils.TruncateAt.END);
        installBox.addView(installStatusView, Ui.matchWrap());
        installBarSlot = new FrameLayout(c);
        installBox.addView(installBarSlot, Ui.top(c, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(6)), 6));
        installBox.setVisibility(GONE);
        connCard.addView(installBox, Ui.top(c, Ui.matchWrap(), 12));

        connectSlot = new FrameLayout(c);
        connCard.addView(connectSlot, Ui.top(c, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)), 14));

        addCardRule(connCard);
        addActionRow(connCard, Icons.BLUETOOTH_SEARCHING, "Auto-detect Band 11",
                "Find paired Xiaomi Band in Bluetooth settings", v -> host.withBluetooth(() -> {
                    XiaomiBandSpp.Credentials found = BandLink.get(getContext()).autoDetectBonded();
                    if (found != null) {
                        String name = nonEmpty(found.name, "Band 11");
                        String mac = nonEmpty(found.mac, "");
                        host.say("Found " + name + (mac.isEmpty() ? "" : " (" + mac + ")"));
                    } else {
                        host.say("No paired Xiaomi Band found. Pair it in Bluetooth settings first");
                    }
                }));

        addCardRule(connCard);
        addActionRow(connCard, Icons.KEY_ROUND, "Import Mi Fitness key",
                "Checks Downloads for XiaomiFit.main.log or lets you pick a file", v -> {
                    BandLink link = BandLink.get(getContext());
                    XiaomiBandSpp.Credentials found = link.tryImportFromDownloads();
                    if (found != null && found.encryptKeyHex != null
                            && !found.encryptKeyHex.isEmpty()) {
                        host.say("Imported Band 11 key from Downloads");
                    } else {
                        host.pickBandLog();
                    }
                });

        addCardRule(connCard);
        addActionRow(connCard, Icons.SLIDERS_HORIZONTAL, "Enter MAC & key",
                "Type or paste MAC address and 32-hex encryptKey", v -> editCredentialsSheet());

        addCardRule(connCard);
        installRowDetail = addActionRow(connCard, Icons.DOWNLOAD, "Install Band app (.rpk)",
                "Sideload MAXAPACITY map directly to Band 11", v -> {
                    BandLink link = BandLink.get(getContext());
                    if (link.hasBundledRpk()) {
                        host.withBluetooth(() -> {
                            link.installBundledRpk();
                            host.say("Installing bundled Band 11 app");
                        });
                    } else {
                        host.pickBandRpk();
                    }
                });

        addCardRule(connCard);
        addActionRow(connCard, Icons.CLOUD_UPLOAD, "Pick custom .rpk",
                "Choose any compiled Band 11 .rpk package", v -> host.pickBandRpk());

        addCardRule(connCard);
        addActionRow(connCard, Icons.ROCKET, "Launch on Band",
                "Open MAXAPACITY map right on Band 11", v -> host.withBluetooth(() -> {
                    BandLink.get(getContext()).launchOnBand();
                    host.say("Launching MAXAPACITY on Band 11");
                }));

        content.addView(connCard, Ui.matchWrap());

        // 4. Diagnostics Log Card
        section(content, "DIAGNOSTICS");
        LinearLayout logCard = Ui.card(c);
        LinearLayout logHead = Ui.row(c);
        logHead.addView(Ui.label(c, "LIVE SPP & FRAME LOG"), Ui.weighted());
        logCountView = Ui.label(c, "0 EVENTS");
        logHead.addView(logCountView, Ui.wrap());
        logCard.addView(logHead, Ui.matchWrap());

        logBodyView = Ui.small(c, "Waiting for Band 11 events\u2026", Ui.TEXT_2);
        logBodyView.setTypeface(Ui.mono);
        logBodyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, Ui.T_LABEL);
        logBodyView.setLineSpacing(0f, 1.25f);
        logBodyView.setBackground(Ui.panel(c, Ui.BG, Ui.HAIRLINE, 10));
        logBodyView.setPadding(dp(12), dp(10), dp(12), dp(10));
        logCard.addView(logBodyView, Ui.top(c, Ui.matchWrap(), 10));
        content.addView(logCard, Ui.matchWrap());
    }

    private LinearLayout chip(Context c, String text, boolean active, View.OnClickListener click) {
        LinearLayout b = Ui.row(c);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(6), 0, dp(6), 0);
        b.setMinimumHeight(dp(38));
        TextView t = Ui.label(c, text);
        t.setTypeface(Ui.monoBold);
        t.setLetterSpacing(0.05f);
        t.setGravity(Gravity.CENTER);
        b.addView(t);
        b.setClickable(true);
        b.setFocusable(true);
        b.setOnClickListener(click);
        Ui.press(b);
        styleChip(b, text, active);
        return b;
    }

    private void styleChip(LinearLayout chip, String text, boolean active) {
        Context c = getContext();
        TextView t = (TextView) chip.getChildAt(0);
        t.setText(text);
        if (active) {
            chip.setBackground(Ui.pressable(c, Ui.ACCENT_DIM, Ui.ACCENT, 10));
            t.setTextColor(Ui.ACCENT);
        } else {
            chip.setBackground(Ui.pressable(c, Ui.SURFACE_HI, Ui.HAIRLINE_HI, 10));
            t.setTextColor(Ui.TEXT_2);
        }
    }

    private void addCardRule(LinearLayout card) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(4);
        card.addView(Ui.divider(getContext()), lp);
    }

    private TextView addActionRow(LinearLayout card, String icon, String title, String detail,
            View.OnClickListener click) {
        Context c = getContext();
        LinearLayout row = Ui.row(c);
        row.setMinimumHeight(dp(52));
        row.setBackground(Ui.ghost(c, 10));
        row.setPadding(dp(4), dp(8), dp(4), dp(8));
        row.addView(Ui.icon(c, icon, 18, Ui.TEXT_2));
        LinearLayout text = Ui.column(c);
        TextView t = Ui.body(c, title, Ui.TEXT);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(t);
        TextView d = Ui.small(c, detail, Ui.TEXT_3);
        d.setSingleLine(true);
        d.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(d, Ui.top(c, Ui.matchWrap(), 2));
        row.addView(text, Ui.left(c, Ui.weighted(), 12));
        row.addView(Ui.icon(c, Icons.CHEVRON_RIGHT, 18, Ui.TEXT_3));
        row.setOnClickListener(click);
        Ui.press(row);
        card.addView(row, Ui.matchWrap());
        return d;
    }

    // ---- Refresh -----------------------------------------------------------

    private void refresh() {
        Context c = getContext();
        BandLink link = BandLink.get(c);
        Bike bike = Bike.get(c);
        AntBms.Data battery = bike.battery();
        Fardriver.Live controller = bike.controller();

        int st = link.state();
        switch (st) {
            case XiaomiBandSpp.STATE_CONNECTED:
                status.set("CONNECTED", Ui.OK);
                break;
            case XiaomiBandSpp.STATE_CONNECTING:
                status.set("CONNECTING", Ui.WARN);
                break;
            case XiaomiBandSpp.STATE_AUTH:
                status.set("AUTH", Ui.WARN);
                break;
            case XiaomiBandSpp.STATE_ERROR:
                status.set("ERROR", Ui.DANGER);
                break;
            default:
                status.set("NOT LINKED", Ui.TEXT_3);
                break;
        }

        // Hero cockpit telemetry
        boolean mapActive = link.mapActive();
        modeCaption.setText(mapActive ? "LIVE ALWAYS-ON MAP" : "ALWAYS-ON FREE RIDE");
        modeCaption.setTextColor(mapActive ? Ui.ACCENT : Ui.TEXT_3);

        int fid = link.lastFrameId();
        if (fid > 0) {
            float kb = link.lastFrameBytes() / 1024f;
            frameTelemetry.setText(String.format(Locale.US, "F#%d \u00B7 %.1f KB \u00B7 %d ch",
                    fid, kb, link.lastFrameChunks()));
            frameTelemetry.setTextColor(Ui.TEXT_2);
        } else {
            frameTelemetry.setText(mapActive ? "Rendering frame\u2026" : "Standby");
            frameTelemetry.setTextColor(Ui.TEXT_3);
        }

        boolean bikeLive = battery != null || controller != null;
        int soc = battery != null ? battery.soc : (controller != null ? controller.soc : -1);
        float kw = bikeLive ? bike.powerW() / 1000f : 0f;
        if (bikeLive && soc >= 0) {
            String sign = kw < -0.05f ? "R " : "";
            bmsSummary.setText(String.format(Locale.US, "BMS %d%% \u00B7 %s%.1f kW",
                    soc, sign, Math.abs(kw)));
            bmsSummary.setTextColor(soc <= 15 ? Ui.DANGER
                    : soc <= 30 ? Ui.WARN
                    : kw < -0.05f ? Ui.OK : TRON_CYAN);
        } else {
            bmsSummary.setText("GPS only");
            bmsSummary.setTextColor(Ui.TEXT_3);
        }

        zoomReadout.setText("Z" + link.zoom());
        styleChip(headingBtn, link.headingUp() ? "HDG UP" : "NORTH UP", link.headingUp());
        styleChip(aodBtn, link.aodLock() ? "AOD ON" : "AOD OFF", link.aodLock());
        styleChip(demoBtn, "DEMO RIDE", link.demoMode());

        // Pill mirror view
        mirror.update(link, bikeLive, soc, kw);

        // Giant CTA button
        if (ctaShownActive == null || ctaShownActive != mapActive) {
            ctaShownActive = mapActive;
            LinearLayout cta = mapActive
                    ? Ui.button(c, "STOP BAND MAP", Icons.SQUARE, Ui.DANGER_OUTLINE)
                    : Ui.button(c, "START ALWAYS-ON MAP", Icons.PLAY, Ui.PRIMARY);
            cta.setOnClickListener(v -> {
                BandLink bl = BandLink.get(getContext());
                if (bl.mapActive()) {
                    bl.setMapActive(false);
                    host.say("Band map stopped");
                } else {
                    host.withLocation(() -> {
                        BandLink.get(getContext()).setMapActive(true);
                        host.say("Always-on Band map active");
                    });
                }
            });
            ctaSlot.removeAllViews();
            ctaSlot.addView(cta, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        // Band 11 connection card
        String devName = nonEmpty(link.deviceName(), "Xiaomi Smart Band 11");
        String mac = nonEmpty(link.mac(), "");
        String key = nonEmpty(link.encryptKeyHex(), "");
        deviceNameView.setText(devName);
        connStatusView.setText(nonEmpty(link.statusText(), "Disconnected"));
        connStatusView.setTextColor(st == XiaomiBandSpp.STATE_CONNECTED ? Ui.OK
                : st == XiaomiBandSpp.STATE_ERROR ? Ui.DANGER
                : (st == XiaomiBandSpp.STATE_CONNECTING || st == XiaomiBandSpp.STATE_AUTH)
                ? Ui.WARN : Ui.TEXT_3);

        macValueView.setText(mac.isEmpty() ? "Not set" : mac);
        macValueView.setTextColor(mac.isEmpty() ? Ui.TEXT_3 : Ui.TEXT);

        boolean hasValidKey = key.length() == 32;
        keyValueView.setText(hasValidKey ? "32-hex key loaded" : "Missing key");
        keyValueView.setTextColor(hasValidKey ? Ui.OK : Ui.WARN);

        int pct = link.installProgress();
        String instStatus = nonEmpty(link.installStatus(), "");
        boolean showInstall = !instStatus.isEmpty() || (pct > 0 && pct < 100);
        installBox.setVisibility(showInstall ? VISIBLE : GONE);
        if (showInstall) {
            installStatusView.setText(instStatus.isEmpty() ? ("Installing " + pct + "%") : instStatus);
            if (pct != lastShownInstallPct) {
                lastShownInstallPct = pct;
                installBarSlot.removeAllViews();
                installBarSlot.addView(Ui.bar(c, pct, pct >= 100 ? Ui.OK : Ui.ACCENT),
                        new FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }
        }

        boolean linkBusyOrUp = st == XiaomiBandSpp.STATE_CONNECTED
                || st == XiaomiBandSpp.STATE_CONNECTING
                || st == XiaomiBandSpp.STATE_AUTH;
        if (connectShownActive == null || connectShownActive != linkBusyOrUp) {
            connectShownActive = linkBusyOrUp;
            LinearLayout btn = linkBusyOrUp
                    ? Ui.button(c, "DISCONNECT", Icons.BLUETOOTH_OFF, Ui.DANGER_OUTLINE)
                    : Ui.button(c, "CONNECT BAND 11", Icons.BLUETOOTH, Ui.SECONDARY);
            btn.setOnClickListener(v -> {
                BandLink bl = BandLink.get(getContext());
                int cur = bl.state();
                if (cur == XiaomiBandSpp.STATE_CONNECTED
                        || cur == XiaomiBandSpp.STATE_CONNECTING
                        || cur == XiaomiBandSpp.STATE_AUTH) {
                    bl.disconnect();
                } else {
                    host.withBluetooth(bl::connect);
                }
            });
            connectSlot.removeAllViews();
            connectSlot.addView(btn, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        installRowDetail.setText(link.hasBundledRpk()
                ? "1-tap sideload bundled maxapacity-band11.rpk"
                : "Choose a Band 11 .rpk file to sideload");

        // Diagnostics log (last 10 lines)
        List<String> allLogs = link.logs();
        int count = allLogs == null ? 0 : allLogs.size();
        logCountView.setText(count == 1 ? "1 EVENT" : count + " EVENTS");
        if (count == 0) {
            logBodyView.setText("Waiting for Band 11 events\u2026");
            logBodyView.setTextColor(Ui.TEXT_3);
        } else {
            int start = Math.max(0, count - 10);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < count; i++) {
                if (i > start) sb.append('\n');
                sb.append(allLogs.get(i));
            }
            logBodyView.setText(sb.toString());
            logBodyView.setTextColor(Ui.TEXT_2);
        }
    }

    // ---- Credentials Sheet -------------------------------------------------

    private void editCredentialsSheet() {
        Context c = getContext();
        BandLink link = BandLink.get(c);

        final EditText macInput = Ui.input(c, "MAC (AA:BB:CC:DD:EE:FF)", false);
        macInput.setTypeface(Ui.mono);
        macInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        macInput.setText(nonEmpty(link.mac(), ""));

        final EditText keyInput = Ui.input(c, "32-hex encryptKey", false);
        keyInput.setTypeface(Ui.mono);
        keyInput.setText(nonEmpty(link.encryptKeyHex(), ""));

        LinearLayout form = Ui.column(c);
        form.addView(macInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        form.addView(keyInput, Ui.top(c, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)), 10));

        new Sheet(host.frame(), "Band 11 MAC & key",
                "Enter your Xiaomi Smart Band 11 Bluetooth MAC address and the 32-character hex"
                        + " encryptKey from Mi Fitness.")
                .view(form)
                .action("Cancel", Ui.SECONDARY, true, null)
                .action("Save", Ui.PRIMARY, false, () -> {
                    String mac = macInput.getText().toString().trim().toUpperCase(Locale.US);
                    String key = keyInput.getText().toString().trim().toLowerCase(Locale.US);
                    if (!key.isEmpty() && !key.matches("[0-9a-f]{32}")) {
                        host.say("encryptKey must be exactly 32 hex characters");
                        return;
                    }
                    Sheet.dismissCurrent();
                    String name = nonEmpty(link.deviceName(), "Xiaomi Smart Band 11");
                    link.saveCredentials(mac, key, name);
                    host.say("Band 11 credentials saved");
                })
                .show();
    }

    private static String nonEmpty(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    // ---- Band 11 Pill Mirror View (212:520 pure Canvas) --------------------

    private static final class PillMirrorView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bezelRect = new RectF();
        private final RectF screenRect = new RectF();
        private final Rect srcRect = new Rect();
        private final Path clipPath = new Path();
        private final Path chevron = new Path();

        private Bitmap preview;
        private BandProtocol.Anchor anchor;
        private double lat;
        private double lon;
        private float heading;
        private float speedMps;
        private int zoom = 16;
        private boolean headingUp = true;
        private boolean mapActive;
        private boolean connected;
        private boolean bikeLive;
        private int bikeSoc = -1;
        private float bikeKw;

        PillMirrorView(Context c) {
            super(c);
            stroke.setStyle(Paint.Style.STROKE);
            textPaint.setTextAlign(Paint.Align.CENTER);
        }

        void update(BandLink link, boolean bikeLive, int bikeSoc, float bikeKw) {
            this.preview = link.previewBitmap();
            this.anchor = link.lastAnchor();
            this.lat = link.currentLat();
            this.lon = link.currentLon();
            this.heading = link.currentHeading();
            this.speedMps = link.currentSpeedMps();
            this.zoom = link.zoom();
            this.headingUp = link.headingUp();
            this.mapActive = link.mapActive();
            this.connected = link.isConnected();
            this.bikeLive = bikeLive;
            this.bikeSoc = bikeSoc;
            this.bikeKw = bikeKw;
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int desiredW = Ui.dp(getContext(), 98);
            int w = resolveSize(desiredW, widthMeasureSpec);
            if (w <= 0) w = desiredW;
            int desiredH = Math.max(1, Math.round(w * (float) BandProtocol.BAND_H / BandProtocol.BAND_W));
            int h = resolveSize(desiredH, heightMeasureSpec);
            setMeasuredDimension(Math.max(1, w), Math.max(1, h));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 4 || h <= 4) return;

            // Fit 212:520 pill cleanly inside current bounds.
            float aspect = (float) BandProtocol.BAND_W / BandProtocol.BAND_H;
            float availW = w - 2f;
            float availH = h - 2f;
            float pillW = Math.min(availW, availH * aspect);
            float pillH = pillW / aspect;
            if (pillW <= 4f || pillH <= 4f) return;

            float left = (w - pillW) * 0.5f;
            float top = (h - pillH) * 0.5f;
            bezelRect.set(left, top, left + pillW, top + pillH);
            float outerR = pillW * 0.48f;

            // Graphite Band 11 hardware capsule
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(0xFF1A1A20);
            canvas.drawRoundRect(bezelRect, outerR, outerR, fill);

            float bezelPad = Math.max(1.5f, pillW * 0.055f);
            screenRect.set(
                    bezelRect.left + bezelPad,
                    bezelRect.top + bezelPad,
                    bezelRect.right - bezelPad,
                    bezelRect.bottom - bezelPad);
            if (screenRect.width() <= 2f || screenRect.height() <= 2f) return;
            float innerR = screenRect.width() * 0.47f;

            // Clip to pill AMOLED screen
            clipPath.reset();
            clipPath.addRoundRect(screenRect, innerR, innerR, Path.Direction.CW);
            canvas.save();
            canvas.clipPath(clipPath);

            // Background: live map bitmap or sleek dark Tron tactical grid
            fill.setColor(0xFF0A0B0F);
            canvas.drawRect(screenRect, fill);
            if (preview != null && !preview.isRecycled()
                    && preview.getWidth() > 0 && preview.getHeight() > 0) {
                srcRect.set(0, 0, preview.getWidth(), preview.getHeight());
                canvas.drawBitmap(preview, srcRect, screenRect, bmpPaint);
            } else {
                drawIdleGrid(canvas, screenRect);
            }

            // Projected Voltage Yellow rider chevron
            drawRiderChevron(canvas, screenRect);

            // Top HUD scrim + speed + ANT BMS SOC/kW overlay
            drawTopHud(canvas, screenRect);

            // Bottom subtle pill status footer
            drawBottomHud(canvas, screenRect);

            canvas.restore();

            // Crisp outer rim stroke
            stroke.setStrokeWidth(Math.max(1f, pillW * 0.016f));
            stroke.setColor(Ui.HAIRLINE_HI);
            canvas.drawRoundRect(bezelRect, outerR, outerR, stroke);
        }

        private void drawIdleGrid(Canvas canvas, RectF r) {
            stroke.setStrokeWidth(Math.max(1f, r.width() * 0.008f));
            stroke.setColor(0x221FE0FA);
            float step = Math.max(6f, r.width() / 6f);
            for (float x = r.left + step; x < r.right; x += step) {
                canvas.drawLine(x, r.top, x, r.bottom, stroke);
            }
            for (float y = r.top + step; y < r.bottom; y += step) {
                canvas.drawLine(r.left, y, r.right, y, stroke);
            }
            float cx = r.centerX();
            float cy = r.top + r.height() * (340f / BandProtocol.BAND_H);
            stroke.setColor(0x331FE0FA);
            canvas.drawCircle(cx, cy, r.width() * 0.24f, stroke);
            canvas.drawCircle(cx, cy, r.width() * 0.42f, stroke);
        }

        private void drawRiderChevron(Canvas canvas, RectF r) {
            float rxNorm = 106f / BandProtocol.BAND_W;
            float ryNorm = (headingUp ? 340f : 260f) / BandProtocol.BAND_H;
            float arrowDeg = headingUp ? 0f : heading;

            if (anchor != null && (lat != 0.0 || lon != 0.0)) {
                BandProtocol.Projection p = BandProtocol.project(anchor, lat, lon, heading);
                rxNorm = Math.max(0.08f, Math.min(0.92f, p.px / BandProtocol.BAND_W));
                ryNorm = Math.max(0.18f, Math.min(0.88f, p.py / BandProtocol.BAND_H));
                arrowDeg = p.arrowDeg;
            }

            float cx = r.left + r.width() * rxNorm;
            float cy = r.top + r.height() * ryNorm;
            float sz = Math.max(4f, r.width() * 0.11f);

            canvas.save();
            canvas.translate(cx, cy);
            canvas.rotate(arrowDeg);

            // Soft dark contrast halo
            fill.setColor(0xAA0B0B0D);
            canvas.drawCircle(0f, 0f, sz * 1.15f, fill);

            // Voltage Yellow rider chevron
            chevron.reset();
            chevron.moveTo(0f, -sz);
            chevron.lineTo(sz * 0.78f, sz * 0.85f);
            chevron.lineTo(0f, sz * 0.42f);
            chevron.lineTo(-sz * 0.78f, sz * 0.85f);
            chevron.close();

            fill.setColor(Ui.ACCENT);
            canvas.drawPath(chevron, fill);
            canvas.restore();
        }

        private void drawTopHud(Canvas canvas, RectF r) {
            // Layered translucent top scrim (no shader allocation, safe at any height)
            float hudH = r.height() * 0.29f;
            fill.setColor(0xCC0A0B0F);
            canvas.drawRect(r.left, r.top, r.right, r.top + hudH * 0.75f, fill);
            fill.setColor(0x770A0B0F);
            canvas.drawRect(r.left, r.top + hudH * 0.75f, r.right, r.top + hudH, fill);

            Context c = getContext();
            float cx = r.centerX();

            // Speed number in Voltage Yellow
            String spd = Units.speed(c, speedMps);
            textPaint.setTypeface(Ui.monoBold);
            textPaint.setColor(Ui.ACCENT);
            textPaint.setTextSize(Math.max(8f, r.width() * 0.27f));
            float spdY = r.top + r.height() * 0.145f;
            canvas.drawText(spd, cx, spdY, textPaint);

            // Speed unit label
            textPaint.setTypeface(Ui.mono);
            textPaint.setColor(Ui.TEXT_2);
            textPaint.setTextSize(Math.max(5f, r.width() * 0.095f));
            float unitY = spdY + Math.max(7f, r.width() * 0.115f);
            canvas.drawText(Units.speedLabel(c), cx, unitY, textPaint);

            // Live ANT BMS SOC% + kW in Tron Cyan (or FREE RIDE when no bike linked)
            String bmsText;
            int bmsColor;
            if (bikeLive && bikeSoc >= 0) {
                String sign = bikeKw < -0.05f ? "R" : "";
                bmsText = String.format(Locale.US, "%d%%\u00B7%s%.1fkW",
                        bikeSoc, sign, Math.abs(bikeKw));
                bmsColor = bikeSoc <= 15 ? Ui.DANGER
                        : bikeSoc <= 30 ? Ui.WARN
                        : bikeKw < -0.05f ? Ui.OK : TRON_CYAN;
            } else {
                bmsText = "FREE RIDE";
                bmsColor = Ui.TEXT_2;
            }
            textPaint.setTypeface(Ui.monoBold);
            textPaint.setColor(bmsColor);
            textPaint.setTextSize(Math.max(5f, r.width() * 0.10f));
            float bmsY = unitY + Math.max(8f, r.width() * 0.135f);
            canvas.drawText(bmsText, cx, bmsY, textPaint);
        }

        private void drawBottomHud(Canvas canvas, RectF r) {
            float barTop = r.bottom - r.height() * 0.12f;
            fill.setColor(0xB80A0B0F);
            canvas.drawRect(r.left, barTop, r.right, r.bottom, fill);

            float cx = r.centerX();
            float textY = r.bottom - r.height() * 0.048f;
            textPaint.setTypeface(Ui.mono);
            textPaint.setColor(connected ? Ui.OK : mapActive ? Ui.ACCENT : Ui.TEXT_3);
            textPaint.setTextSize(Math.max(5f, r.width() * 0.095f));
            String footer = "Z" + zoom + " \u00B7 " + (headingUp ? "HDG" : "NTH");
            canvas.drawText(footer, cx, textY, textPaint);
        }
    }
}
