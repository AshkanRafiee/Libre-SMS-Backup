package com.ashkanrafiee.libresmsbackup;

import android.Manifest;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;

import androidx.test.platform.app.InstrumentationRegistry;

import java.util.concurrent.FutureTask;

import junit.framework.TestCase;

public class CompactScreensTest extends TestCase {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();

    public void testDashboardFitsPortraitAndScrollsInShortWindow() throws Exception {
        Context context = instrumentation.getTargetContext();
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            instrumentation.getUiAutomation().grantRuntimePermission(
                    context.getPackageName(), Manifest.permission.POST_NOTIFICATIONS);
        }
        assertPortraitAndShortLayouts(MainActivity.class, R.id.dashboard_scroll, 880);
    }

    public void testAboutFitsPortraitAndScrollsInShortWindow() throws Exception {
        assertPortraitAndShortLayouts(AboutActivity.class, R.id.about_scroll, 940);
    }

    private void assertPortraitAndShortLayouts(Class<? extends Activity> screen, int scrollId, int portraitHeightDp)
            throws Exception {
        Activity activity = instrumentation.startActivitySync(new Intent(instrumentation.getTargetContext(), screen)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            instrumentation.waitForIdleSync();
            FutureTask<Void> check = new FutureTask<>(() -> {
                ViewGroup content = activity.findViewById(android.R.id.content);
                View root = content.getChildAt(0);
                ScrollView scroll = activity.findViewById(scrollId);
                assertNotNull(scroll);
                assertNotNull(scroll.getChildAt(0));
                Configuration config = root.getResources().getConfiguration();
                if (config.fontScale <= 1f && "en".equals(config.getLocales().get(0).getLanguage())) {
                    assertViewport(root, scroll, 400, portraitHeightDp, false);
                }
                assertViewport(root, scroll, 320, 400, true);
            }, null);
            instrumentation.runOnMainSync(check);
            check.get();
        } finally {
            instrumentation.runOnMainSync(activity::finish);
        }
    }

    private static void assertViewport(View root, ScrollView scroll, int widthDp, int heightDp,
            boolean expectOverflow) {
        // Resize only the attached app content so its padding and system insets still take up space.
        float density = root.getResources().getDisplayMetrics().density;
        int width = Math.round(widthDp * density);
        int height = Math.round(heightDp * density);
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, width, height);

        View body = scroll.getChildAt(0);
        ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) body.getLayoutParams();
        int bodyHeight = body.getMeasuredHeight() + margins.topMargin + margins.bottomMargin;
        int viewportHeight = scroll.getHeight() - scroll.getPaddingTop() - scroll.getPaddingBottom();
        String size = widthDp + "×" + heightDp + " dp (body " + bodyHeight
                + " px, viewport " + viewportHeight + " px)";
        assertTrue("ScrollView must have a usable viewport at " + size, viewportHeight > 0);
        assertEquals("Vertical overflow at " + size, expectOverflow, bodyHeight > viewportHeight);

        scroll.scrollTo(0, 0);
        scroll.scrollTo(0, bodyHeight);
        assertEquals("ScrollView can move at " + size, expectOverflow, scroll.getScrollY() > 0);
    }
}
