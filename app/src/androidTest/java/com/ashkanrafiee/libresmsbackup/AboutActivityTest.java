package com.ashkanrafiee.libresmsbackup;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.LocaleList;
import android.text.BidiFormatter;
import android.text.TextDirectionHeuristics;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.TextView;

import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleCallback;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import junit.framework.TestCase;

public class AboutActivityTest extends TestCase {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private final SharedPreferences display = context.getSharedPreferences("display", Context.MODE_PRIVATE);

    private AboutActivity activity;
    private String previousLanguage;
    private LocaleList previousLocales;

    @Override protected void setUp() {
        previousLanguage = display.getString("language", null);
        previousLocales = LocaleList.getAdjustedDefault();
    }

    @Override protected void tearDown() throws Exception {
        try {
            finishActivity();
        } finally {
            display.edit().putString("language", previousLanguage).commit();
            LocaleList.setDefault(previousLocales);
        }
    }

    public void testHeroShowsPackagedReleaseNotesInEnglishAndPersian() throws Exception {
        String english = showReleaseNotes("en");
        finishActivity();
        String persian = showReleaseNotes("fa");

        assertTrue("English release notes should contain English prose", english.matches("(?s).*[a-zA-Z].*"));
        assertTrue("Persian release notes must not fall back to English",
                persian.codePoints().anyMatch(codePoint -> Character.isLetter(codePoint)
                        && Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.ARABIC));
        assertFalse("Persian notes must differ from English", english.equals(persian));

        Configuration french = new Configuration(context.getResources().getConfiguration());
        french.setLocale(Locale.FRENCH);
        assertEquals("Locales without translated notes should use English", english,
                readReleaseNotes(context.createConfigurationContext(french).getResources()));
    }

    public void testReportActionPreservesDiagnosticsConsentChoices() throws Exception {
        launchAbout("en");
        List<Intent> outgoing = new ArrayList<>();
        Instrumentation.ActivityMonitor monitor = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                outgoing.add(intent);
                return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        instrumentation.addMonitor(monitor);
        try {
            AlertDialog consent = onMain(() -> {
                AlertDialog dialog = openAction(R.id.about_report_issue, R.string.about_report_issue_label);
                assertDialogText(dialog, activity.getString(R.string.report_issue_title));
                assertDialogText(dialog, activity.getString(R.string.report_issue_consent_message));
                assertButtonLabel(dialog, AlertDialog.BUTTON_POSITIVE, R.string.report_issue_with_diagnostics);
                assertButtonLabel(dialog, AlertDialog.BUTTON_NEUTRAL, R.string.report_issue_without_diagnostics);
                assertButtonLabel(dialog, AlertDialog.BUTTON_NEGATIVE, R.string.action_cancel);
                assertTrue(dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick());
                return dialog;
            });
            assertFalse("Cancel should close the consent dialog", onMain(consent::isShowing));
            assertTrue("Cancel must not share a report", outgoing.isEmpty());

            String template = activity.getString(R.string.report_issue_body);
            assertEquals(template, reportBody(chooseReportOption(AlertDialog.BUTTON_NEUTRAL, outgoing)));
            String withDiagnostics = reportBody(chooseReportOption(AlertDialog.BUTTON_POSITIVE, outgoing));
            assertTrue(withDiagnostics.startsWith(template + "\n\n"));
            assertTrue(withDiagnostics.contains("app_version=" + BuildConfig.VERSION_NAME));
        } finally {
            instrumentation.removeMonitor(monitor);
        }
    }

    public void testDestroyingAboutDismissesOpenDialog() throws Exception {
        launchAbout("en");
        AlertDialog dialog = onMain(() -> openAction(R.id.about_hero, R.string.about_whats_new_hint));

        finishActivity();

        assertFalse("The dialog should be dismissed when About is destroyed",
                 onMain(dialog::isShowing));
    }

    private Intent chooseReportOption(int button, List<Intent> outgoing) throws Exception {
        onMain(() -> {
            AlertDialog dialog = openAction(R.id.about_report_issue, R.string.about_report_issue_label);
            assertTrue(dialog.getButton(button).performClick());
            return null;
        });
        return onMain(() -> {
            assertEquals(1, outgoing.size());
            return outgoing.remove(0);
        });
    }

    @SuppressWarnings("deprecation") // The typed Parcelable getter starts at API 33.
    private static String reportBody(Intent chooser) {
        assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
        Intent share = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
        assertNotNull(share);
        assertEquals(Intent.ACTION_SEND, share.getAction());
        return share.getStringExtra(Intent.EXTRA_TEXT);
    }

    private String showReleaseNotes(String language) throws Exception {
        launchAbout(language);
        return onMain(() -> {
            Resources resources = activity.getResources();
            assertEquals(language, resources.getConfiguration().getLocales().get(0).getLanguage());
            String expectedNotes = readReleaseNotes(resources);
            assertFalse("Packaged release notes should not be empty", expectedNotes.isEmpty());
            AlertDialog dialog = openAction(R.id.about_hero, R.string.about_whats_new_hint);
            boolean rtl = resources.getConfiguration().getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            String version = BidiFormatter.getInstance(rtl).unicodeWrap(
                    BuildConfig.VERSION_NAME, TextDirectionHeuristics.LTR);
            String title = activity.getString(R.string.about_whats_new_in_version, version);
            assertDialogText(dialog, title);
            assertDialogText(dialog, expectedNotes);
            return expectedNotes;
        });
    }

    private AlertDialog openAction(int viewId, int labelId) throws Exception {
        View action = activity.findViewById(viewId);
        assertNotNull(action);
        AccessibilityNodeInfo node = action.createAccessibilityNodeInfo();
        try {
            String label = activity.getString(labelId);
            assertTrue("The action should expose its label to accessibility services",
                    contains(node.getContentDescription(), label) || contains(node.getText(), label));
            assertTrue("The action should be focusable", node.isFocusable());
            assertTrue("The action should be enabled", node.isEnabled());
            assertTrue("The action should expose a click action",
                    node.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK));
        } finally {
            node.recycle();
        }
        assertTrue("Accessibility click should activate the action",
                action.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null));
        AlertDialog dialog = activeDialog();
        assertNotNull(dialog);
        assertTrue(dialog.isShowing());
        return dialog;
    }

    private AlertDialog activeDialog() throws Exception {
        Field field = AboutActivity.class.getDeclaredField("activeDialog");
        field.setAccessible(true);
        return (AlertDialog) field.get(activity);
    }

    private static boolean contains(CharSequence text, String expected) {
        return text != null && text.toString().contains(expected);
    }

    private static void assertDialogText(AlertDialog dialog, String text) {
        assertTrue("Missing dialog text: " + text, hasText(dialog.getWindow().getDecorView(), text));
    }

    private static boolean hasText(View view, String text) {
        if (view instanceof TextView && text.equals(((TextView) view).getText().toString().trim())) {
            return true;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (hasText(group.getChildAt(i), text)) return true;
            }
        }
        return false;
    }

    private void assertButtonLabel(AlertDialog dialog, int buttonId, int labelId) {
        Button button = dialog.getButton(buttonId);
        assertNotNull(button);
        assertTrue(button.isShown());
        assertTrue(button.isEnabled());
        assertEquals(activity.getString(labelId), button.getText().toString());
    }

    private static String readReleaseNotes(Resources resources) throws IOException {
        try (InputStream input = resources.openRawResource(R.raw.release_notes);
             ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8).trim();
        }
    }

    private void launchAbout(String language) {
        LocaleHelper.setLanguage(context, language);
        activity = (AboutActivity) instrumentation.startActivitySync(
                new Intent(context, AboutActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void finishActivity() throws InterruptedException {
        AboutActivity closing = activity;
        if (closing == null) return;

        CountDownLatch destroyed = new CountDownLatch(1);
        ActivityLifecycleCallback callback = (candidate, stage) -> {
            if (candidate == closing && stage == Stage.DESTROYED) destroyed.countDown();
        };
        instrumentation.runOnMainSync(() -> {
            if (closing.isDestroyed()) {
                destroyed.countDown();
            } else {
                ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(callback);
                closing.finish();
            }
        });
        try {
            assertTrue("AboutActivity did not finish", destroyed.await(10, TimeUnit.SECONDS));
            activity = null;
        } finally {
            instrumentation.runOnMainSync(
                    () -> ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(callback));
        }
    }

    private <T> T onMain(Callable<T> work) throws Exception {
        FutureTask<T> result = new FutureTask<>(work);
        instrumentation.runOnMainSync(result);
        return result.get();
    }
}
