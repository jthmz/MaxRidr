package com.maxapacity.ride;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

/**
 * The quiet notices auto-sync leaves when nobody is looking at the app: on
 * the riding phone, that rides reached home; on the home phone, that rides
 * came in. Neither makes a sound, and a tap opens the Deck screen, which
 * says the rest. Each is taken down once the app has said the same on its
 * own screen.
 */
final class SyncNotice {

    private SyncNotice() {
    }

    static final String CHANNEL = "sync";
    /** Rides this phone sent home. */
    static final int SENT = 8792;
    /** Rides this phone took in as the home Deck. */
    static final int RECEIVED = 8793;

    /**
     * Says that rides went home from this phone.
     *
     * @param rides how many have gone since the app was last in front
     * @param waiting how many are still only on this phone
     * @return false when this phone shows no notices from the app
     */
    static boolean ridesHome(Context c, int rides, int waiting) {
        return post(c, SENT, rides == 1 ? "1 ride is home" : rides + " rides are home",
                waiting == 0 ? "Every ride on this phone is on your Deck"
                        : waiting == 1 ? "1 more is still waiting to go"
                        : waiting + " more are still waiting to go");
    }

    /**
     * Says that rides came in to this phone, the home Deck.
     *
     * @param rides how many have come in since the inbox was last looked at
     * @param from the riding phone or bike the newest came from
     */
    static boolean ridesReceived(Context c, int rides, String from) {
        return post(c, RECEIVED, rides == 1 ? "1 new ride" : rides + " new rides",
                rides == 1 ? "From " + from + ". It is in the ride inbox"
                        : "The newest is from " + from + ". They are in the ride inbox");
    }

    static void clear(Context c) {
        cancel(c, SENT);
    }

    static void clearReceived(Context c) {
        cancel(c, RECEIVED);
    }

    private static boolean post(Context c, int id, String title, String text) {
        try {
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            if (nm == null || !nm.areNotificationsEnabled()) return false;
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Ride sync",
                    NotificationManager.IMPORTANCE_LOW));
            PendingIntent open = PendingIntent.getActivity(c, id,
                    new Intent(c, RideActivity.class).putExtra("open", "deck")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            nm.notify(id, new Notification.Builder(c, CHANNEL)
                    .setSmallIcon(R.drawable.ic_bolt)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .build());
            return true;
        } catch (RuntimeException e) {
            // This phone will not take it. The app's own screens still say it.
            return false;
        }
    }

    private static void cancel(Context c, int id) {
        try {
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(id);
        } catch (RuntimeException e) {
            // Nothing was showing.
        }
    }
}
