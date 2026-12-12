package com.ashkanrafiee.libresmsbackup;

import android.Manifest;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.ScrollView;

import androidx.test.platform.app.InstrumentationRegistry;

import java.util.concurrent.FutureTask;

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
            assertDockButton(dock, R.id.dashboard_display, R.string.footer_display);
            assertDockButton(dock, R.id.dashboard_about, R.string.footer_about);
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

    private void assertDockButton(View dock, int viewId, int labelId) {
        String label = activity.getString(labelId);
        View view = dock.findViewById(viewId);
        assertTrue(label + " should be a native Button in the dock", view instanceof Button);
        Button button = (Button) view;
        assertTrue(label + " should be visible", button.isShown());
        assertEquals(label, button.getText().toString());
        assertNotNull(label + " should have a compound drawable above the text", button.getCompoundDrawables()[1]);
        int minTouchSize = Math.round(48 * button.getResources().getDisplayMetrics().density);
        assertTrue(label + " should have a touch target of at least 48dp in both directions",
                button.getHeight() >= minTouchSize && button.getWidth() >= minTouchSize);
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
