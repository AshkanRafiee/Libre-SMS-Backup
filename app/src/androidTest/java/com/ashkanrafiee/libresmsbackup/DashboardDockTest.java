package com.ashkanrafiee.libresmsbackup;

import android.Manifest;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inspector.WindowInspector;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.CompoundButton;

import androidx.test.platform.app.InstrumentationRegistry;

import com.ashkanrafiee.libresmsbackup.archive.AttachmentFilter;

import java.util.concurrent.FutureTask;
import java.util.ArrayList;

import junit.framework.TestCase;

public class DashboardDockTest extends TestCase {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private MainActivity activity;

    @Override protected void setUp() {
        Context context = instrumentation.getTargetContext();
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            instrumentation.getUiAutomation().grantRuntimePermission(
                    context.getPackageName(), Manifest.permission.POST_NOTIFICATIONS);
        }
        activity = (MainActivity) instrumentation.startActivitySync(
                new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        instrumentation.waitForIdleSync();
    }

    @Override protected void tearDown() {
        if (activity != null) instrumentation.runOnMainSync(activity::finish);
    }

    public void testDockButtonsAreVisibleOutsideScrollView() throws Exception {
        onMain(() -> {
            View dock = activity.findViewById(R.id.dashboard_action_dock);
            assertTrue("Dashboard action dock should be a container", dock instanceof ViewGroup);
            assertTrue("Dashboard action dock should be visible", dock.isShown());
            assertFalse("Dashboard action dock must not scroll", dock instanceof ScrollView);
            for (ViewParent parent = dock.getParent(); parent != null; parent = parent.getParent()) {
                assertFalse("Dashboard action dock must be outside the ScrollView", parent instanceof ScrollView);
            }
            Button display = assertDockButton(dock, R.id.dashboard_display, R.string.footer_display);
            Button about = assertDockButton(dock, R.id.dashboard_about, R.string.footer_about);
            assertEquals(display.getHeight(), about.getHeight());
            // An odd number of available pixels can split unevenly by one pixel.
            assertTrue("Dock buttons should share the width equally",
                    Math.abs(display.getMeasuredWidth() - about.getMeasuredWidth()) <= 1);
        });
    }

    public void testDockAndMainActionButtonHeights() throws Exception {
        onMain(() -> {
            View backup = activity.findViewById(R.id.dashboard_backup);
            assertNotNull("Backup action should be present", backup);
            int backupHeight = backup.getMeasuredHeight();
            int minHeight = Math.round(52 * backup.getResources().getDisplayMetrics().density);
            Configuration config = backup.getResources().getConfiguration();
            boolean defaultEnglish = config.fontScale <= 1f
                    && "en".equals(config.getLocales().get(0).getLanguage());
            for (int id : new int[]{R.id.dashboard_backup, R.id.dashboard_restore,
                    R.id.dashboard_display, R.id.dashboard_about}) {
                View action = activity.findViewById(id);
                assertNotNull("Dashboard action should be present: " + id, action);
                String name = action.getResources().getResourceEntryName(id);
                assertTrue(name + " should measure at least 52dp high",
                        action.getMeasuredHeight() >= minHeight);
                if (defaultEnglish && id == R.id.dashboard_restore) {
                    assertEquals(name + " should match the Backup button height",
                            backupHeight, action.getMeasuredHeight());
                }
            }
        });
    }

    public void testDisplayButtonOpensDisplaySettings() throws Exception {
        UiAutomation automation = instrumentation.getUiAutomation();
        click(R.id.dashboard_display);
        try {
            awaitDisplayMenu(automation);
        } finally {
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        }
    }

    public void testNotificationChoicesConfirmBeforeMutingWarningsAndErrors() throws Exception {
        if (Build.VERSION.SDK_INT < 29) return;
        String[] keys = {NotificationSettings.SUCCESS, NotificationSettings.WARNING, NotificationSettings.ERROR};
        int[] titles = {R.string.notifications_success, R.string.notifications_warning, R.string.notifications_error};
        android.content.SharedPreferences prefs = activity.getSharedPreferences("notification_settings", Context.MODE_PRIVATE);
        java.util.Map<String, ?> original = prefs.getAll();
        try {
            for (String key : keys) prefs.edit().remove(key).apply();
            click(R.id.dashboard_notifications);
            for (int i = 0; i < keys.length; i++) {
                String key = keys[i];
                int title = titles[i];
                assertTrue(NotificationSettings.enabled(activity, key));
                clickChoice(title, true);
                if (i > 0) {
                    assertTrue(NotificationSettings.enabled(activity, key));
                    clickChoice(R.string.notifications_keep, false);
                    assertTrue(NotificationSettings.enabled(activity, key));
                    clickChoice(title, true);
                    clickChoice(R.string.notifications_disable, false);
                }
                assertFalse(NotificationSettings.enabled(activity, key));
                assertNotificationCount(2);
                clickChoice(title, false);
                assertTrue(NotificationSettings.enabled(activity, key));
                assertNotificationCount(3);
            }
        } finally {
            android.content.SharedPreferences.Editor restore = prefs.edit();
            for (String key : keys) {
                if (original.containsKey(key)) restore.putBoolean(key, (Boolean) original.get(key));
                else restore.remove(key);
            }
            assertTrue(restore.commit());
        }
    }

    public void testAttachmentChoicesSurviveParentTogglesAndCancel() throws Exception {
        if (Build.VERSION.SDK_INT < 29) return;
        int original = BackupOptions.attachmentMask(activity);
        onMain(() -> {
            ArrayList<View> matches = new ArrayList<>();
            activity.getWindow().getDecorView().findViewsWithText(matches,
                    activity.getString(R.string.scope_title), View.FIND_VIEWS_WITH_TEXT);
            View row = matches.get(0);
            while (!row.isClickable()) row = (View) row.getParent();
            assertTrue(row.performClick());
        });
        if (!BackupOptions.includeSms(activity)) clickChoice(R.string.scope_sms_short, false);
        if (!BackupOptions.includeAttachments(activity)) clickChoice(R.string.scope_attachments, false);
        int types = BackupOptions.attachmentTypes(activity);
        if (types == 0) types = AttachmentFilter.ALL;
        if ((types & AttachmentFilter.IMAGES) == 0) clickChoice(R.string.scope_images, false);
        if ((types & AttachmentFilter.VIDEOS) != 0) clickChoice(R.string.scope_videos, true);
        int count = Integer.bitCount((types | AttachmentFilter.IMAGES) & ~AttachmentFilter.VIDEOS);
        String partial = activity.getString(R.string.scope_attachments_partial,
                activity.getString(R.string.scope_attachments), count);
        assertLiveDialogText(partial);
        clickChoice(R.string.scope_attachments, true);
        clickChoice(R.string.scope_attachments, false);
        clickChoice(R.string.scope_sms_short, true);
        clickChoice(R.string.scope_restricted_short, false);
        assertLiveDialogText(activity.getString(R.string.restricted_scope_warning));
        assertLiveDialogText(partial);
        clickChoice(R.string.scope_videos, false);
        clickChoice(R.string.action_cancel, false);
        assertEquals(original, BackupOptions.attachmentMask(activity));
    }

    @android.annotation.TargetApi(29)
    private void assertLiveDialogText(String text) throws Exception {
        onMain(() -> {
            ArrayList<View> matches = new ArrayList<>();
            for (View root : WindowInspector.getGlobalWindowViews()) {
                if (root.isShown() && root != activity.getWindow().getDecorView()) {
                    root.findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT);
                }
            }
            assertEquals(text, 1, matches.size());
            View view = matches.get(0);
            assertTrue(view.isShown());
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, view.getAccessibilityLiveRegion());
        });
    }

    private void assertNotificationCount(int count) throws Exception {
        onMain(() -> {
            ArrayList<View> matches = new ArrayList<>();
            activity.findViewById(R.id.dashboard_notifications).findViewsWithText(matches,
                    activity.getString(R.string.notifications_enabled_count, count, 3), View.FIND_VIEWS_WITH_TEXT);
            assertEquals(1, matches.size());
        });
    }

    @android.annotation.TargetApi(29)
    private void clickChoice(int label, boolean checked) throws Exception {
        instrumentation.waitForIdleSync();
        onMain(() -> {
            for (View root : WindowInspector.getGlobalWindowViews()) {
                if (!root.isShown() || root == activity.getWindow().getDecorView()) continue;
                ArrayList<View> matches = new ArrayList<>();
                root.findViewsWithText(matches, activity.getString(label), View.FIND_VIEWS_WITH_TEXT);
                for (View view : matches) {
                    if (view instanceof CompoundButton) {
                        assertTrue(view.isEnabled());
                        assertEquals(checked, ((CompoundButton) view).isChecked());
                    }
                    else if (!(view instanceof Button)) continue;
                    view.performClick();
                    return;
                }
            }
            fail("Missing dialog control: " + activity.getString(label));
        });
        instrumentation.waitForIdleSync();
    }

    public void testAboutButtonOpensAboutActivity() throws Exception {
        Instrumentation.ActivityMonitor monitor =
                instrumentation.addMonitor(AboutActivity.class.getName(), null, false);
        Activity about = null;
        try {
            click(R.id.dashboard_about);
            about = monitor.waitForActivityWithTimeout(5_000);
            assertTrue("About should open AboutActivity", about instanceof AboutActivity);
        } finally {
            instrumentation.removeMonitor(monitor);
            if (about != null) instrumentation.runOnMainSync(about::finish);
        }
    }

    private Button assertDockButton(View dock, int viewId, int labelId) {
        String label = activity.getString(labelId);
        View view = dock.findViewById(viewId);
        assertTrue(label + " should be a native Button in the dock", view instanceof Button);
        Button button = (Button) view;
        assertTrue(label + " should be visible", button.isShown());
        assertEquals(label, button.getText().toString());
        Drawable[] drawables = button.getCompoundDrawables();
        assertNotNull(label + " should have a compound drawable above the text", drawables[1]);
        int padding = Math.round(8 * button.getResources().getDisplayMetrics().density);
        assertTrue(button.getPaddingTop() >= padding && button.getPaddingBottom() >= padding);
        assertTrue(label + " icon and text must fit", button.getHeight() >= button.getCompoundPaddingTop()
                + button.getLayout().getHeight() + button.getCompoundPaddingBottom());
        assertTrue(label + " should have no compound drawable beside or below the text",
                drawables[0] == null && drawables[2] == null && drawables[3] == null);
        int minTouchWidth = Math.round(48 * button.getResources().getDisplayMetrics().density);
        assertTrue(label + " should have a touch target at least 48dp wide", button.getWidth() >= minTouchWidth);
        return button;
    }

    private void awaitDisplayMenu(UiAutomation automation) {
        String title = activity.getString(R.string.display_title);
        String theme = activity.getString(R.string.display_theme);
        long deadline = SystemClock.elapsedRealtime() + 5_000;
        do {
            AccessibilityNodeInfo root = automation.getRootInActiveWindow();
            if (root != null) {
                try {
                    if (TextUtils.equals(activity.getPackageName(), root.getPackageName())
                            && hasText(root, title) && hasText(root, theme)) return;
                } finally {
                    root.recycle();
                }
            }
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        fail("Display should open the settings menu with the Theme row");
    }

    private static boolean hasText(AccessibilityNodeInfo root, String text) {
        boolean found = false;
        for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(text)) {
            found |= TextUtils.equals(text, node.getText());
            node.recycle();
        }
        return found;
    }

    private void click(int viewId) throws Exception {
        onMain(() -> {
            View view = activity.findViewById(viewId);
            assertNotNull(view);
            assertTrue("Dock action should be clickable and enabled", view.isClickable() && view.isEnabled());
            assertTrue("Dock action should handle clicks", view.performClick());
        });
    }

    private void onMain(Runnable work) throws Exception {
        FutureTask<Void> result = new FutureTask<>(work, null);
        instrumentation.runOnMainSync(result);
        result.get();
    }
}
