package com.maxapacity.ride;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/**
 * Sends rides home when the phone reaches Wi-Fi, even if the app is not
 * running: the system starts this once an unmetered network is up. A run
 * that could not finish, because the Deck is not on this network or the
 * transfer broke off, is tried again by the system: two minutes later, then
 * twice as far apart each time.
 *
 * Main thread only, which is where the system calls a job service.
 */
public final class DeckJob extends JobService {

    private static final int ID = 7;
    private static final long FIRST_RETRY_MS = 2 * 60 * 1000L;

    /** Counts runs, so the late end of one the system stopped is not taken for the current one. */
    private static int runs;
    /** The run under way, or 0. Tests set it back. */
    static int running;

    /**
     * Asks for a run the next time the phone is on Wi-Fi, and starts over any
     * wait that failed runs had built up.
     *
     * While a run is under way nothing is asked. Asking then would have the
     * system stop that run and start another at once, so a Deck that keeps
     * refusing would be asked again and again without a pause. How the run
     * ends already decides whether it comes back.
     */
    static void schedule(Context c) {
        if (running == 0) ask(c, false);
    }

    /** Asks for a run only if none is waiting: for a phone that starts up with rides still on it. */
    static void ensure(Context c) {
        if (running == 0) ask(c, true);
    }

    private static void ask(Context c, boolean unlessWaiting) {
        try {
            JobScheduler jobs = c.getSystemService(JobScheduler.class);
            if (jobs == null) return;
            if (unlessWaiting && jobs.getPendingJob(ID) != null) return;
            jobs.schedule(new JobInfo.Builder(ID, new ComponentName(c, DeckJob.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setBackoffCriteria(FIRST_RETRY_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .setPersisted(true)
                    .build());
        } catch (RuntimeException e) {
            // Not allowed on this phone: rides still go when the app is opened at home.
        }
    }

    @Override
    public boolean onStartJob(final JobParameters params) {
        final int mine = ++runs;
        running = mine;
        Deck.get(this).offload((ok, message) -> {
            // The system stopped this run and has had its answer.
            if (running != mine) return;
            running = 0;
            jobFinished(params, !ok);
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        // Cut short (the network went, or it took too long): whatever did not
        // arrive is still marked unsent, so come back for it.
        running = 0;
        return true;
    }
}
