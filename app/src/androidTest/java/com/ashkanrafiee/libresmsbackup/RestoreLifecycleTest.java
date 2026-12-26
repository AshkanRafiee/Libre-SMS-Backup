package com.ashkanrafiee.libresmsbackup;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;

import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleCallback;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;

import com.ashkanrafiee.libresmsbackup.archive.ArchiveCrypto;
import com.ashkanrafiee.libresmsbackup.archive.ArchiveFormat;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import junit.framework.TestCase;

/** Exercises backup and restore without changing the device's SMS role or data. */
public class RestoreLifecycleTest extends TestCase {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private MainActivity activity;

    public void testSwitchBackMarkerIsHiddenUntilSmsRestoreStops() throws Exception {
        SharedPreferences prefs = context.getSharedPreferences("test_restore_sms_role", Context.MODE_PRIVATE);
        onMain(() -> {
            RestoreSession session = new RestoreSession(null);
            prefs.edit().clear().commit();
            try {
                assertTrue(session.armSmsSwitchBack(prefs, "example.sms"));
                assertTrue(prefs.getBoolean("switch_back_pending", false));
                assertEquals("restore_failed", prefs.getString("switch_back_reason", ""));
                session.step = RestoreSession.Step.ROLE_REQUEST;
                assertFalse(RestoreSession.hasPendingSmsSwitchBack(prefs));

                // The result callback starts the worker before the Activity resumes.
                session.step = RestoreSession.Step.WRITING;
                assertFalse(RestoreSession.hasPendingSmsSwitchBack(prefs));
                session.finish(R.string.error_generic);
                assertTrue(RestoreSession.hasPendingSmsSwitchBack(prefs));
            } finally {
                session.finish(0);
                prefs.edit().clear().commit();
            }
            return null;
        });
    }

    public void testRecreationRestoresSelectionAndKeepsPayloadForPermissionResult() throws Exception {
        File archive = File.createTempFile("restore-lifecycle-", ".lsb", context.getCacheDir());
        try {
            try (OutputStream raw = new FileOutputStream(archive);
                 OutputStream output = ArchiveCrypto.openOutput(raw, context, null, false)) {
                output.write(("{\"schema\":" + ArchiveFormat.PAYLOAD_SCHEMA + ",\"sms\":[{}],\"calls\":[{}]}")
                        .getBytes(StandardCharsets.UTF_8));
            }
            launch();
            onMain(() -> {
                activity.onActivityResult(MainActivity.REQUEST_OPEN, Activity.RESULT_OK,
                        new Intent().setData(Uri.fromFile(archive)));
                return null;
            });
            RestoreSession session = awaitSelection();
            ArchiveFormat.PreparedRestore payload = onMain(() -> {
                assertTrue(callsCheckbox().isChecked());
                callsCheckbox().setChecked(false);
                return session.prepared;
            });

            recreate();
            onMain(() -> {
                assertSame(session, activity.onRetainNonConfigurationInstance());
                assertSame(payload, session.prepared);
                assertFalse(callsCheckbox().isChecked());
                // Simulate an outstanding Android permission request without opening system UI.
                session.step = RestoreSession.Step.READ_PERMISSION;
                return null;
            });

            recreate();
            onMain(() -> {
                assertSame(payload, session.prepared);
                activity.onRequestPermissionsResult(MainActivity.REQUEST_RESTORE_PERMISSIONS,
                        new String[0], new int[0]); // An interrupted request returns empty arrays.
                assertNull(activity.onRetainNonConfigurationInstance());
                assertNull(session.prepared);
                return null;
            });
        } finally {
            if (activity != null) onMain(() -> { activity.finish(); return null; });
            archive.delete();
        }
    }

    public void testDeniedStartRetryAndInterruptedBackupRecovery() throws Exception {
        onMain(() -> {
            PendingStart pending = new PendingStart(context);
            SharedPreferences prefs = ScheduleManager.prefs(pending);
            prefs.edit().clear().putLong("manual_last_success", 123L).apply();
            pending.reject = true;
            try {
                try {
                    ManualBackupService.start(pending);
                    fail("Denied start was reported as successful");
                } catch (IllegalStateException expected) {
                    assertEquals(1, pending.starts);
                }
                assertFalse(prefs.contains("manual_in_progress"));
                pending.reject = false;
                ManualBackupService.start(pending);
                ManualBackupService.start(pending);
                assertEquals(2, pending.starts);
                assertTrue(prefs.getBoolean("manual_in_progress", false));
                ManualBackupService.recover(pending);
                assertTrue(ManualBackupService.state.running);
                pending.dropProcessState();
                ManualBackupService.recover(pending);
                assertFalse(ManualBackupService.state.running);
                assertFalse(ManualBackupService.state.success);
                assertFalse(prefs.contains("manual_in_progress"));
                assertEquals(context.getString(R.string.manual_backup_interrupted),
                        prefs.getString("manual_last_error", null));
                assertEquals(123L, prefs.getLong("manual_last_success", 0));
                return null;
            } finally {
                pending.dropProcessState();
                prefs.edit().clear().apply();
            }
        });
    }

    public void testRecordProgressAndInterruptedBackupReport() throws Exception {
        assertEquals(33, ManualBackupService.percent(1, 3, true));
        assertEquals(99, ManualBackupService.percent(Integer.MAX_VALUE, Integer.MAX_VALUE, true));
        assertEquals(100, ManualBackupService.percent(10, 10, false));
        assertEquals("waiting", ManualBackupService.withPercent(context, "waiting", 0, 0, true));
        assertEquals("waiting", ManualBackupService.withPercent(context, "waiting", 0, -1, false));
        onMain(() -> {
            PendingStart pending = new PendingStart(context);
            SharedPreferences prefs = ScheduleManager.prefs(pending);
            try {
                ManualBackupService.start(pending);
                prefs.edit().putString("manual_checkpoint", "\n33% · 1/3\n17 MiB").apply();
                pending.dropProcessState();
                ManualBackupService.recover(pending);
                assertTrue(ManualBackupService.state.message.endsWith("33% · 1/3\n17 MiB"));
                assertTrue(ReportDiagnostics.create(pending).contains("33% · 1/3 17 MiB"));
                assertFalse(prefs.contains("manual_checkpoint"));
                prefs.edit().putString("manual_last_error", new String(new char[200]).replace('\0', 'x')
                        + "\n33% · 1/3\n17 MiB").apply();
                assertTrue(ReportDiagnostics.create(pending).contains("33% · 1/3 17 MiB"));
                ManualBackupService.start(pending);
                assertFalse(prefs.contains("manual_last_error"));
                return null;
            } finally {
                pending.dropProcessState();
                prefs.edit().clear().apply();
            }
        });
    }

    public void testManualBackupSurvivesRecreationAndCanStillBeCancelled() throws Exception {
        PendingStart pending = new PendingStart(context);
        try {
            launch();
            onMain(() -> {
                ManualBackupService.start(pending);
                assertTrue(ManualBackupService.state.running);
                assertTrue(ManualBackupService.state.cancellable);
                return null;
            });
            recreate();
            onMain(() -> {
                assertEquals(1, pending.starts);
                assertTrue(ManualBackupService.state.running);
                Field field = MainActivity.class.getDeclaredField("operationDialog");
                field.setAccessible(true);
                AlertDialog dialog = (AlertDialog) field.get(activity);
                assertNotNull(dialog);
                assertTrue(dialog.isShowing());
                View cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
                assertEquals(View.VISIBLE, cancel.getVisibility());
                assertTrue(cancel.isEnabled());
                cancel.performClick();
                assertFalse(ManualBackupService.state.cancellable);
                assertEquals(pending.getString(R.string.backup_cancelling), ManualBackupService.state.message);
                return null;
            });
        } finally {
            onMain(() -> {
                if (activity != null) activity.finish();
                pending.dropProcessState();
                ScheduleManager.prefs(pending).edit().clear().apply();
                return null;
            });
        }
    }

    public void testRealForegroundServiceHonorsCancelBeforeWorkerStarts() throws Exception {
        launch();
        try {
            onMain(() -> {
                ManualBackupService.start(activity);
                ManualBackupService.cancel();
                activity.finish();
                return null;
            });
            long deadline = SystemClock.elapsedRealtime() + 10_000;
            while (ManualBackupService.isRunning() && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(25);
            }
            assertFalse(ManualBackupService.isRunning());
            assertFalse(ManualBackupService.state.success);
            assertEquals(activity.getString(R.string.backup_cancelled), ManualBackupService.state.message);
            assertFalse(ScheduleManager.prefs(context).contains("manual_in_progress"));
        } finally {
            onMain(() -> { activity.finish(); return null; });
        }
    }

    // Hold service delivery so recreation happens before any worker can finish.
    private static final class PendingStart extends ContextWrapper {
        int starts;
        boolean reject;

        PendingStart(Context context) { super(context); }

        @Override public SharedPreferences getSharedPreferences(String name, int mode) {
            return super.getSharedPreferences("test_manual_" + name, mode);
        }

        void dropProcessState() {
            ManualBackupService.state = null;
        }

        @Override public ComponentName startForegroundService(Intent intent) {
            assertEquals(new ComponentName(this, ManualBackupService.class), intent.getComponent());
            starts++;
            if (reject) throw new IllegalStateException("Foreground start denied");
            return intent.getComponent();
        }
    }

    private void launch() {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            instrumentation.getUiAutomation().grantRuntimePermission(
                    context.getPackageName(), Manifest.permission.POST_NOTIFICATIONS);
        }
        activity = (MainActivity) instrumentation.startActivitySync(
                new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private RestoreSession awaitSelection() throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 10_000;
        do {
            RestoreSession selected = onMain(() -> {
                RestoreSession session = (RestoreSession) activity.onRetainNonConfigurationInstance();
                return session != null && session.step == RestoreSession.Step.SELECTION ? session : null;
            });
            if (selected != null) return selected;
            SystemClock.sleep(25);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("Restore preview did not reach the selection dialog");
    }

    private void recreate() throws Exception {
        MainActivity old = activity;
        ArrayBlockingQueue<MainActivity> replacement = new ArrayBlockingQueue<>(1);
        ActivityLifecycleCallback callback = (candidate, stage) -> {
            if (candidate != old && candidate instanceof MainActivity && stage == Stage.RESUMED) {
                replacement.offer((MainActivity) candidate);
            }
        };
        onMain(() -> {
            ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(callback);
            old.recreate();
            return null;
        });
        try {
            MainActivity recreated = replacement.poll(10, TimeUnit.SECONDS);
            assertNotNull("Activity did not resume after recreation", recreated);
            activity = recreated;
        } finally {
            onMain(() -> {
                ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(callback);
                return null;
            });
        }
    }

    private CheckBox callsCheckbox() throws Exception {
        Field field = MainActivity.class.getDeclaredField("restoreDialog");
        field.setAccessible(true);
        AlertDialog dialog = (AlertDialog) field.get(activity);
        assertNotNull(dialog);
        assertTrue(dialog.isShowing());
        CheckBox checkbox = findCheckbox(dialog.getWindow().getDecorView(),
                activity.getString(R.string.restore_calls_option, 1));
        assertNotNull(checkbox);
        return checkbox;
    }

    private static CheckBox findCheckbox(View view, String label) {
        if (view instanceof CheckBox && label.contentEquals(view.getContentDescription())) return (CheckBox) view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                CheckBox found = findCheckbox(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private <T> T onMain(Callable<T> work) throws Exception {
        FutureTask<T> result = new FutureTask<>(work);
        instrumentation.runOnMainSync(result);
        return result.get();
    }
}
