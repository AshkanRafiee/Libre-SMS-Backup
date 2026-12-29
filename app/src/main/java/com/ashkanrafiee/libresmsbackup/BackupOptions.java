package com.ashkanrafiee.libresmsbackup;

import android.content.Context;

import com.ashkanrafiee.libresmsbackup.archive.AttachmentFilter;

import java.util.Map;

/** Persisted scope and privacy choices used by manual and scheduled backups. */
final class BackupOptions {
    private static final String PREFS = "backup_options";
    private static final String SMS = "include_sms";
    private static final String ATTACHMENTS = "include_attachments";
    private static final String TYPES = "attachment_types";
    private static final String CALLS = "include_calls";
    private static final String RESTRICTED_MESSAGES = "include_restricted_messages";
    private static final String ENCRYPTED = "encrypted";

    final boolean sms, calls, restricted, encrypted;
    final int attachmentMask;

    // Read one generation of preferences even if saveScope runs during startup.
    static BackupOptions snapshot(Context context) {
        return new BackupOptions(prefs(context).getAll());
    }

    private BackupOptions(Map<String, ?> values) {
        sms = !values.containsKey(SMS) || (boolean) values.get(SMS);
        calls = !values.containsKey(CALLS) || (boolean) values.get(CALLS);
        restricted = values.containsKey(RESTRICTED_MESSAGES) && (boolean) values.get(RESTRICTED_MESSAGES);
        encrypted = values.containsKey(ENCRYPTED) && (boolean) values.get(ENCRYPTED);
        boolean attachments = !values.containsKey(ATTACHMENTS) || (boolean) values.get(ATTACHMENTS);
        int types = values.containsKey(TYPES) ? (int) values.get(TYPES) : AttachmentFilter.ALL;
        attachmentMask = sms && attachments ? types & AttachmentFilter.ALL : 0;
    }

    static boolean includeSms(Context context) { return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(SMS, true); }
    static boolean includeCalls(Context context) { return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(CALLS, true); }
    static boolean includeAttachments(Context context) {
        return prefs(context).getBoolean(ATTACHMENTS, true);
    }
    static int attachmentTypes(Context context) {
        return prefs(context).getInt(TYPES, AttachmentFilter.ALL) & AttachmentFilter.ALL;
    }
    static int attachmentMask(Context context) {
        return snapshot(context).attachmentMask;
    }
    static boolean includeRestrictedMessages(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(RESTRICTED_MESSAGES, false);
    }
    // Encryption is opt-in. A fresh install must not claim to protect an archive
    // until the user enables it and chooses a password.
    static boolean encrypted(Context context) { return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENCRYPTED, false); }

    static void setIncludeSms(Context context, boolean value) { prefs(context).edit().putBoolean(SMS, value).apply(); }
    static void setIncludeCalls(Context context, boolean value) { prefs(context).edit().putBoolean(CALLS, value).apply(); }
    static void setIncludeRestrictedMessages(Context context, boolean value) {
        prefs(context).edit().putBoolean(RESTRICTED_MESSAGES, value).apply();
        updateSchedule(context, value);
    }
    static void saveScope(Context context, boolean messages, boolean calls, boolean restricted,
                          boolean attachments, int types) {
        prefs(context).edit().putBoolean(SMS, messages || restricted).putBoolean(CALLS, calls)
                .putBoolean(RESTRICTED_MESSAGES, restricted).putBoolean(ATTACHMENTS, attachments)
                .putInt(TYPES, types & AttachmentFilter.ALL).apply();
        updateSchedule(context, restricted);
    }
    private static void updateSchedule(Context context, boolean restricted) {
        if (restricted) ScheduleManager.pauseForRestrictedMessages(context);
        else ScheduleManager.restoreAfterRestrictedMessages(context);
    }
    static void setEncrypted(Context context, boolean value) { prefs(context).edit().putBoolean(ENCRYPTED, value).apply(); }

    private static android.content.SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
