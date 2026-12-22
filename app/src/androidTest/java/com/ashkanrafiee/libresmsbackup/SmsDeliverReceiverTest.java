package com.ashkanrafiee.libresmsbackup;

import android.content.ContentResolver;
import android.content.ContextWrapper;
import android.content.Intent;
import android.provider.Telephony;

import junit.framework.TestCase;

public class SmsDeliverReceiverTest extends TestCase {
    public void testBadPdusAndUnavailableInboxDoNotCrashDelivery() {
        SmsDeliverReceiver receiver = new SmsDeliverReceiver();
        int[] attempts = {0};
        ContextWrapper context = new ContextWrapper(null) {
            @Override public ContentResolver getContentResolver() {
                attempts[0]++;
                throw new IllegalStateException("inbox unavailable");
            }
        };
        Intent intent = new Intent(Telephony.Sms.Intents.SMS_DELIVER_ACTION).putExtra("format", "3gpp");
        receiver.onReceive(context, null);
        receiver.onReceive(context, intent);
        receiver.onReceive(context, intent.putExtra("pdus", new Object[]{"bad"}));
        receiver.onReceive(context, intent.putExtra("pdus", new Object[]{new byte[0]}));
        assertEquals(0, attempts[0]);

        // GSM SMS-DELIVER from +1234, one septet 'A'.
        byte[] pdu = {0, 4, 4, (byte) 0x91, 0x21, 0x43, 0, 0, 0x42, 0x10, 0x10, 0, 0, 0, 0, 1, 0x41};
        receiver.onReceive(context, intent.putExtra("pdus", new Object[]{pdu}));
        assertEquals(1, attempts[0]);
    }
}
