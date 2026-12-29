package com.ashkanrafiee.libresmsbackup;

import androidx.test.platform.app.InstrumentationRegistry;

import com.ashkanrafiee.libresmsbackup.archive.AttachmentFilter;

import junit.framework.TestCase;

/** Verifies that the hero/content selection is persisted for every backup entry point. */
public class BackupOptionsTest extends TestCase {
    public void testRunKeepsOneScopeWhenPreferencesChange() {
        android.content.Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        android.content.SharedPreferences prefs = target.getSharedPreferences("snapshot_test", 0);
        android.content.Context context = new android.content.ContextWrapper(target) {
            private boolean read;

            @Override public android.content.SharedPreferences getSharedPreferences(String name, int mode) {
                assertFalse("Run reopened preferences", read);
                read = true;
                return prefs;
            }
        };
        try {
            prefs.edit().clear().putBoolean("include_calls", false)
                    .putBoolean("include_restricted_messages", true).putBoolean("encrypted", true)
                    .putInt("attachment_types", AttachmentFilter.AUDIO | Integer.MIN_VALUE).apply();
            BackupOptions run = BackupOptions.snapshot(context);
            prefs.edit().clear().putBoolean("include_sms", false).apply();
            assertTrue(run.sms);
            assertFalse(run.calls);
            assertTrue(run.restricted);
            assertTrue(run.encrypted);
            assertEquals(AttachmentFilter.AUDIO, run.attachmentMask);
        } finally {
            prefs.edit().clear().apply();
        }
    }

    public void testAttachmentDefaultsAndPartialSelection() {
        android.content.Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        android.content.Context context = new android.content.ContextWrapper(target) {
            @Override public android.content.SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences("scope_test_" + name, mode);
            }
        };
        android.content.SharedPreferences prefs = context.getSharedPreferences("backup_options", 0);
        prefs.edit().clear().apply();
        try {
            assertEquals(AttachmentFilter.ALL, BackupOptions.attachmentMask(context));
            int partial = AttachmentFilter.IMAGES | AttachmentFilter.AUDIO;
            BackupOptions.saveScope(context, true, true, false, false, partial);
            assertEquals(0, BackupOptions.attachmentMask(context));
            assertEquals(partial, BackupOptions.attachmentTypes(context));
            BackupOptions.saveScope(context, false, true, false, true, partial);
            assertEquals(0, BackupOptions.attachmentMask(context));
            BackupOptions.setIncludeSms(context, true);
            assertEquals(partial, BackupOptions.attachmentMask(context));
        } finally {
            prefs.edit().clear().apply();
        }
    }

    public void testEncryptionIsOffUntilExplicitlyEnabled() {
        android.content.Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        android.content.SharedPreferences preferences = context.getSharedPreferences("backup_options", android.content.Context.MODE_PRIVATE);
        boolean hadValue = preferences.contains("encrypted");
        boolean oldValue = BackupOptions.encrypted(context);
        try {
            preferences.edit().remove("encrypted").commit();
            assertFalse(BackupOptions.encrypted(context));
            BackupOptions.setEncrypted(context, true);
            assertTrue(BackupOptions.encrypted(context));
        } finally {
            if (hadValue) preferences.edit().putBoolean("encrypted", oldValue).commit();
            else preferences.edit().remove("encrypted").commit();
        }
    }

    public void testSelectedScopesPersist() {
        android.content.Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        boolean oldSms = BackupOptions.includeSms(context);
        boolean oldCalls = BackupOptions.includeCalls(context);
        try {
            BackupOptions.setIncludeSms(context, false);
            BackupOptions.setIncludeCalls(context, true);
            assertFalse(BackupOptions.includeSms(context));
            assertTrue(BackupOptions.includeCalls(context));
        } finally {
            BackupOptions.setIncludeSms(context, oldSms);
            BackupOptions.setIncludeCalls(context, oldCalls);
        }
    }
}
