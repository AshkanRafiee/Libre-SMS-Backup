package com.ashkanrafiee.libresmsbackup;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import static org.junit.Assert.*;

public class ManualNotificationTest {
    @Test public void resultPreferencesDefaultOnAndPersistIndependently() {
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Context context = new ContextWrapper(target) {
            @Override public Object getSystemService(String name) {
                return Context.NOTIFICATION_SERVICE.equals(name) ? null : super.getSystemService(name);
            }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences("test_notifications", mode);
            }
        };
        target.deleteSharedPreferences("test_notifications");
        try {
            String[] keys = {NotificationSettings.SUCCESS, NotificationSettings.WARNING, NotificationSettings.ERROR};
            for (String key : keys) assertTrue(NotificationSettings.enabled(context, key));
            for (String key : keys) {
                NotificationSettings.setEnabled(context, key, false);
                for (String other : keys) assertEquals(!key.equals(other), NotificationSettings.enabled(context, other));
                NotificationSettings.setEnabled(context, key, true);
            }
        } finally {
            target.deleteSharedPreferences("test_notifications");
        }
    }

    @Test public void switchBackReminderHasIndependentChannelAndSettingsAction() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Notification reminder = ManualBackupService.reminder(context, ManualBackupService.SWITCH_BACK);
        assertEquals(ManualBackupService.SWITCH_BACK, reminder.getChannelId());
        assertNotEquals(NotificationSettings.WARNING, reminder.getChannelId());
        assertEquals(Notification.CATEGORY_REMINDER, reminder.category);
        assertEquals(context.getString(R.string.restricted_switch_back_title),
                reminder.extras.getCharSequence(Notification.EXTRA_TITLE));
        assertEquals(1, reminder.actions.length);
        assertEquals(context.getString(R.string.restricted_switch_back_action), reminder.actions[0].title);
        assertNotNull(reminder.contentIntent);
        assertEquals(reminder.contentIntent, reminder.actions[0].actionIntent);
    }

    @Test public void manualResultsDependOnlyOnBackupOutcome() {
        int clean = R.string.notice_backup_complete_title;
        assertEquals(NotificationSettings.SUCCESS, ManualBackupService.resultCategory(true, clean, false));
        assertEquals(NotificationSettings.WARNING, ManualBackupService.resultCategory(true,
                R.string.backup_saved_with_omissions, false));
        assertEquals(NotificationSettings.WARNING, ManualBackupService.resultCategory(true,
                R.string.backup_check_access_title, false));
        assertEquals(NotificationSettings.WARNING, ManualBackupService.resultCategory(false, 0, true));
        assertEquals(NotificationSettings.ERROR, ManualBackupService.resultCategory(false, 0, false));
    }

    @Test public void resultsRespectLegacyAndIndependentChannelSettings() {
        NotificationChannel result = new NotificationChannel(NotificationSettings.WARNING, "Warnings",
                NotificationManager.IMPORTANCE_DEFAULT);
        assertEquals(result.getId(), NotificationSettings.selectChannel(result, null));
        for (String id : new String[]{"manual_backup_results", "scheduled_backups"}) {
            NotificationChannel legacy = new NotificationChannel(id, "Results", NotificationManager.IMPORTANCE_DEFAULT);
            assertEquals(result.getId(), NotificationSettings.selectChannel(result, legacy));
            legacy.setImportance(NotificationManager.IMPORTANCE_NONE);
            assertNull(NotificationSettings.selectChannel(result, legacy));
            legacy.setImportance(NotificationManager.IMPORTANCE_LOW);
            assertEquals(result.getId(), NotificationSettings.selectChannel(result, legacy));
            legacy.setImportance(NotificationManager.IMPORTANCE_DEFAULT);
            legacy.setSound(null, null);
            assertEquals(result.getId(), NotificationSettings.selectChannel(result, legacy));
            result.setImportance(NotificationManager.IMPORTANCE_NONE);
            assertNull(NotificationSettings.selectChannel(result, legacy));
            result.setImportance(NotificationManager.IMPORTANCE_DEFAULT);
        }
    }
}
