package com.ashkanrafiee.libresmsbackup;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;

import java.util.Objects;

final class NotificationSettings {
    static final String SUCCESS = "backup_success";
    static final String WARNING = "backup_warning";
    static final String ERROR = "backup_error";
    static final String PROGRESS = "manual_backups";
    private static final String LEGACY_PROGRESS_MUTE = "legacy_progress_mute";

    private NotificationSettings() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("notification_settings", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context context, String key) {
        return prefs(context).getBoolean(key, true);
    }

    static void setEnabled(Context context, String key, boolean enabled) {
        prefs(context).edit().putBoolean(key, enabled).apply();
        if (!WARNING.equals(key)) return;
        if (!enabled) {
            ScheduledBackupReceiver.cancelExactAlarmNotification(context);
        } else if (Build.VERSION.SDK_INT >= 31 && ScheduleManager.enabled(context)
                && ScheduleManager.mode(context) != ScheduleManager.OFF) {
            try {
                AlarmManager alarms = context.getSystemService(AlarmManager.class);
                if (alarms != null && !alarms.canScheduleExactAlarms())
                    ScheduledBackupReceiver.notifyExactAlarmNeeded(context);
            } catch (RuntimeException ignored) { } // Scheduling will retry the warning.
        }
    }

    static String androidCategory(String key) {
        switch (key) {
            case ERROR: return Notification.CATEGORY_ERROR;
            case WARNING: return Notification.CATEGORY_REMINDER;
            default: return Notification.CATEGORY_STATUS;
        }
    }

    static void createChannels(Context context) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) createChannels(context, manager);
        } catch (RuntimeException ignored) { } // Android may be unavailable during startup.
    }

    private static void createChannels(Context context, NotificationManager manager) {
        // Before separate manual results existed, muting progress muted results too.
        if (manager.getNotificationChannel(SUCCESS) == null) {
            NotificationChannel progress = manager.getNotificationChannel(PROGRESS);
            if (progress != null && progress.getImportance() == NotificationManager.IMPORTANCE_NONE
                    && manager.getNotificationChannel("manual_backup_results") == null) {
                prefs(context).edit().putBoolean(LEGACY_PROGRESS_MUTE, true).apply();
            }
        }
        manager.createNotificationChannel(new NotificationChannel(SUCCESS,
                context.getString(R.string.notifications_success), NotificationManager.IMPORTANCE_DEFAULT));
        manager.createNotificationChannel(new NotificationChannel(WARNING,
                context.getString(R.string.notifications_warning), NotificationManager.IMPORTANCE_DEFAULT));
        manager.createNotificationChannel(new NotificationChannel(ERROR,
                context.getString(R.string.notifications_error), NotificationManager.IMPORTANCE_DEFAULT));
    }

    static String resultChannel(Context context, NotificationManager manager, String key, boolean manual) {
        if (!enabled(context, key) || !manager.areNotificationsEnabled()) return null;
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return null;
        if (manager.getNotificationChannel(key) == null) createChannels(context, manager);
        if (manual && prefs(context).getBoolean(LEGACY_PROGRESS_MUTE, false)) {
            NotificationChannel progress = manager.getNotificationChannel(PROGRESS);
            if (progress != null && progress.getImportance() == NotificationManager.IMPORTANCE_NONE) return null;
            prefs(context).edit().remove(LEGACY_PROGRESS_MUTE).apply();
        }
        return selectChannel(manager.getNotificationChannel(key),
                manager.getNotificationChannel(manual ? "manual_backup_results" : "scheduled_backups"));
    }

    static String selectChannel(NotificationChannel category, NotificationChannel legacy) {
        if (category == null || category.getImportance() == NotificationManager.IMPORTANCE_NONE) return null;
        if (legacy == null) return category.getId();
        if (legacy.getImportance() == NotificationManager.IMPORTANCE_NONE) return null;
        // Android owns user customizations. Keep delivering on customized legacy channels.
        NotificationChannel defaults = new NotificationChannel("default", "", NotificationManager.IMPORTANCE_DEFAULT);
        if (legacy.getImportance() != defaults.getImportance() || legacy.shouldVibrate() || legacy.shouldShowLights()
                || legacy.canBypassDnd() || !legacy.canShowBadge()
                || legacy.getLockscreenVisibility() != defaults.getLockscreenVisibility()
                || !Objects.equals(legacy.getSound(), defaults.getSound())) return legacy.getId();
        return category.getId();
    }
}
