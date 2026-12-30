package com.maxapacity.ride;

import android.content.ComponentName;
import android.content.Intent;
import android.view.ViewGroup;

import org.json.JSONObject;

/** What the screens ask of the activity that hosts them. */
interface Host {

    /** The layer sheets and message bars are added to. */
    ViewGroup frame();

    void say(String message);

    /** A message with one action, for changes that can be undone. */
    void say(String message, String action, Runnable run);

    void launch(Intent intent);

    /** Pin an app to the dashboard's ride-app row. */
    void pin(ComponentName app);

    /** Start speech recognition; the result goes to Copilot. */
    void listen();

    void editGeminiKey();

    /** The Deck link: pair with the code, or see why it is out of reach. */
    void editDeckConnection();

    /**
     * Asks the phone to let the app leave notices, if it has not been asked.
     * Rides that go home or come in with the app off screen are told that way.
     */
    void allowNotices();

    /** The whole Deck, as the Car Thing shows it, over whatever screen is open. */
    void showFullDeck();

    /**
     * Sign in to Strava. Nothing is typed when the build carries its own
     * Strava application.
     *
     * @param thenSend a ride file to upload as soon as the rider is signed
     *                 in, or null
     */
    void connectStrava(String thenSend);

    /** Ask the phone to let rides be written to Health Connect. */
    void connectHealth();

    /** Walk the rider round the dashboard, one part at a time. */
    void showTour();

    /** Every note on what updates have brought. */
    void showWhatsNew();

    /** Show the note left by the last crash, with a way to share it. */
    void showLastCrash();

    /** Choose who is texted after a crash, or turn the alert off. */
    void editCrashAlert();

    void setChopEnabled(boolean enabled);

    /** A setting changed that the dashboard shows (units, effects). */
    void settingsChanged();

    void showRide(JSONObject ride);

    void showReceivedRide(DeckInbox.Ride ride);

    /** Starts recording a ride, asking to use location first if that has not been allowed. */
    void beginRide();

    /** A ride was deleted, restored or changed status. */
    void ridesChanged();

    void showBike();

    /** Runs {@code then} once Bluetooth permission is held; explains if refused. */
    void withBluetooth(Runnable then);

    /** Runs {@code then} once location permission is held; explains if refused. */
    void withLocation(Runnable then);

    /** Pick a Mi Fitness log or archive containing the Band 11 encryptKey. */
    void pickBandLog();

    /** Pick a custom Band 11 QuickApp (.rpk) file to sideload. */
    void pickBandRpk();
}
