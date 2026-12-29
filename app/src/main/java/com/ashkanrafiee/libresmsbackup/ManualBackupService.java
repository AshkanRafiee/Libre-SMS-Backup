package com.ashkanrafiee.libresmsbackup;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.provider.Telephony;

import com.ashkanrafiee.libresmsbackup.archive.ArchiveFormat;

import java.text.NumberFormat;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ManualBackupService extends Service {
    private static final String IN_PROGRESS = "manual_in_progress";
    private static final String CHECKPOINT = "manual_checkpoint";
    private static final int PROGRESS = 404, RESULT = 405, REMINDER = 406;
    static final String SWITCH_BACK = "sms_switch_back";
    private static final long LIMIT = TimeUnit.HOURS.toMillis(6);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static final class State {
        private final Run owner;
        final boolean running, cancellable, success;
        final String message;
        final int title, completed, total;

        private State(Run owner, boolean cancellable, boolean success, String message,
                      int title, int completed, int total) {
            this.owner = owner;
            this.running = owner != null;
            this.cancellable = cancellable;
            this.success = success;
            this.message = message;
            this.title = title;
            this.completed = completed;
            this.total = total;
        }
    }

    static volatile State state;
    static final CopyOnWriteArraySet<Runnable> listeners = new CopyOnWriteArraySet<>();
    private Run run;
    private PowerManager.WakeLock wakeLock;
    private final Runnable timeout = () -> stopRun(R.string.manual_backup_timeout);

    // Main thread owns lifecycle and UI state. Only the worker can claim publication.
    private static final class Run {
        final String id = UUID.randomUUID().toString();
        final AtomicBoolean cancellable = new AtomicBoolean(true);
        final Uri folder;
        final boolean encrypted, sms, calls, restricted;
        final int attachmentMask;
        final String cancelling;
        volatile int stopped;
        State saved;
        volatile String progress = "";
        ManualBackupService service;

        Run(Context context) {
            folder = ScheduleManager.folder(context);
            encrypted = BackupOptions.encrypted(context);
            sms = BackupOptions.includeSms(context);
            calls = BackupOptions.includeCalls(context);
            restricted = BackupOptions.includeRestrictedMessages(context);
            attachmentMask = BackupOptions.attachmentMask(context);
            cancelling = context.getString(R.string.backup_cancelling);
        }
    }

    static boolean isRunning() {
        return state != null && state.running;
    }

    static void start(Context context) throws Exception {
        if (isRunning()) return;
        Run next = new Run(context);
        Intent intent = new Intent(context, ManualBackupService.class).setAction(next.id);
        if (context.startForegroundService(intent) == null) throw new IllegalStateException();
        if (next.restricted && needsSwitchBack(context)) {
            context.getSharedPreferences(MainActivity.RESTORE_SMS_ROLE_PREFS, MODE_PRIVATE).edit()
                    .putString("switch_back_reason", "restricted").apply();
        }
        ScheduleManager.prefs(context).edit().putLong("manual_last_attempt", System.currentTimeMillis())
                .putBoolean(IN_PROGRESS, true).remove(CHECKPOINT).remove("manual_last_error").apply();
        update(new State(next, true, false, context.getString(R.string.status_backing_up), 0, 0, 0));
    }

    static void recover(Context context) {
        if ((state != null && state.running) || !ScheduleManager.prefs(context).getBoolean(IN_PROGRESS, false)) return;
        String message = context.getString(R.string.manual_backup_interrupted);
        message += ScheduleManager.prefs(context).getString(CHECKPOINT, "");
        ScheduleManager.prefs(context).edit().remove(IN_PROGRESS).remove(CHECKPOINT).putString("manual_last_error", message).apply();
        update(failure(message));
        updateReminder(context, true);
    }

    static void cancel() {
        Run active = state == null ? null : state.owner;
        if (active == null || !active.cancellable.compareAndSet(true, false)) return;
        active.stopped = R.string.backup_cancelled;
        update(new State(active, false, false, active.cancelling, 0, state.completed, state.total));
        if (active.service != null) active.service.notifyProgress(state);
    }

    private static void update(State value) {
        state = value;
        MAIN.post(() -> {
            if (state == value) for (Runnable callback : listeners) callback.run();
        });
    }

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(LocaleHelper.wrap(base));
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        Run active = state == null ? null : state.owner;
        if (active == null) {
            stopSelf(startId);
        } else if (("cancel:" + active.id).equals(action)) {
            cancel();
        } else if (active.id.equals(action) && run == null) {
            run = active;
            run.service = this;
            try {
                NotificationManager manager = getSystemService(NotificationManager.class);
                manager.createNotificationChannel(new NotificationChannel(NotificationSettings.PROGRESS,
                        getString(R.string.status_manual_backup), NotificationManager.IMPORTANCE_LOW));
                Notification progress = notification(state, NotificationSettings.PROGRESS, false);
                if (Build.VERSION.SDK_INT >= 29)
                    startForeground(PROGRESS, progress, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                else startForeground(PROGRESS, progress);
                wakeLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        getPackageName() + ":ManualBackup");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(LIMIT);
                MAIN.postDelayed(timeout, LIMIT);
                Run current = run;
                new Thread(() -> export(current), "ManualBackup").start();
            } catch (RuntimeException error) {
                finish(run, failure(getString(R.string.error_generic)));
            }
        }
        return START_NOT_STICKY;
    }

    private void export(Run current) {
        Uri partial = null;
        char[] secret = null;
        State result;
        int fallback = R.string.error_no_destination;
        Progress progress = new Progress(current);
        try {
            progress.checkCancelled();
            int scope = current.sms || current.restricted ? current.attachmentMask : ScheduleManager.CALLS_ONLY;
            partial = ScheduleManager.newBackupFile(this, current.folder, current.encrypted, scope);
            progress.checkCancelled();
            if (current.encrypted) {
                fallback = R.string.encryption_password_missing;
                secret = EncryptionPassword.load(this);
                if (secret == null) throw new IllegalStateException();
            }
            fallback = R.string.error_generic;
            ArchiveFormat.BackupSummary summary;
            try {
                summary = ArchiveFormat.create(this, partial, secret, current.encrypted,
                        current.sms, current.calls, current.restricted, progress, current.attachmentMask);
            } finally {
                if (secret != null) Arrays.fill(secret, '\0');
            }
            if (!current.cancellable.compareAndSet(true, false)) throw new CancellationException();
            // Capture final bytes even if the last write was inside the UI throttle window.
            progress.report(true);
            State saved = new State(null, false, true, BackupSummaryFormatter.format(this, summary),
                    BackupSummaryFormatter.title(summary, R.string.notice_backup_complete_title), 0, 0);
            Uri published = ScheduleManager.publishBackupFile(this, partial, () -> current.stopped != 0, scope);
            partial = published;
            // A provider can return from rename after Android has stopped the service.
            synchronized (current) {
                progress.checkCancelled();
                partial = null;
                current.saved = saved;
                ScheduleManager.prefs(this).edit().putLong("manual_last_success", System.currentTimeMillis())
                        .putInt("manual_last_omitted_attachments", summary.omittedAttachments)
                        .putInt("manual_last_excluded_attachments", summary.excludedAttachments)
                        .putInt("manual_last_skipped_mms", summary.skippedMms)
                        .putBoolean("manual_last_check_access", summary.checkAccess)
                        .remove(IN_PROGRESS).remove(CHECKPOINT).remove("manual_last_error").apply();
            }
            result = saved;
            if (!summary.checkAccess && summary.omittedAttachments == 0) {
                try { ScheduleManager.prune(this, current.folder, published, () -> current.stopped != 0, scope); }
                catch (Exception ignored) { }
            }
        } catch (Exception error) {
            current.progress = progress.snapshot();
            String detail = BackupFailure.message(this, error);
            if (error instanceof SmsAccess.RestrictedException) fallback = R.string.error_sms_restricted;
            if (error instanceof CancellationException) fallback = R.string.backup_cancelled;
            result = failure(detail == null ? getString(fallback) : detail);
        } finally {
            ScheduledBackupReceiver.deleteDestination(this, partial);
        }
        State outcome = result;
        MAIN.post(() -> finish(current, outcome));
    }

    private static State failure(String message) {
        return new State(null, false, false, message, 0, 0, 0);
    }

    @Override public void onTimeout(int startId, int fgsType) { timeout.run(); }

    @Override public void onDestroy() {
        stopRun(R.string.manual_backup_interrupted);
        super.onDestroy();
    }

    private void stopRun(int reason) {
        if (run == null) return;
        synchronized (run) {
            run.stopped = reason;
            run.cancellable.set(false);
        }
        finish(run, run.saved == null ? failure(getString(reason)) : run.saved);
    }

    private void finish(Run current, State result) {
        if (run != current) return;
        MAIN.removeCallbacks(timeout);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (current.restricted && needsSwitchBack(this) && result.title == R.string.notice_backup_complete_title) {
            getSharedPreferences(MainActivity.RESTORE_SMS_ROLE_PREFS, MODE_PRIVATE).edit()
                    .putString("switch_back_reason", "backup").apply();
        }
        if (!result.success) {
            if (current.stopped != 0) result = failure(getString(current.stopped));
            if (current.stopped != R.string.backup_cancelled) result = failure(result.message + current.progress);
            ScheduleManager.prefs(this).edit().remove(IN_PROGRESS).remove(CHECKPOINT)
                    .putString("manual_last_error", result.message).apply();
        }
        current.service = null;
        run = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        update(result);
        notifyResult(result, current.stopped == R.string.backup_cancelled);
        updateReminder(this, true);
    }

    static int percent(int completed, int total, boolean backup) {
        if (total <= 0) return 0;
        return (int) Math.min(backup ? 99 : 100, Math.max(0, completed) * 100L / total);
    }

    static String withPercent(Context context, String message, int completed, int total, boolean backup) {
        if (total <= 0) return message;
        NumberFormat format = NumberFormat.getPercentInstance(context.getResources().getConfiguration().getLocales().get(0));
        return format.format(percent(completed, total, backup) / 100.0) + " · " + message;
    }

    private final class Progress implements ArchiveFormat.BackupProgressListener {
        private final Run current;
        private int completed, total = -1;
        private long bytes, lastUpdate, lastCheckpoint;

        Progress(Run current) { this.current = current; }

        @Override public void checkCancelled() {
            if (current.stopped != 0) throw new CancellationException();
        }

        @Override public void onBytesWritten(long value) {
            bytes = value;
            report(false);
        }

        @Override public void onProgress(int count, int records) {
            completed = count;
            total = records;
            report(count == records || count == 0);
        }

        private void report(boolean force) {
            checkCancelled();
            long now = SystemClock.uptimeMillis();
            if (!force && now - lastUpdate < 500) return;
            lastUpdate = now;
            if (total < 0) return;
            current.progress = snapshot();
            if (force || now - lastCheckpoint >= 10000) {
                lastCheckpoint = now;
                String checkpoint = current.progress;
                synchronized (current) {
                    checkCancelled();
                    ScheduleManager.prefs(ManualBackupService.this).edit().putString(CHECKPOINT, checkpoint).apply();
                }
            }
            boolean cancellable = current.cancellable.get();
            post(!cancellable || completed == total ? saving() : current.progress.trim(), cancellable);
        }

        private String snapshot() {
            if (total < 0) return "";
            return "\n" + withPercent(ManualBackupService.this, getString(R.string.backup_progress, completed, total),
                    completed, total, true) + "\n" + getString(R.string.backup_progress_bytes, bytes >> 20);
        }

        private String saving() {
            return current.progress.trim() + "\n" + getString(R.string.backup_progress_saving);
        }

        private void post(String message, boolean cancellable) {
            State next = new State(current, cancellable, false, message, 0, completed, total);
            MAIN.post(() -> {
                if (run != current || current.stopped != 0) return;
                update(next);
                notifyProgress(next);
            });
        }
    }

    private static boolean needsSwitchBack(Context context) {
        if (!RestoreSession.hasPendingSmsSwitchBack(context.getSharedPreferences(
                MainActivity.RESTORE_SMS_ROLE_PREFS, MODE_PRIVATE))) return false;
        try { return context.getPackageName().equals(Telephony.Sms.getDefaultSmsPackage(context)); }
        catch (RuntimeException unavailable) { return false; }
    }

    private void notifyProgress(State value) {
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null && manager.areNotificationsEnabled()
                    && NotificationSettings.selectChannel(manager.getNotificationChannel(NotificationSettings.PROGRESS), null) != null)
                manager.notify(PROGRESS, notification(value, NotificationSettings.PROGRESS, false));
        } catch (RuntimeException ignored) { }
    }

    private void notifyResult(State value, boolean cancelled) {
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager == null) return;
            String category = resultCategory(value.success, value.title, cancelled);
            String channel = NotificationSettings.resultChannel(this, manager, category, true);
            if (cancelled && channel != null)
                channel = NotificationSettings.selectChannel(manager.getNotificationChannel(NotificationSettings.PROGRESS), null);
            String tag = cancelled ? NotificationSettings.PROGRESS : category;
            for (String old : new String[]{NotificationSettings.SUCCESS, NotificationSettings.WARNING,
                    NotificationSettings.ERROR, NotificationSettings.PROGRESS}) {
                if (channel == null || !old.equals(tag)) manager.cancel(old, RESULT);
            }
            if (channel != null) manager.notify(tag, RESULT, notification(value, channel, cancelled));
        } catch (RuntimeException ignored) { } // Notification failure must not invalidate an archive.
    }

    static void clearResolvedReminder(Context context) {
        updateReminder(context, false);
    }

    private static void updateReminder(Context context, boolean postIfPending) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null) return;
            if (!needsSwitchBack(context)) {
                manager.cancel(REMINDER);
                return;
            }
            if (!postIfPending) return;
            manager.createNotificationChannel(new NotificationChannel(SWITCH_BACK,
                    context.getString(R.string.restricted_switch_back_title), NotificationManager.IMPORTANCE_DEFAULT));
            String channel = NotificationSettings.systemChannel(context, manager, SWITCH_BACK, true);
            if (channel != null) manager.notify(REMINDER, reminder(context, channel));
        } catch (RuntimeException ignored) { } // MainActivity also prompts while the role is pending.
    }

    static Notification reminder(Context context, String channel) {
        String message = context.getString(R.string.restricted_switch_back_message);
        PendingIntent settings = PendingIntent.getActivity(context, REMINDER,
                new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_backup_notification).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setCategory(Notification.CATEGORY_REMINDER).setAutoCancel(true)
                .setContentTitle(context.getString(R.string.restricted_switch_back_title))
                .setContentText(message).setStyle(new Notification.BigTextStyle().bigText(message))
                .setContentIntent(settings).addAction(new Notification.Action.Builder(null,
                        context.getString(R.string.restricted_switch_back_action), settings).build()).build();
    }

    static String resultCategory(boolean success, int title, boolean cancelled) {
        if (cancelled) return NotificationSettings.WARNING;
        if (!success) return NotificationSettings.ERROR;
        return title != R.string.notice_backup_complete_title
                ? NotificationSettings.WARNING : NotificationSettings.SUCCESS;
    }

    private Notification notification(State value, String channel, boolean cancelled) {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Notification.Builder builder = new Notification.Builder(this, channel)
                .setSmallIcon(R.drawable.ic_backup_notification).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(PendingIntent.getActivity(this, PROGRESS, open, PendingIntent.FLAG_IMMUTABLE))
                .setContentText(value.message).setStyle(new Notification.BigTextStyle().bigText(value.message));
        if (!value.running) {
            int title = R.string.manual_backup_failed;
            if (value.success) title = value.title;
            else if (cancelled) title = R.string.status_manual_backup;
            String category = resultCategory(value.success, value.title, cancelled);
            return builder.setCategory(cancelled ? Notification.CATEGORY_STATUS
                            : NotificationSettings.androidCategory(category))
                    .setContentTitle(getString(title)).setAutoCancel(true).build();
        }
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if (value.cancellable) {
            Intent cancel = new Intent(this, ManualBackupService.class).setAction("cancel:" + run.id);
            builder.addAction(new Notification.Action.Builder(null, getString(R.string.action_cancel),
                    PendingIntent.getService(this, PROGRESS, cancel, PendingIntent.FLAG_IMMUTABLE)).build());
        }
        return builder.setCategory(Notification.CATEGORY_PROGRESS)
                .setContentTitle(getString(R.string.status_manual_backup)).setOngoing(true)
                .setOnlyAlertOnce(true).setProgress(100, percent(value.completed, value.total, true), value.total <= 0).build();
    }
}
