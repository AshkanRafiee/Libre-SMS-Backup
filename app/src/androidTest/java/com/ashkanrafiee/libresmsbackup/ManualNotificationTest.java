package com.ashkanrafiee.libresmsbackup;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import static org.junit.Assert.*;

public class ManualNotificationTest {
    @Test public void manualResultsRespectLegacyAndIndependentChannelSettings() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        NotificationChannel progress = new NotificationChannel("manual_backups", "Progress",
                NotificationManager.IMPORTANCE_LOW);
        NotificationChannel results = ManualBackupService.resultChannel(context, progress, null);
        assertEquals("manual_backup_results", results.getId());
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, results.getImportance());
        progress.setImportance(NotificationManager.IMPORTANCE_NONE);
        assertNull(ManualBackupService.resultChannel(context, progress, null));
        assertSame(results, ManualBackupService.resultChannel(context, progress, results));
        results.setImportance(NotificationManager.IMPORTANCE_NONE);
        progress.setImportance(NotificationManager.IMPORTANCE_LOW);
        assertEquals(NotificationManager.IMPORTANCE_NONE,
                ManualBackupService.resultChannel(context, progress, results).getImportance());
    }
}
