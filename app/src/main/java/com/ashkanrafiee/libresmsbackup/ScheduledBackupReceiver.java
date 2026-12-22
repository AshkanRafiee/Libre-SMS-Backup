package com.ashkanrafiee.libresmsbackup;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;

import com.ashkanrafiee.libresmsbackup.archive.ArchiveFormat;
import com.ashkanrafiee.libresmsbackup.archive.ArchiveCrypto;

import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Arms the next alarm and hands each export to JobScheduler. */
public final class ScheduledBackupReceiver extends BroadcastReceiver {
    private static final String CHANNEL = "scheduled_backups";
    static final String EXTRA_NOTIFICATION_ACTION = "notification_action";
    static final String ACTION_FOLDER = "folder";
    static final String ACTION_PERMISSION = "permission";
    static final String ACTION_SMS_ACCESS = "sms_access";
    static final String ACTION_ENCRYPTION = "encryption";
    static final String ACTION_SCOPE = "scope";
    static final String ACTION_RESTRICTED_MESSAGES = "restricted_messages";
    static final String ACTION_EXACT_ALARM = "exact_alarm";
    private static final int NOTIFICATION_RESULT = 402;
    private static final int NOTIFICATION_EXACT_ALARM = 403;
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
                destination = ScheduleManager.newBackupFile(context, folder, encrypted);
                if (cancelled.getAsBoolean()) return;
                ArchiveFormat.BackupSummary summary = ArchiveFormat.create(context, destination, password, encrypted,
                        includeSms, includeCalls, includeRestrictedMessages, new ArchiveFormat.BackupProgressListener() {
                            @Override public boolean needsTotal() { return false; }

                            @Override public void checkCancelled() {
                                if (run.stopped || Thread.currentThread().isInterrupted()) throw new CancellationException();
                            }

                            @Override public void onProgress(int written, int total) { checkCancelled(); }
                            @Override public void onBytesWritten(long bytes) { checkCancelled(); }
                        });
                if (cancelled.getAsBoolean()) return;
                destination = ScheduleManager.publishBackupFile(context, destination, cancelled);
                // A provider can finish rename after stop. Roll back using its returned URI.
                if (cancelled.getAsBoolean() || !run.complete()) return;
                published = true;
                recordSuccess(context, summary);
                if (summary.omittedAttachments == 0) {
                    try { ScheduleManager.prune(context, folder, cancelled); } catch (Exception ignored) { }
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
        try {
            if (DocumentsContract.deleteDocument(context.getContentResolver(), destination)) return;
        } catch (Exception ignored) { }
        try { context.getContentResolver().delete(destination, null, null); } catch (Exception ignored) { }
    }

    private static void fail(Context context, String message, String action) {
        ScheduleManager.prefs(context).edit().putString("last_error", message).apply();
        notifyUser(context, R.string.notification_backup_failed_title, message, action);
    }

    private static void recordSuccess(Context context, ArchiveFormat.BackupSummary summary) {
        ScheduleManager.prefs(context).edit().putLong("last_success", System.currentTimeMillis())
                .putInt("last_omitted_attachments", summary.omittedAttachments).remove("last_error").apply();
        int title = summary.omittedAttachments == 0
                ? R.string.notification_backup_complete_title : R.string.backup_saved_with_omissions;
        notifyUser(context, title, BackupSummaryFormatter.format(context, summary), null);
    }

    private static void notifyUser(Context context, int title, String message, String action) {
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        try {
            createChannel(context, manager);
            if (!manager.areNotificationsEnabled()) return;
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) return;
            NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
            if (channel == null || channel.getImportance() == NotificationManager.IMPORTANCE_NONE) return;
            manager.notify(NOTIFICATION_RESULT, buildResultNotification(context, title, message, action));
        } catch (SecurityException ignored) {
            // Notification permission may change while the job is finishing.
        }
    }

    static Notification buildResultNotification(Context context, int title, String message, String action) {
        Intent open = new Intent(context, MainActivity.class);
        if (action != null) open.putExtra(EXTRA_NOTIFICATION_ACTION, action);
        return new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification).setContentTitle(context.getString(title))
                .setContentText(message).setStyle(new Notification.BigTextStyle().bigText(message))
                .setAutoCancel(true).setContentIntent(PendingIntent.getActivity(context, NOTIFICATION_RESULT,
                        open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .build();
    }

    static void notifyExactAlarmNeeded(Context context) {
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        createChannel(context, manager);
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return;
        Intent settings = new Intent(context, MainActivity.class).putExtra(EXTRA_NOTIFICATION_ACTION, ACTION_EXACT_ALARM);
        android.app.Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new android.app.Notification.Builder(context, CHANNEL) : new android.app.Notification.Builder(context);
        builder.setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.notification_backup_failed_title))
                .setContentText(context.getString(R.string.schedule_exact_needed))
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(context, NOTIFICATION_EXACT_ALARM, settings,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        manager.notify(NOTIFICATION_EXACT_ALARM, builder.build());
    }

    static void cancelExactAlarmNotification(Context context) {
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(NOTIFICATION_EXACT_ALARM);
    }

    private static void createChannel(Context context, NotificationManager manager) {
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                context.getString(R.string.notification_channel), NotificationManager.IMPORTANCE_DEFAULT));
    }
}
