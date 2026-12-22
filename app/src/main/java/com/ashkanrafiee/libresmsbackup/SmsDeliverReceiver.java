package com.ashkanrafiee.libresmsbackup;

import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.provider.Telephony;
import android.telephony.SmsMessage;

/**
 * Minimal SMS-delivery endpoint required while the app is temporarily the SMS role holder.
 * It keeps an incoming SMS in the system inbox instead of silently dropping it.
 */
public final class SmsDeliverReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, android.content.Intent intent) {
        if (intent == null || !Telephony.Sms.Intents.SMS_DELIVER_ACTION.equals(intent.getAction())) return;
        try {
            deliver(context, Telephony.Sms.Intents.getMessagesFromIntent(intent));
        } catch (RuntimeException ignored) {
            // Malformed PDUs or an unavailable inbox must not crash an active restore.
        }
    }

    private static void deliver(Context context, SmsMessage[] messages) {
        if (messages == null || messages.length == 0) return;

        StringBuilder body = new StringBuilder();
        SmsMessage first = null;
        for (SmsMessage message : messages) {
            if (message == null) continue;
            if (first == null) first = message;
            String part = message.getMessageBody();
            if (part != null) body.append(part);
        }
        if (first == null) return;
        String address = first.getDisplayOriginatingAddress();
        ContentValues values = new ContentValues();
        if (address != null) values.put("address", address);
        values.put("date", first.getTimestampMillis());
        values.put("body", body.toString());
        values.put("read", 0);
        values.put("seen", 0);
        values.put("type", Telephony.Sms.MESSAGE_TYPE_INBOX);
        context.getContentResolver().insert(Telephony.Sms.Inbox.CONTENT_URI, values);
    }
}
