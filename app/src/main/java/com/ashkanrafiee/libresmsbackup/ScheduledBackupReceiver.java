package com.ashkanrafiee.libresmsbackup;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.pm.PackageManager;
import android.net.Uri;

import com.ashkanrafiee.libresmsbackup.archive.ArchiveFormat;
import com.ashkanrafiee.libresmsbackup.archive.ArchiveCrypto;

import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Arms the next alarm and hands each export to JobScheduler. */
public final class ScheduledBackupReceiver extends BroadcastReceiver {
    static final String EXTRA_NOTIFICATION_ACTION = "notification_action";
    static final String ACTION_FOLDER = "folder";
    static final String ACTION_PERMISSION = "permission";
    static final String ACTION_SMS_ACCESS = "sms_access";
    static final String ACTION_ENCRYPTION = "encryption";
    static final String ACTION_SCOPE = "scope";
    static final String ACTION_RESTRICTED_MESSAGES = "restricted_messages";
    static final String ACTION_EXACT_ALARM = "exact_alarm";
    static final int NOTIFICATION_RESULT = 402;
    static final int NOTIFICATION_EXACT_ALARM = 403;
    private static final Object RUN_LOCK = new Object();

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || !ScheduleManager.ACTION_RUN.equals(intent.getAction())) {
            ScheduleManager.scheduleNext(context.getApplicationContext());
            return;
        }
        final Context app = LocaleHelper.wrap(context.getApplicationContext());
        if (!ScheduleManager.enabled(app)) return;
        // Arm the next one-shot alarm before starting work. If the process is
        // killed during provider I/O, the schedule still has a future trigger.
        ScheduleManager.scheduleNext(app);
        ScheduleManager.prefs(app).edit().putLong("last_attempt", System.currentTimeMillis()).apply();
        // Even goAsync() is limited by the broadcast timeout. Only jobs own long exports.
        if (!ScheduleManager.enqueueScheduledRun(app)) {
            fail(app, app.getString(R.string.notification_backup_failed_body), null);
        }
    }

    static void runOnce(Context context) {
        runOnce(context, new ScheduledBackupJobService.Run());
    }

    static void runOnce(Context context, ScheduledBackupJobService.Run run) {
        Uri folder = ScheduleManager.folder(context);
        BooleanSupplier cancelled = () -> run.stopped || Thread.currentThread().isInterrupted()
                || !ScheduleManager.enabled(context) || !java.util.Objects.equals(folder, ScheduleManager.folder(context));
        if (cancelled.getAsBoolean()) return;
        ScheduleManager.prefs(context).edit().putLong("last_attempt", System.currentTimeMillis()).apply();
        Uri destination = null;
        char[] password = null;
        boolean published = false;
        try {
            synchronized (RUN_LOCK) {
                if (cancelled.getAsBoolean()) return;
                boolean includeSms = BackupOptions.includeSms(context);
                boolean includeCalls = BackupOptions.includeCalls(context);
                int attachmentMask = BackupOptions.attachmentMask(context);
                int scope = includeSms ? attachmentMask : ScheduleManager.CALLS_ONLY;
                boolean includeRestrictedMessages = BackupOptions.includeRestrictedMessages(context);
                if (!includeSms && !includeCalls && !includeRestrictedMessages) {
                    if (cancelled.getAsBoolean() || !run.complete()) return;
                    fail(context, context.getString(R.string.scheduled_error_scope), ACTION_SCOPE);
                    return;
                }
                if (includeRestrictedMessages) {
                    if (cancelled.getAsBoolean() || !run.complete()) return;
                    ScheduleManager.disable(context);
                    fail(context, context.getString(R.string.scheduled_error_restricted_messages), ACTION_RESTRICTED_MESSAGES);
                    return;
                }
                if ((includeSms && context.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED)
                        || (includeCalls && context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED)) {
                    if (cancelled.getAsBoolean() || !run.complete()) return;
                    fail(context, context.getString(R.string.scheduled_error_permission), ACTION_PERMISSION);
                    return;
                }
                boolean encrypted = BackupOptions.encrypted(context);
                if (encrypted) {
                    // Scheduled encrypted backups use the same password configured in the
                    // Encryption setting. There is no second schedule-only secret.
                    password = EncryptionPassword.load(context);
                    if (password == null) {
                        if (cancelled.getAsBoolean() || !run.complete()) return;
                        fail(context, context.getString(R.string.scheduled_error_password), ACTION_ENCRYPTION);
                        return;
                    }
                }
                if (cancelled.getAsBoolean()) return;
                destination = ScheduleManager.newBackupFile(context, folder, encrypted, scope);
                if (cancelled.getAsBoolean()) return;
                ArchiveFormat.BackupSummary summary = ArchiveFormat.create(context, destination, password, encrypted,
                        includeSms, includeCalls, includeRestrictedMessages, new ArchiveFormat.BackupProgressListener() {
                            @Override public boolean needsTotal() { return false; }

                            @Override public void checkCancelled() {
                                if (run.stopped || Thread.currentThread().isInterrupted()) throw new CancellationException();
                            }

                            @Override public void onProgress(int written, int total) { checkCancelled(); }
                            @Override public void onBytesWritten(long bytes) { checkCancelled(); }
                        }, attachmentMask);
                if (cancelled.getAsBoolean()) return;
                destination = ScheduleManager.publishBackupFile(context, destination, cancelled, scope);
                // A provider can finish rename after stop. Roll back using its returned URI.
                if (cancelled.getAsBoolean() || !run.complete()) return;
                published = true;
                recordSuccess(context, summary);
                if (!summary.checkAccess && summary.omittedAttachments == 0) {
                    try { ScheduleManager.prune(context, folder, destination, cancelled, scope); } catch (Exception ignored) { }
                }
            }
        } catch (Exception error) {
            if (published || cancelled.getAsBoolean() || !run.complete()) return;
            if (error instanceof SmsAccess.RestrictedException) {
                fail(context, context.getString(R.string.scheduled_error_sms_restricted), ACTION_SMS_ACCESS);
            } else {
                String message = BackupFailure.message(context, error);
                boolean limit = error instanceof ArchiveCrypto.PayloadTooLargeException
                        || error instanceof ArchiveFormat.MetadataLimitException;
                String detail = error.getMessage();
                boolean folderError = detail != null && (detail.contains("folder") || detail.contains("destination"));
                fail(context, message != null ? message : context.getString(R.string.notification_backup_failed_body),
                        limit ? ACTION_SCOPE : folderError ? ACTION_FOLDER : null);
            }
        } finally {
            if (password != null) Arrays.fill(password, '\0');
            if (!published) deleteDestination(context, destination);
        }
    }

    static void deleteDestination(Context context, Uri destination) {
        if (destination == null) return;
        ScheduleManager.deleteDestination(context, destination);
    }

    private static void fail(Context context, String message, String action) {
        ScheduleManager.prefs(context).edit().putString("last_error", message).apply();
        notifyUser(context, NOTIFICATION_RESULT, NotificationSettings.ERROR,
                R.string.notification_backup_failed_title, message, action);
    }

    private static void recordSuccess(Context context, ArchiveFormat.BackupSummary summary) {
        ScheduleManager.prefs(context).edit().putLong("last_success", System.currentTimeMillis())
                .putBoolean("last_check_access", summary.checkAccess)
                .putInt("last_excluded_attachments", summary.excludedAttachments)
                .putInt("last_skipped_mms", summary.skippedMms)
                .putInt("last_omitted_attachments", summary.omittedAttachments).remove("last_error").apply();
        int title = BackupSummaryFormatter.title(summary, R.string.notification_backup_complete_title);
        String category = title == R.string.notification_backup_complete_title
                ? NotificationSettings.SUCCESS : NotificationSettings.WARNING;
        notifyUser(context, NOTIFICATION_RESULT, category, title, BackupSummaryFormatter.format(context, summary), null);
    }

    private static void notifyUser(Context context, int id, String category, int title, String message, String action) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null) return;
            if (id == NOTIFICATION_RESULT) {
                manager.cancel(id); // Pre-category result, possibly with an obsolete repair action.
                if (!NotificationSettings.ERROR.equals(category)) manager.cancel(NotificationSettings.ERROR, id);
                if (!NotificationSettings.SUCCESS.equals(category)) manager.cancel(NotificationSettings.SUCCESS, id);
            }
            String channel = NotificationSettings.resultChannel(context, manager, category, false);
            if (channel == null) return;
            Notification notification = buildResultNotification(context, channel, category, id, title, message, action);
            if (id == NOTIFICATION_EXACT_ALARM) manager.notify(id, notification);
            else manager.notify(category, id, notification);
        } catch (RuntimeException ignored) { } // Notification failure must not interrupt scheduling or retention.
    }

    static Intent notificationIntent(Context context) {
        return new Intent().setClassName(context, context.getPackageName() + ".BackupNotification");
    }

    static Notification buildResultNotification(Context context, String channel, String category, int id,
                                                int title, String message, String action) {
        Intent open = notificationIntent(context).setAction(action);
        if (action != null) open.putExtra(EXTRA_NOTIFICATION_ACTION, action);
        return new Notification.Builder(context, channel)
                .setCategory(NotificationSettings.androidCategory(category))
                .setSmallIcon(R.drawable.ic_backup_notification).setContentTitle(context.getString(title))
                .setContentText(message).setStyle(new Notification.BigTextStyle().bigText(message))
                .setAutoCancel(true).setContentIntent(PendingIntent.getActivity(context, id,
                        open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .build();
    }

    static void notifyExactAlarmNeeded(Context context) {
        notifyUser(context, NOTIFICATION_EXACT_ALARM, NotificationSettings.WARNING,
                R.string.schedule_title, context.getString(R.string.schedule_exact_needed), ACTION_EXACT_ALARM);
    }

    static void cancelExactAlarmNotification(Context context) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) manager.cancel(NOTIFICATION_EXACT_ALARM);
        } catch (RuntimeException ignored) { }
    }
}
