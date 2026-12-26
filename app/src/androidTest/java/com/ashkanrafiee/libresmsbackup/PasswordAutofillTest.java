package com.ashkanrafiee.libresmsbackup;

import android.app.Instrumentation;
import android.content.Context;
import android.text.InputType;
import android.view.View;
import android.view.autofill.AutofillValue;
import android.widget.EditText;

import androidx.test.platform.app.InstrumentationRegistry;

import java.util.Arrays;
import java.util.concurrent.FutureTask;

import junit.framework.TestCase;

public class PasswordAutofillTest extends TestCase {
    public void testSetupConfirmationAndRestoreFields() throws Exception {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        FutureTask<Void> check = new FutureTask<>(() -> {
            Context context = instrumentation.getTargetContext();
            checkField(MainActivity.passwordField(context, R.string.password_hint, true), "newPassword");
            checkField(MainActivity.passwordField(context, R.string.password_repeat_hint, true), "newPassword");
            checkField(MainActivity.passwordField(context, R.string.password_hint, false), "password");
            return null;
        });
        instrumentation.runOnMainSync(check);
        check.get();
    }

    private static void checkField(EditText field, String hint) {
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_YES, field.getImportantForAutofill());
        // Android may supply additional hints for password fields.
        assertTrue(Arrays.asList(field.getAutofillHints()).contains(hint));
        assertFalse(field.isSaveEnabled());
        assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD, field.getInputType() & InputType.TYPE_MASK_VARIATION);
        field.autofill(AutofillValue.forText("test value"));
        assertEquals("test value", field.getText().toString());
    }
}
