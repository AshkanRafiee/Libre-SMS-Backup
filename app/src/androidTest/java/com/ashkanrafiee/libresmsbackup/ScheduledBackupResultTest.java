package com.ashkanrafiee.libresmsbackup;

import android.app.NotificationManager;
import android.app.Notification;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.service.notification.StatusBarNotification;

import androidx.test.platform.app.InstrumentationRegistry;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.Arrays;

import junit.framework.TestCase;

import static com.ashkanrafiee.libresmsbackup.ScheduledBackupReceiver.NOTIFICATION_EXACT_ALARM;
import static com.ashkanrafiee.libresmsbackup.ScheduledBackupReceiver.NOTIFICATION_RESULT;

public class ScheduledBackupResultTest extends TestCase {
    public void testScheduledTextOnlyBackupSkipsImageWithoutWarningAndPrunesMatchingScope() throws Exception {
        withProvider(false, (context, provider, manager) -> {
            BackupOptions.saveScope(context, true, false, false, false, 15);
            provider.missingAttachment = true;
            ScheduledBackupReceiver.runOnce(context);
            SharedPreferences schedule = ScheduleManager.prefs(context);
            assertEquals(1, provider.published);
            assertTrue(provider.publishedName.startsWith("sms-backup-m0-"));
            assertEquals(1, provider.retentionScans);
            assertEquals(1, schedule.getInt("last_excluded_attachments", -1));
            assertEquals(1, schedule.getInt("last_skipped_mms", -1));
            assertEquals(0, schedule.getInt("last_omitted_attachments", -1));
        });
    }

    public void testUnavailableMmsKeepsPreviousBackupsAndWarns() throws Exception {
        withProvider(false, (context, provider, manager) -> {
            provider.mmsUnavailable = true;
            ScheduledBackupReceiver.runOnce(context);
            assertEquals(1, provider.published);
            assertEquals(0, provider.retentionScans);
            assertTrue(ScheduleManager.prefs(context).getBoolean("last_check_access", false));
        });
    }

    public void testScheduledLimitFailureAndOmissionsSurviveBlockedNotifications() throws Exception {
        withProvider(false, ScheduledBackupResultTest::exerciseSchedule);
    }

    public void testScheduledLimitFailureAndOmissionsPostResultNotifications() throws Exception {
        withProvider(true, ScheduledBackupResultTest::exerciseSchedule);
    }

    public void testMutedSuccessStillPostsAccessWarningAndRecordsCleanBackup() throws Exception {
        withProvider(true, (context, provider, manager) -> {
            NotificationSettings.setEnabled(context, NotificationSettings.SUCCESS, false);
            NotificationSettings.setEnabled(context, NotificationSettings.ERROR, false);
            provider.mmsUnavailable = true;
            ScheduledBackupReceiver.runOnce(context);
            assertPosted(manager, NOTIFICATION_RESULT, NotificationSettings.WARNING, context.getString(R.string.backup_check_access_title),
                    context.getString(R.string.backup_check_access_detail));
            provider.mmsUnavailable = false;
            ScheduledBackupReceiver.runOnce(context);
            assertEquals(2, provider.published);
            assertEquals(1, provider.retentionScans);
            ScheduledBackupReceiver.notifyExactAlarmNeeded(context);
            assertPosted(manager, NOTIFICATION_EXACT_ALARM, null, context.getString(R.string.schedule_title),
                    context.getString(R.string.schedule_exact_needed));
            for (StatusBarNotification active : manager.getActiveNotifications()) {
                if (active.getId() == NOTIFICATION_RESULT) assertEquals(NotificationSettings.WARNING, active.getTag());
            }
        });
    }

    public void testWarningMuteCancelsExactAlarmAndAllowsFutureReminders() throws Exception {
        withProvider(true, (context, provider, manager) -> {
            String title = context.getString(R.string.schedule_title);
            String message = context.getString(R.string.schedule_exact_needed);
            ScheduledBackupReceiver.notifyExactAlarmNeeded(context);
            assertPosted(manager, NOTIFICATION_EXACT_ALARM, null, title, message);
            NotificationSettings.setEnabled(context, NotificationSettings.WARNING, false);
            assertNull(NotificationSettings.resultChannel(context, manager, NotificationSettings.WARNING, false));
            long deadline = android.os.SystemClock.elapsedRealtime() + 2500;
            while (Arrays.stream(manager.getActiveNotifications()).anyMatch(n -> n.getId() == NOTIFICATION_EXACT_ALARM)) {
                if (android.os.SystemClock.elapsedRealtime() >= deadline) fail("Muted reminder still visible");
                android.os.SystemClock.sleep(50);
            }
            NotificationSettings.setEnabled(context, NotificationSettings.WARNING, true);
            ScheduledBackupReceiver.notifyExactAlarmNeeded(context);
            assertPosted(manager, NOTIFICATION_EXACT_ALARM, null, title, message);
        });
    }

    public void testStopDuringVerificationOrRenameRollsBackWithoutRetention() throws Exception {
        withProvider(false, (context, provider, manager) -> {
            SharedPreferences schedule = ScheduleManager.prefs(context);
            schedule.edit().putString("last_error", "previous").apply();
            ScheduledBackupJobService.Run verifying = new ScheduledBackupJobService.Run();
            provider.onVerify = () -> assertTrue(verifying.stop());
            ScheduledBackupReceiver.runOnce(context, verifying);
            assertTrue(verifying.stopped);
            assertEquals(0, provider.published);
            assertEquals(TestProvider.PARTIAL, provider.lastDeleted);

            ScheduledBackupJobService.Run renaming = new ScheduledBackupJobService.Run();
            provider.onVerify = null;
            provider.onRename = () -> assertTrue(renaming.stop());
            ScheduledBackupReceiver.runOnce(context, renaming);
            assertEquals(1, provider.published);
            assertEquals(TestProvider.SAVED, provider.lastDeleted);
            assertEquals(2, provider.deleted);
            assertEquals(0, provider.retentionScans);
            assertFalse(schedule.contains("last_success"));
            assertEquals("previous", schedule.getString("last_error", null));
        });
    }

    public void testStopDuringRetentionDoesNotDeleteOrRetryPublishedBackup() throws Exception {
        withProvider(false, (context, provider, manager) -> {
            ScheduledBackupJobService.Run run = new ScheduledBackupJobService.Run();
            provider.onRetention = () -> assertFalse(run.stop());
            ScheduledBackupReceiver.runOnce(context, run);
            assertTrue(run.stopped);
            assertEquals(1, provider.published);
            assertEquals(0, provider.deleted);
            assertTrue(ScheduleManager.prefs(context).contains("last_success"));
        });
    }

    public void testScheduledRetentionProtectsRenamedDocumentAfterClockRollback() throws Exception {
        withProvider(false, (context, provider, manager) -> {
            ScheduleManager.prefs(context).edit().putInt("retention_keep", 1).apply();
            String file = "application/octet-stream";
            provider.children = new Object[][] {
                    {"future", "sms-backup-20240302-000000.lsb", file},
                    {"saved", "sms-backup-20240301-000000.lsb", file},
                    {"old", "sms-backup-20240229-235959.lsb", file}
            };
            ScheduledBackupReceiver.runOnce(context);
            assertEquals(1, provider.published);
            assertEquals(1, provider.deleted);
            assertEquals("old", DocumentsContract.getDocumentId(provider.lastDeleted));
        });
    }

    public void testRetentionProtectsSameSecondPublishEvenWithStalePartialListing() throws Exception {
        withProvider(false, (context, provider, manager) -> {
            ScheduleManager.prefs(context).edit().putInt("retention_keep", 1).apply();
            String file = "application/octet-stream";
            provider.children = new Object[][] {
                    {"first", "sms-backup-20240301-000000.lsb", file},
                    {"saved", "sms-backup-20240301-000000-1.lsb", file},
                    {"saved", "sms-backup-20240301-000000-1.lsb.partial", file}
            };
            ScheduleManager.prune(context, ScheduleManager.folder(context), TestProvider.SAVED, () -> false);
            assertEquals(0, provider.deleted);
        });
    }

    public void testRetentionOnlyPrunesMatchingBackupScope() throws Exception {
        withProvider(false, (context, provider, manager) -> {
            ScheduleManager.prefs(context).edit().putInt("retention_keep", 1).apply();
            Uri folder = ScheduleManager.folder(context);
            String file = "application/octet-stream";
            provider.children = new Object[34][];
            for (int scope = 0; scope <= 16; scope++) {
                String prefix = "sms-backup-" + (scope == 15 ? "" : scope == 16 ? "calls-" : "m" + scope + "-");
                Uri partial = ScheduleManager.newBackupFile(context, folder, true, scope);
                ScheduleManager.publishBackupFile(context, partial, () -> false, scope);
                assertTrue(provider.publishedName.startsWith(prefix));
                assertTrue(provider.publishedName.endsWith(".lsb.enc"));
                provider.children[2 * scope] = new Object[]{"new" + scope, provider.publishedName, file};
                provider.children[2 * scope + 1] = new Object[]{"old" + scope, prefix + "20200101-000000-1.lsb", file};
            }
            for (int scope = 0; scope <= 16; scope++) {
                if (scope == 15) ScheduleManager.prune(context);
                else ScheduleManager.prune(context, folder, null, () -> false, scope);
                assertEquals(scope + 1, provider.deleted);
                assertEquals("old" + scope, DocumentsContract.getDocumentId(provider.lastDeleted));
            }
        });
    }

    public void testPruneCleansStalePartialsAcrossAllRecognizedScopes() throws Exception {
        withProvider(false, (context, provider, manager) -> {
            String file = "application/octet-stream";
            for (int scope = 0; scope <= 16; scope++) {
                String prefix = "sms-backup-" + (scope == 15 ? "" : scope == 16 ? "calls-" : "m" + scope + "-");
                provider.children = new Object[][] {
                        {"stale", prefix + "20200101-000000-99.lsb.enc.partial", file},
                        {"padded", "sms-backup-m01-20200101-000000.lsb.partial", file},
                        {"all", "sms-backup-m15-20200101-000000.lsb.partial", file},
                        {"calls", "sms-backup-m16-20200101-000000.lsb.partial", file}
                };
                ScheduleManager.prune(context);
                assertEquals(scope + 1, provider.deleted);
                assertEquals("stale", DocumentsContract.getDocumentId(provider.lastDeleted));
            }
        });
    }

    public void testRetentionOnlyDeletesGeneratedFilesWithRealDates() throws Exception {
        withProvider(false, (context, provider, manager) -> {
            ScheduleManager.prefs(context).edit().putInt("retention_keep", 1).apply();
            String file = "application/octet-stream";
            String dir = DocumentsContract.Document.MIME_TYPE_DIR;
            provider.children = new Object[][] {
                    {"new", "sms-backup-20240301-000000.lsb", file},
                    {"old", "sms-backup-20240229-235959-99.lsb.enc", file},
                    {"folder", "sms-backup-20200101-000000.lsb", dir},
                    {"partial-folder", "sms-backup-20200101-000000.lsb.partial", dir},
                    {"unknown", "sms-backup-20200101-000000.lsb", null},
                    {"copy", "sms-backup-20200101-000000-copy.lsb", file},
                    {"zero", "sms-backup-20200101-000000-0.lsb", file},
                    {"padded", "sms-backup-20200101-000000-01.lsb.enc", file},
                    {"large", "sms-backup-20200101-000000-100.lsb.partial", file},
                    {"date", "sms-backup-20230229-120000.lsb", file},
                    {"time", "sms-backup-20200101-240000.lsb.partial", file}
            };
            ScheduleManager.prune(context);
            assertEquals(1, provider.deleted);
            assertEquals("old", DocumentsContract.getDocumentId(provider.lastDeleted));
        });
    }

    public void testOverlappingPruneSkipsLivePartialEvenAfterClockChange() throws Exception {
        withProvider(false, (context, provider, manager) -> {
            Uri partial = ScheduleManager.newBackupFile(context);
            try {
                provider.children = new Object[][] {
                        {"partial", "sms-backup-20200101-000000.lsb.partial", "application/octet-stream"},
                        {"abandoned", "sms-backup-20200101-000000-1.lsb.enc.partial", "application/octet-stream"}
                };
                ScheduleManager.prune(context, ScheduleManager.folder(context), null, () -> false, ScheduleManager.CALLS_ONLY);
                assertEquals(1, provider.deleted);
                assertEquals("abandoned", DocumentsContract.getDocumentId(provider.lastDeleted));
            } finally {
                ScheduledBackupReceiver.deleteDestination(context, partial);
            }
            // Simulate failed provider deletion leaving the same partial behind.
            provider.children = new Object[][] {provider.children[0]};
            ScheduleManager.prune(context);
            assertEquals(3, provider.deleted);
            assertEquals(partial, provider.lastDeleted);
        });
    }

    private interface Scenario {
        void run(Context context, TestProvider provider, NotificationManager manager) throws Exception;
    }

    private static void withProvider(boolean notifications, Scenario scenario) throws Exception {
        if (Build.VERSION.SDK_INT < 31) return;
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        NotificationManager manager = notifications ? target.getSystemService(NotificationManager.class) : null;
        if (notifications) assertTrue("Grant notification permission for delivery tests", manager.areNotificationsEnabled());
        File file = File.createTempFile("scheduled-notify-", ".lsb", target.getCacheDir());
        String prefix = file.getName();
        TestProvider provider = new TestProvider(file);
        ContentResolver resolver = ContentResolver.wrap(provider);
        Context context = new ContextWrapper(target) {
            @Override public ContentResolver getContentResolver() { return resolver; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences(prefix + name, mode);
            }
            @Override public int checkSelfPermission(String permission) {
                return PackageManager.PERMISSION_GRANTED;
            }
            @Override public Object getSystemService(String name) {
                return Context.NOTIFICATION_SERVICE.equals(name) ? manager : null;
            }
        };
        try {
            ScheduleManager.prefs(context).edit().putBoolean("enabled", true).apply();
            ScheduleManager.saveFolder(context, Uri.parse("content://test.backups/tree/root"));
            BackupOptions.setIncludeCalls(context, false);
            scenario.run(context, provider, manager);
        } finally {
            if (manager != null) {
                manager.cancel(NotificationSettings.SUCCESS, NOTIFICATION_RESULT);
                manager.cancel(NotificationSettings.WARNING, NOTIFICATION_RESULT);
                manager.cancel(NotificationSettings.ERROR, NOTIFICATION_RESULT);
                ScheduledBackupReceiver.cancelExactAlarmNotification(context);
            }
            target.deleteSharedPreferences(prefix + "notification_settings");
            target.deleteSharedPreferences(prefix + "scheduled_backup");
            target.deleteSharedPreferences(prefix + "backup_options");
            file.delete();
        }
    }

    private static void exerciseSchedule(Context context, TestProvider provider, NotificationManager manager) {
        SharedPreferences schedule = ScheduleManager.prefs(context);
        provider.wideRecord = true;
        ScheduledBackupReceiver.runOnce(context);
        String failure = context.getString(R.string.backup_error_metadata_limit);
        assertEquals(failure, schedule.getString("last_error", null));
        assertFalse(schedule.contains("last_success"));
        assertEquals(0, provider.published);
        assertEquals(1, provider.deleted);
        assertEquals(0, provider.retentionScans);
        if (manager != null) assertPosted(manager, NOTIFICATION_RESULT, NotificationSettings.ERROR,
                context.getString(R.string.notification_backup_failed_title), failure);

        provider.wideRecord = false;
        provider.missingAttachment = true;
        ScheduledBackupReceiver.runOnce(context);
        assertFalse(schedule.contains("last_error"));
        assertTrue(schedule.contains("last_success"));
        assertEquals(1, schedule.getInt("last_omitted_attachments", -1));
        assertEquals("scheduled export should visit the MMS only once", 1, provider.mmsVisits);
        assertEquals(1, provider.published);
        assertEquals(0, provider.retentionScans);
        if (manager != null) assertPosted(manager, NOTIFICATION_RESULT, NotificationSettings.WARNING, context.getString(R.string.backup_saved_with_omissions),
                BackupSummaryFormatter.omittedAttachments(context, 1));

        provider.missingAttachment = false;
        ScheduledBackupReceiver.runOnce(context);
        assertEquals(0, schedule.getInt("last_omitted_attachments", -1));
        assertEquals(2, provider.published);
        assertEquals(1, provider.retentionScans);
        if (manager != null) {
            assertPosted(manager, NOTIFICATION_RESULT, NotificationSettings.SUCCESS,
                    context.getString(R.string.notification_backup_complete_title), BackupSummaryFormatter.format(context, 1, 0, 0, 0));
            assertPosted(manager, NOTIFICATION_RESULT, NotificationSettings.WARNING, context.getString(R.string.backup_saved_with_omissions),
                    BackupSummaryFormatter.omittedAttachments(context, 1));
        }
    }

    private static void assertPosted(NotificationManager manager, int id, String tag, String title, String message) {
        // Posting is asynchronous; transact with the service until it reports the matching result.
        long deadline = android.os.SystemClock.elapsedRealtime() + 2500;
        do {
            for (StatusBarNotification active : manager.getActiveNotifications()) {
                Bundle extras = active.getNotification().extras;
                if (active.getId() == id && java.util.Objects.equals(tag, active.getTag())
                        && title.equals(String.valueOf(extras.getCharSequence(Notification.EXTRA_TITLE)))
                        && String.valueOf(extras.getCharSequence(Notification.EXTRA_BIG_TEXT)).contains(message)) {
                    String expected = NotificationSettings.ERROR.equals(tag) ? Notification.CATEGORY_ERROR
                            : NotificationSettings.SUCCESS.equals(tag) ? Notification.CATEGORY_STATUS
                            : Notification.CATEGORY_REMINDER;
                    assertEquals(expected, active.getNotification().category);
                    return;
                }
            }
            android.os.SystemClock.sleep(50);
        } while (android.os.SystemClock.elapsedRealtime() < deadline);
        fail("scheduled backup notification did not contain the expected result");
    }

    private static final class TestProvider extends ContentProvider {
        private static final Uri PARTIAL = Uri.parse("content://test.backups/tree/root/document/partial");
        private static final Uri SAVED = Uri.parse("content://test.backups/tree/root/document/saved");
        Runnable onVerify, onRename, onRetention;
        Object[][] children = {};
        int retentionScans;
        int mmsVisits;
        Uri lastDeleted;
        private final File file;
        private String partialName;
        private String publishedName;
        boolean wideRecord;
        boolean missingAttachment;
        boolean mmsUnavailable;
        int published;
        int deleted;

        TestProvider(File file) { this.file = file; }

        @Override public boolean onCreate() { return true; }

        @Override public Bundle call(String method, String arg, Bundle extras) {
            Bundle result = new Bundle();
            if ("android:createDocument".equals(method)) {
                partialName = extras.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                result.putParcelable("uri", PARTIAL);
            } else if ("android:renameDocument".equals(method)) {
                publishedName = extras.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                published++;
                if (onRename != null) onRename.run();
                result.putParcelable("uri", SAVED);
            } else if ("android:deleteDocument".equals(method)) {
                lastDeleted = extras.getParcelable("uri");
                deleted++;
            }
            return result;
        }

        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
            if (PARTIAL.equals(uri)) {
                // The first query identifies the partial before streaming; verification follows export.
                if (onVerify != null && file.length() > 0) onVerify.run();
                return row(projection, partialName);
            }
            if ("test.backups".equals(uri.getAuthority())) {
                if (projection.length == 3) {
                    retentionScans++;
                    if (onRetention != null) {
                        onRetention.run();
                        return row(projection, "old", "sms-backup-20200101-000000.lsb.partial", "application/octet-stream");
                    }
                    MatrixCursor cursor = new MatrixCursor(projection);
                    for (Object[] child : children) cursor.addRow(child);
                    return cursor;
                }
                return new MatrixCursor(projection);
            }
            switch (uri.toString()) {
                case "content://sms":
                    if (!wideRecord) return row(new String[]{"body"}, "test");
                    char[] body = new char[4 * 1024 * 1024];
                    Arrays.fill(body, 'a');
                    return row(new String[]{"body"}, new String(body));
                case "content://mms":
                    if (mmsUnavailable) return null;
                    MatrixCursor messages = new MatrixCursor(new String[]{"_id"}) {
                        @Override public boolean onMove(int oldPosition, int newPosition) {
                            mmsVisits++;
                            return true;
                        }
                    };
                    if (missingAttachment) messages.addRow(new Object[]{1L});
                    return messages;
                case "content://mms/1/part":
                    return row(new String[]{"_id", "ct"}, 2L, "image/png");
                case "content://mms/1/addr":
                    return new MatrixCursor(new String[]{"address"});
                default: return null;
            }
        }

        private static MatrixCursor row(String[] columns, Object... values) {
            MatrixCursor cursor = new MatrixCursor(columns);
            cursor.addRow(values);
            return cursor;
        }

        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            if (PARTIAL.equals(uri)) return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode));
            throw new FileNotFoundException();
        }

        @Override public int delete(Uri uri, String selection, String[] args) {
            assertEquals(PARTIAL, uri);
            deleted++;
            return 1;
        }

        @Override public String getType(Uri uri) { return null; }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
            throw new UnsupportedOperationException();
        }
    }
}
