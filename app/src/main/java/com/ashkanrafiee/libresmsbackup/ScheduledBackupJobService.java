package com.ashkanrafiee.libresmsbackup;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Gives a scheduled backup a system-owned execution boundary after its alarm fires. */
public final class ScheduledBackupJobService extends JobService {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private Run active;
    private Future<?> running;

    // Providers can consume interrupts. Keep a separate stop flag and arbitrate
    // completion without ever holding a lock across provider I/O on the main thread.
    static final class Run {
        volatile boolean stopped;
        private boolean completed;

        synchronized boolean complete() {
            if (stopped || completed) return false;
            completed = true;
            return true;
        }

        synchronized boolean stop() {
            stopped = true;
            return !completed;
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        Run run = new Run();
        active = run;
        running = executor.submit(() -> {
            try {
                ScheduledBackupReceiver.runOnce(LocaleHelper.wrap(getApplicationContext()), run);
            } finally {
                main.post(() -> {
                    // onStopJob owns rescheduling if it won the race with completion.
                    if (active != run) return;
                    active = null;
                    running = null;
                    jobFinished(params, false);
                });
            }
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        return stopActive() && ScheduleManager.enabled(this);
    }

    private boolean stopActive() {
        if (active == null) return false;
        boolean retry = active.stop();
        active = null;
        running.cancel(true);
        running = null;
        return retry;
    }

    @Override public void onDestroy() {
        stopActive();
        executor.shutdownNow();
        super.onDestroy();
    }
}
