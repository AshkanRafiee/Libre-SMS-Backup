package com.ashkanrafiee.libresmsbackup.data;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CallLog;
import android.provider.Telephony;
import android.util.Base64;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.LruCache;

import com.ashkanrafiee.libresmsbackup.archive.ArchiveFormat;
import com.ashkanrafiee.libresmsbackup.archive.AttachmentFilter;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Restores an already authenticated archive without parsing the complete payload into memory. */
public final class RestoreEngine {
    private static final String[] SMS_KEY_COLUMNS = {"address", "date", "type", "body"};
    private static final String[] CALL_KEY_COLUMNS = {"number", "date", "duration", "type"};
    private static final String[] MMS_KEY_COLUMNS = {Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX,
            Telephony.Mms.SUBJECT, Telephony.Mms.CONTENT_TYPE, Telephony.Mms.MESSAGE_ID, Telephony.Mms.TRANSACTION_ID,
            Telephony.Mms.MESSAGE_TYPE, Telephony.Mms.SUBJECT_CHARSET, Telephony.Mms.CONTENT_LOCATION};
    // MMS PDU address types (WAP-209-MMSEncapsulation).
    private static final int MMS_FROM = 137;
    private static final int MMS_TO = 151;
    private static final int MMS_CC = 130;
    private static final int SMS_INDEX = 1;
    private static final int CALL_INDEX = 2;
    private static final int MMS_INDEX = 3;
    private static final int MMS_CANDIDATES_LOADED = 4;
    private static final int MMS_HEADER_INDEX = 5;
    private static final int UNDATED_RCS_INDEX = 6;
    private static final OutputStream DIGEST_SINK = new OutputStream() {
        @Override public void write(int value) { }
        @Override public void write(byte[] bytes, int offset, int length) { }
    };

    public interface ProgressListener {
        /** Completed includes duplicates and failures; restored counts successful insertions. */
        void onProgress(int completed, int total, int restored);
    }

    private RestoreEngine() {}

    public static ArchiveSummary inspect(File plaintext) throws IOException {
        try (FileInputStream input = new FileInputStream(plaintext)) {
            return inspect(input.getChannel());
        }
    }

    public static ArchiveSummary inspect(FileChannel plaintext) throws IOException {
        ArchiveSummary result = new ArchiveSummary();
        long schema = -1;
        try (JsonReader reader = openJson(plaintext)) {
            Set<String> sections = new HashSet<>();
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if (("schema".equals(name) || "sms".equals(name) || "calls".equals(name)
                        || "mms".equals(name) || "rcs".equals(name)) && !sections.add(name)) {
                    throw new IOException("duplicate backup section");
                }
                if ("schema".equals(name)) schema = readLong(reader);
                else if ("sms".equals(name)) result.smsCount = countRecords(reader, result, true);
                else if ("calls".equals(name)) result.callsCount = countRecords(reader, result, false);
                else if ("mms".equals(name)) result.mmsCount = inspectMmsSection(reader, plaintext);
                else if ("rcs".equals(name)) result.rcsCount = inspectRcsSection(reader, plaintext);
                else reader.skipValue();
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("unexpected data after backup payload");
        } catch (IllegalStateException | IllegalArgumentException malformed) {
            throw new IOException("invalid backup payload structure");
        }
        if (schema != ArchiveFormat.PAYLOAD_SCHEMA)
            throw new IOException("unsupported backup payload version");
        if ((long) result.smsCount + result.callsCount + result.mmsCount + result.rcsCount > Integer.MAX_VALUE)
            throw new IOException("too many records to restore");
        return result;
    }

    private static JsonReader openJson(FileChannel plaintext) throws IOException {
        InputStream input = AttachmentJsonInput.openRange(plaintext, 0, plaintext.size());
        return new JsonReader(new InputStreamReader(new AttachmentJsonInput(input), StandardCharsets.UTF_8));
    }

    public static RestoreSummary restore(Context context, File plaintext) throws Exception {
        return restore(context, plaintext, true, true);
    }

    public static RestoreSummary restore(Context context, File plaintext,
            boolean includeSms, boolean includeCalls) throws Exception {
        return restore(context, plaintext, includeSms, includeCalls, includeSms, includeSms);
    }

    public static RestoreSummary restore(Context context, File plaintext,
            boolean includeSms, boolean includeCalls, boolean includeMms, boolean includeRcs) throws Exception {
        return restore(context, plaintext, includeSms, includeCalls, includeMms, includeRcs, null);
    }

    public static RestoreSummary restore(Context context, File plaintext,
            boolean includeSms, boolean includeCalls, boolean includeMms, boolean includeRcs,
            ArchiveSummary preview) throws Exception {
        return restore(context, plaintext, includeSms, includeCalls, includeMms, includeRcs, preview, null);
    }

    public static RestoreSummary restore(Context context, File plaintext,
            boolean includeSms, boolean includeCalls, boolean includeMms, boolean includeRcs,
            ArchiveSummary preview, ProgressListener listener) throws Exception {
        try (FileInputStream input = new FileInputStream(plaintext)) {
            return restore(context, input.getChannel(), includeSms, includeCalls, includeMms, includeRcs,
                    preview, listener);
        }
    }

    /** Reads the authenticated payload without closing or changing the position of the caller's channel. */
    public static RestoreSummary restore(Context context, FileChannel plaintext,
            boolean includeSms, boolean includeCalls, boolean includeMms, boolean includeRcs,
            ArchiveSummary preview, ProgressListener listener) throws Exception {
        if (preview == null) preview = inspect(plaintext);
        try (JsonReader reader = openJson(plaintext); RestoreIndex index = new RestoreIndex(context)) {
            return restore(context, reader, plaintext, index, includeSms, includeCalls, includeMms, includeRcs,
                    preview, listener);
        }
    }

    private static RestoreSummary restore(Context context, JsonReader reader, FileChannel plaintext, RestoreIndex index,
            boolean includeSms, boolean includeCalls, boolean includeMms, boolean includeRcs,
            ArchiveSummary preview, ProgressListener listener) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        boolean hasRcs = includeRcs && preview.rcsCount > 0;
        boolean seedComplete = false;
        index.beginSeed();
        boolean mmsProviderAvailable = true;
        try {
            if ((includeSms && preview.smsCount > 0) || hasRcs)
                seedExistingKeys(index, SMS_INDEX, resolver, Telephony.Sms.CONTENT_URI,
                    SMS_KEY_COLUMNS, hasRcs ? Long.MIN_VALUE : preview.smsMinDate,
                    hasRcs ? Long.MAX_VALUE : preview.smsMaxDate);
            if (includeCalls && preview.callsCount > 0)
                seedExistingKeys(index, CALL_INDEX, resolver, CallLog.Calls.CONTENT_URI,
                    CALL_KEY_COLUMNS, preview.callsMinDate, preview.callsMaxDate);
            if (includeMms && preview.mmsCount > 0) {
                try {
                    seedExistingMmsKeys(index, resolver);
                } catch (IOException unavailable) {
                    mmsProviderAvailable = false;
                }
            }
            seedComplete = true;
        } finally {
            index.endSeed(seedComplete);
        }
        LruCache<String, Long> threadIds = new LruCache<>(256);
        int total = (includeSms ? preview.smsCount : 0) + (includeCalls ? preview.callsCount : 0)
                + (includeMms ? preview.mmsCount : 0) + (includeRcs ? preview.rcsCount : 0);
        RestoreSummary result = new RestoreSummary();
        reportProgress(listener, result, total);
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("sms".equals(name)) {
                if (includeSms) restoreArray(reader, resolver, Telephony.Sms.CONTENT_URI, true, index, result,
                        threadIds, listener, total);
                else reader.skipValue();
            } else if ("calls".equals(name)) {
                if (includeCalls) restoreArray(reader, resolver, CallLog.Calls.CONTENT_URI, false, index, result,
                        null, listener, total);
                else reader.skipValue();
            } else if ("mms".equals(name)) {
                if (includeMms) restoreMmsSection(context, reader, plaintext, index, result, mmsProviderAvailable,
                        listener, total);
                else reader.skipValue();
            } else if ("rcs".equals(name)) {
                if (includeRcs) restoreRcsSection(reader, resolver, index, result,
                        threadIds, listener, total);
                else reader.skipValue();
            } else {
                reader.skipValue();
            }
        }
        reader.endObject();
        return result;
    }

    private static int countRecords(JsonReader reader, ArchiveSummary summary, boolean sms) throws IOException {
        int count = 0;
        reader.beginArray();
        while (reader.hasNext()) {
            Long date = inspectRecord(reader, sms ? RowKind.SMS : RowKind.CALL);
            if (date != null) {
                if (sms) {
                    summary.smsMinDate = Math.min(summary.smsMinDate, date);
                    summary.smsMaxDate = Math.max(summary.smsMaxDate, date);
                } else {
                    summary.callsMinDate = Math.min(summary.callsMinDate, date);
                    summary.callsMaxDate = Math.max(summary.callsMaxDate, date);
                }
            }
            if (count == Integer.MAX_VALUE) throw new IOException("too many records to restore");
            count++;
        }
        reader.endArray();
        return count;
    }

    private static Long inspectRecord(JsonReader reader, RowKind kind) throws IOException {
        Long date = null;
        Set<String> columns = new HashSet<>();
        reader.beginObject();
        while (reader.hasNext()) {
            String name = normalizedColumnName(reader.nextName());
            JsonToken token = reader.peek();
            if (name == null || isNonPortableColumn(name) || (kind == RowKind.SMS && !isRestorableSmsColumn(name))) {
                reader.skipValue();
                continue;
            }
            if (!columns.add(name)) throw new IOException("duplicate backup column");
            if (token == JsonToken.NULL) reader.nextNull();
            else if (kind.isInteger(name)) {
                Long value = kind.integer(name, reader.nextString());
                if ("date".equals(name)) date = value;
            } else if (token == JsonToken.BEGIN_OBJECT) {
                // Match the importer's provider-blob handling without keeping the rest of the row.
                ContentValues blob = new ContentValues(1);
                readEncodedValue(reader, blob, name);
            } else if (token == JsonToken.NUMBER) {
                finiteDouble(reader.nextString());
            } else if (token == JsonToken.STRING) {
                reader.skipValue();
            } else {
                throw new IOException("invalid backup row value");
            }
        }
        reader.endObject();
        return date;
    }

    private static int inspectMmsSection(JsonReader reader, FileChannel plaintext) throws IOException {
        int count = 0;
        boolean seenMessages = false;
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("messages".equals(name)) {
                if (seenMessages) throw new IOException("duplicate MMS messages section");
                seenMessages = true;
                reader.beginArray();
                while (reader.hasNext()) {
                    Set<String> fields = new HashSet<>();
                    reader.beginObject();
                    while (reader.hasNext()) {
                        String field = reader.nextName();
                        if (("row".equals(field) || "dateMs".equals(field) || "threadRecipients".equals(field)
                                || "attachmentMask".equals(field) || "parts".equals(field) || "addresses".equals(field)) && !fields.add(field)) {
                            throw new IOException("duplicate MMS message field");
                        }
                        if ("row".equals(field)) inspectRecord(reader, RowKind.MMS);
                        else if ("dateMs".equals(field)) readLong(reader);
                        else if ("attachmentMask".equals(field)) readAttachmentMask(reader);
                        else if ("threadRecipients".equals(field)) readThreadRecipients(reader);
                        else if ("parts".equals(field)) inspectWrappedRecords(reader, plaintext);
                        else if ("addresses".equals(field)) inspectWrappedRecords(reader, null);
                        else reader.skipValue();
                    }
                    reader.endObject();
                    if (count == Integer.MAX_VALUE) throw new IOException("too many records to restore");
                    count++;
                }
                reader.endArray();
            } else reader.skipValue();
        }
        reader.endObject();
        return count;
    }

    private static int inspectRcsSection(JsonReader reader, FileChannel plaintext) throws IOException {
        int count = 0;
        boolean seenChats = false;
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("chats".equals(name)) {
                if (seenChats) throw new IOException("duplicate RCS chats section");
                seenChats = true;
                count = inspectWrappedRecords(reader, null);
            } else if ("files".equals(name)) inspectWrappedRecords(reader, plaintext);
            else reader.skipValue();
        }
        reader.endObject();
        return count;
    }

    private static int inspectWrappedRecords(JsonReader reader, FileChannel attachments) throws IOException {
        int count = 0;
        reader.beginArray();
        while (reader.hasNext()) {
            reader.beginObject();
            boolean seenAttachment = false;
            while (reader.hasNext()) {
                String field = reader.nextName();
                if ("row".equals(field)) inspectRecord(reader, RowKind.PROVIDER);
                else if (attachments != null && "attachmentOmitted".equals(field)) reader.nextBoolean();
                else if (attachments != null && "dataBase64".equals(field)) {
                    if (seenAttachment) throw new IOException("duplicate attachment");
                    seenAttachment = true;
                    try {
                        copyMmsData(attachments, reader.nextString(), DIGEST_SINK);
                    } catch (IllegalArgumentException invalid) {
                        throw new IOException("invalid attachment");
                    }
                } else reader.skipValue();
            }
            reader.endObject();
            if (count == Integer.MAX_VALUE) throw new IOException("too many records to restore");
            count++;
        }
        reader.endArray();
        return count;
    }

    private static void restoreArray(JsonReader reader, ContentResolver resolver, Uri uri,
            boolean sms, RestoreIndex index, RestoreSummary result,
            LruCache<String, Long> threadIds,
            ProgressListener listener, int total) throws IOException {
        MessageDigest digest = keyDigest();
        int scope = sms ? SMS_INDEX : CALL_INDEX;
        reader.beginArray();
        while (reader.hasNext()) {
            ContentValues values = readRecord(reader, sms ? RowKind.SMS : RowKind.CALL);
            if (values.size() == 0) {
                result.failed++;
                reportProgress(listener, result, total);
                continue;
            }
            String key = keyFor(values, sms, digest);
            if (index.contains(scope, key)) {
                result.duplicates++;
                reportProgress(listener, result, total);
                continue;
            }
            boolean inserted;
            try {
                if (sms) {
                    attachThreadId(resolver, values, threadIds);
                }
                inserted = resolver.insert(uri, values) != null;
            } catch (Exception firstFailure) {
                inserted = false;
            }
            if (!inserted) {
                // Providers can reject provider-specific columns on another Android version. A
                // second attempt with the stable columns is safer than dropping the whole record.
                ContentValues minimal = minimalValues(values, sms);
                try {
                    inserted = minimal.size() > 0 && resolver.insert(uri, minimal) != null;
                } catch (Exception ignored) { }
            }
            if (inserted) {
                // Index errors must not re-enter the provider retry and insert a second copy.
                index.add(scope, key);
                if (sms) result.smsAdded++; else result.callsAdded++;
            } else {
                result.failed++;
            }
            reportProgress(listener, result, total);
        }
        reader.endArray();
    }

    private static ContentValues readRecord(JsonReader reader, RowKind kind) throws IOException {
        ContentValues values = new ContentValues();
        reader.beginObject();
        while (reader.hasNext()) {
            String name = normalizedColumnName(reader.nextName());
            if (reader.peek() == JsonToken.NULL) { reader.nextNull(); continue; }
            // Provider IDs and thread IDs are local to a device and must never be restored.
            if (name == null || isNonPortableColumn(name) || (kind == RowKind.SMS && !isRestorableSmsColumn(name))) {
                reader.skipValue();
            } else if (kind.isInteger(name)) {
                Long value = kind.integer(name, reader.nextString());
                if (value != null) values.put(name, value);
            } else if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                readEncodedValue(reader, values, name);
            } else if (reader.peek() == JsonToken.NUMBER) {
                String raw = reader.nextString();
                try { values.put(name, Long.parseLong(raw)); }
                catch (NumberFormatException ignored) { values.put(name, finiteDouble(raw)); }
            } else {
                values.put(name, reader.nextString());
            }
        }
        reader.endObject();
        return values;
    }

    /** Provider values are bound, but some provider implementations append column names to SQL. */
    public static String normalizedColumnName(String name) {
        if (name.isEmpty()) return null;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (i > 0 && c >= '0' && c <= '9')) continue;
            return null;
        }
        return name.toLowerCase(Locale.ROOT);
    }

    private static void readEncodedValue(JsonReader reader, ContentValues values, String name) throws IOException {
        reader.beginObject();
        String encoding = null, data = null;
        while (reader.hasNext()) {
            String child = reader.nextName();
            if ("encoding".equals(child)) encoding = reader.nextString();
            else if ("data".equals(child)) data = reader.nextString();
            else reader.skipValue();
        }
        reader.endObject();
        if ("base64".equals(encoding) && data != null) values.put(name, android.util.Base64.decode(data, android.util.Base64.DEFAULT));
    }

    private static boolean isNonPortableColumn(String name) {
        return "_id".equals(name) || "thread_id".equals(name) || "person".equals(name)
                || "contact_id".equals(name) || "rcsdb_id".equals(name) || "_data".equals(name)
                || "sub_id".equals(name) || "phone_id".equals(name) || "index_on_icc".equals(name)
                || "raw_contact_id".equals(name);
    }

    private static boolean isRestorableSmsColumn(String name) {
        return "address".equals(name) || "date".equals(name) || "date_sent".equals(name)
                || "read".equals(name) || "seen".equals(name) || "type".equals(name)
                || "body".equals(name) || "subject".equals(name) || "service_center".equals(name)
                || "reply_path_present".equals(name) || "locked".equals(name)
                || "status".equals(name) || "error_code".equals(name);
    }

    public enum RowKind {
        SMS, CALL, MMS, PROVIDER;

        private boolean identityField(String name) {
            return ((this == SMS || this == CALL) && ("date".equals(name) || "type".equals(name)))
                    || (this == CALL && "duration".equals(name));
        }

        public boolean isInteger(String name) {
            if (identityField(name)) return true;
            if (this == MMS) return "date".equals(name);
            if (this == SMS) return "date_sent".equals(name) || "read".equals(name)
                    || "status".equals(name) || "reply_path_present".equals(name)
                    || "locked".equals(name) || "error_code".equals(name) || "seen".equals(name);
            // MMS and RCS providers can use call column names for unrelated text fields.
            return this == CALL && ("new".equals(name) || "numbertype".equals(name) || "is_read".equals(name)
                    || "presentation".equals(name) || "features".equals(name) || "data_usage".equals(name)
                    || "transcription_state".equals(name) || "block_reason".equals(name)
                    || "missed_reason".equals(name));
        }

        public Long integer(String name, String raw) throws IOException {
            // Older archives preserved blank provider durations and restored them as zero.
            if (this == CALL && "duration".equals(name) && raw.trim().isEmpty()) return 0L;
            try {
                return exactLong(raw.trim());
            } catch (IOException invalid) {
                // Legacy providers use empty strings or labels for optional numeric metadata.
                if (identityField(name)) throw invalid;
                return null;
            }
        }
    }

    private static ContentValues minimalValues(ContentValues source, boolean sms) {
        ContentValues values = new ContentValues();
        if (sms) {
            copy(source, values, "address"); copy(source, values, "date"); copy(source, values, "date_sent");
            copy(source, values, "body"); copy(source, values, "type"); copy(source, values, "read");
            copy(source, values, "seen"); copy(source, values, "status"); copy(source, values, "subject");
            copy(source, values, "service_center"); copy(source, values, "reply_path_present");
            copy(source, values, "locked"); copy(source, values, "error_code"); copy(source, values, "thread_id");
        } else {
            copy(source, values, "number"); copy(source, values, "date"); copy(source, values, "duration");
            copy(source, values, "type"); copy(source, values, "new"); copy(source, values, "name");
        }
        return values;
    }

    private static void copy(ContentValues from, ContentValues to, String key) {
        if (!from.containsKey(key)) return;
        if (from.get(key) instanceof String) to.put(key, from.getAsString(key));
        else to.put(key, from.getAsLong(key));
    }

    private static void attachThreadId(ContentResolver resolver, ContentValues values,
            LruCache<String, Long> threadIds) {
        if (threadIds == null || values.containsKey("thread_id")) return;
        String address = values.getAsString("address");
        if (address == null || address.isEmpty()) return;
        Long cached = threadIds.get(address);
        if (cached != null) {
            if (cached != 0) values.put("thread_id", cached);
            return;
        }
        Long threadId = null;
        try {
            Uri threadUri = Uri.parse("content://mms-sms/threadID").buildUpon()
                    .appendQueryParameter("recipient", address).build();
            try (Cursor cursor = resolver.query(threadUri, null, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int index = cursor.getColumnIndex("_id");
                    if (index < 0) index = cursor.getColumnIndex("thread_id");
                    if (index >= 0 && !cursor.isNull(index)) threadId = cursor.getLong(index);
                }
            }
        } catch (Exception ignored) { }
        if (address.length() <= 256) threadIds.put(address, threadId == null ? 0L : threadId);
        if (threadId != null) values.put("thread_id", threadId);
    }

    private static void restoreMmsSection(Context context, JsonReader reader, FileChannel plaintext,
            RestoreIndex index, RestoreSummary result, boolean providerAvailable,
            ProgressListener listener, int total) throws IOException {
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("messages".equals(name)) {
                reader.beginArray();
                while (reader.hasNext()) {
                    if (providerAvailable) restoreMmsMessage(context, reader, plaintext, index, result);
                    else { reader.skipValue(); result.failed++; }
                    reportProgress(listener, result, total);
                }
                reader.endArray();
            } else reader.skipValue();
        }
        reader.endObject();
    }

    private static void restoreMmsMessage(Context context, JsonReader reader, FileChannel plaintext,
            RestoreIndex index, RestoreSummary result) throws IOException {
        ContentValues message = new ContentValues();
        List<MmsPart> parts = new ArrayList<>();
        List<ContentValues> addresses = new ArrayList<>();
        Set<String> threadRecipients = null;
        Long dateMs = null;
        int attachmentMask = AttachmentFilter.ALL;
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("row".equals(name)) message.putAll(readRecord(reader, RowKind.MMS));
            else if ("dateMs".equals(name)) dateMs = readLong(reader);
            else if ("attachmentMask".equals(name)) attachmentMask = readAttachmentMask(reader);
            else if ("threadRecipients".equals(name)) threadRecipients = readThreadRecipients(reader);
            else if ("parts".equals(name)) readMmsParts(reader, parts);
            else if ("addresses".equals(name)) readMmsAddresses(reader, addresses);
            else reader.skipValue();
        }
        reader.endObject();
        if (message.size() == 0) {
            result.failed++;
            return;
        }
        for (MmsPart part : parts) {
            if (part.omitted || (part.dataRange == null && (MmsIdentity.requiresAttachment(part.values)
                    || part.values.get("text") == null))) {
                result.failed++;
                return;
            }
        }
        if (dateMs != null) message.put("date", dateMs / 1000L);
        if (message.containsKey("ct")) {
            if (!message.containsKey(Telephony.Mms.CONTENT_TYPE))
                message.put(Telephony.Mms.CONTENT_TYPE, message.getAsString("ct"));
            message.remove("ct"); // "ct" is the parts column; the MMS row uses "ct_t".
        }
        String key = mmsKey(message);
        ContentResolver resolver = context.getContentResolver();
        if (isExistingMms(index, key, resolver, plaintext, addresses, parts, attachmentMask)) {
            result.duplicates++;
            return;
        }
        Uri inserted = null;
        boolean linkingReports = false;
        try {
            attachMmsThread(context, message, addresses, threadRecipients);
            // Deleting a Send.req can also delete reports linked to its message ID. Delay setting
            // the ID for every PDU; the provider may interpret the PDU type differently from Java.
            String reportId = message.getAsString(Telephony.Mms.MESSAGE_ID);
            message.remove(Telephony.Mms.MESSAGE_ID);
            inserted = resolver.insert(Telephony.Mms.CONTENT_URI, message);
            if (inserted == null) throw new SecurityException("provider rejected MMS");
            String id = inserted.getLastPathSegment();
            for (ContentValues address : addresses) {
                address.put("msg_id", Long.parseLong(id));
                if (resolver.insert(Uri.parse("content://mms/" + id + "/addr"), address) == null)
                    throw new SecurityException("provider rejected MMS address");
            }
            for (MmsPart part : parts) {
                part.values.put("mid", Long.parseLong(id));
                Uri partUri = resolver.insert(Uri.parse("content://mms/" + id + "/part"), part.values);
                if (partUri == null) throw new SecurityException("provider rejected MMS part");
                if (part.dataRange != null) {
                    try (OutputStream output = resolver.openOutputStream(partUri)) {
                        if (output == null) throw new IOException("cannot open MMS part");
                        copyMmsData(plaintext, part.dataRange, output);
                    }
                }
            }
            if (reportId != null) {
                ContentValues reportLink = new ContentValues(1);
                reportLink.put(Telephony.Mms.MESSAGE_ID, reportId);
                linkingReports = true;
                if (resolver.update(inserted, reportLink, null, null) != 1)
                    throw new IOException("could not link MMS reports");
            }
            result.mmsAdded++;
        } catch (Exception error) {
            if (inserted != null) {
                try {
                    // A provider may have committed the link before returning an error.
                    resolver.delete(inserted, linkingReports ? Telephony.Mms.MESSAGE_ID + " IS NULL" : null, null);
                } catch (Exception ignored) { }
            }
            result.failed++;
        }
    }

    private static boolean consumeMms(RestoreIndex index, String header, ContentResolver resolver,
            String fingerprint, int mask) {
        String scope = header + ":" + mask + ":";
        if (!index.contains(MMS_CANDIDATES_LOADED, scope)) {
            try (Cursor candidates = index.mmsCandidates(header)) {
                while (candidates.moveToNext()) {
                    String identity;
                    try {
                        identity = MmsIdentity.fromProvider(resolver, candidates.getLong(0), mask);
                    } catch (IOException | SecurityException | IllegalArgumentException unavailable) {
                        // An unreadable existing message cannot prove that this record is a duplicate.
                        continue;
                    }
                    if (identity != null) index.count(MMS_INDEX, scope + identity);
                }
            }
            index.add(MMS_CANDIDATES_LOADED, scope);
        }
        return index.consume(MMS_INDEX, scope + fingerprint);
    }

    private static boolean isExistingMms(RestoreIndex index, String header, ContentResolver resolver,
            FileChannel plaintext, List<ContentValues> addresses, List<MmsPart> parts, int mask) {
        if (!index.contains(MMS_HEADER_INDEX, header)) return false;
        MmsIdentity identity = new MmsIdentity();
        for (ContentValues address : addresses) identity.addAddress(address);
        try {
            for (MmsPart part : parts) {
                String digest = null;
                if (part.dataRange != null) {
                    MessageDigest bytes = MmsIdentity.newDigest();
                    copyMmsData(plaintext, part.dataRange, new DigestOutputStream(DIGEST_SINK, bytes));
                    digest = MmsIdentity.digestKey(bytes);
                }
                identity.addPart(part.values, digest);
            }
        } catch (IOException | IllegalArgumentException invalidAttachment) {
            return false; // The import path reports the failed attachment and rolls back the message.
        }
        String fingerprint = identity.finish();
        if (fingerprint == null) return false;
        // Compare retained content first. A full restore must never discard media missing on device.
        if (mask != AttachmentFilter.ALL && consumeMms(index, header, resolver, fingerprint, mask)) return true;
        return consumeMms(index, header, resolver, fingerprint, AttachmentFilter.ALL);
    }

    private static Set<String> readThreadRecipients(JsonReader reader) throws IOException {
        Set<String> recipients = new HashSet<>();
        int count = 0;
        reader.beginArray();
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.STRING) throw new IOException("invalid MMS conversation address");
            String address = reader.nextString();
            if (++count > ArchiveFormat.MAX_THREAD_RECIPIENTS || address.isEmpty()
                    || address.length() > ArchiveFormat.MAX_THREAD_RECIPIENT_LENGTH
                    || "insert-address-token".equals(address)) {
                throw new IOException("invalid MMS conversation address");
            }
            recipients.add(address);
        }
        reader.endArray();
        return recipients;
    }

    private static void attachMmsThread(Context context, ContentValues message, List<ContentValues> addresses,
            Set<String> savedRecipients) throws IOException {
        if (savedRecipients != null && !savedRecipients.isEmpty()) {
            long id = Telephony.Threads.getOrCreateThreadId(context, savedRecipients);
            if (id <= 0) throw new IOException("MMS conversation unavailable");
            message.put(Telephony.Mms.THREAD_ID, id);
            return;
        }
        Integer box = message.getAsInteger(Telephony.Mms.MESSAGE_BOX);
        boolean incoming = box != null && box == Telephony.Mms.MESSAGE_BOX_INBOX;
        Set<String> recipients = new HashSet<>();
        Set<String> incomingTo = new HashSet<>();
        boolean copyRecipient = false;
        for (ContentValues row : addresses) {
            Integer type = row.getAsInteger(Telephony.Mms.Addr.TYPE);
            String address = row.getAsString(Telephony.Mms.Addr.ADDRESS);
            if (type == null || address == null || address.isEmpty() || "insert-address-token".equals(address)) continue;
            if (incoming) {
                if (type == MMS_FROM) recipients.add(address);
                else if (type == MMS_TO) incomingTo.add(address);
                else if (type == MMS_CC) copyRecipient = true;
            } else if (type == MMS_TO || type == MMS_CC) {
                recipients.add(address);
            }
        }
        // Without a source thread, guessing can make an incoming group invisible or misfile it.
        if (incoming && (incomingTo.size() > 1 || copyRecipient))
            throw new IOException("incoming MMS group has no backup conversation");
        if (recipients.isEmpty()) return;
        try {
            message.put(Telephony.Mms.THREAD_ID, Telephony.Threads.getOrCreateThreadId(context, recipients));
        } catch (IllegalArgumentException | SecurityException ignored) { }
    }

    private static void readMmsParts(JsonReader reader, List<MmsPart> parts) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            ContentValues values = new ContentValues();
            String data = null;
            boolean omitted = false;
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
            if ("row".equals(name)) values.putAll(readRecord(reader, RowKind.PROVIDER));
                else if ("dataBase64".equals(name)) data = reader.nextString();
                else if ("attachmentOmitted".equals(name)) omitted |= reader.nextBoolean();
                else reader.skipValue();
            }
            reader.endObject();
            parts.add(new MmsPart(values, data, omitted));
        }
        reader.endArray();
    }

    private static void copyMmsData(FileChannel plaintext, String range, OutputStream output)
            throws IOException {
        int separator = range.indexOf(':');
        if (separator < 0) throw new IOException("invalid MMS attachment range");
        long offset = Long.parseLong(range.substring(0, separator));
        long length = Long.parseLong(range.substring(separator + 1));
        long size = plaintext.size();
        if (offset < 0 || length < 0 || offset > size || length > size - offset)
            throw new IOException("invalid MMS attachment range");
        byte[] encodedBuffer = new byte[32 * 1024]; // Keep complete Base64 quartets between chunks.
        byte[] decodedBuffer = new byte[24 * 1024];
        java.util.Base64.Decoder decoder = java.util.Base64.getDecoder();
        try (InputStream encoded = AttachmentJsonInput.openBase64(plaintext, offset, length)) {
            int remaining = ArchiveFormat.MAX_ATTACHMENT_BYTES;
            while (true) {
                int lengthRead = 0;
                while (lengthRead < encodedBuffer.length) {
                    int next = encoded.read();
                    if (next == -1) break;
                    encodedBuffer[lengthRead++] = (byte) next;
                }
                if (lengthRead == 0) break;
                boolean last = lengthRead < encodedBuffer.length || encodedBuffer[lengthRead - 1] == '=';
                byte[] block = lengthRead == encodedBuffer.length ? encodedBuffer
                        : Arrays.copyOf(encodedBuffer, lengthRead);
                int count;
                try {
                    count = decoder.decode(block, decodedBuffer);
                } finally {
                    if (block != encodedBuffer) Arrays.fill(block, (byte) 0);
                }
                if (last && encoded.read() != -1) throw new IOException("invalid MMS attachment padding");
                if (count > remaining) throw new IOException("MMS part too large");
                output.write(decodedBuffer, 0, count);
                remaining -= count;
                if (last) break;
            }
        } finally {
            Arrays.fill(encodedBuffer, (byte) 0);
            Arrays.fill(decodedBuffer, (byte) 0);
        }
    }

    private static void readMmsAddresses(JsonReader reader, List<ContentValues> addresses) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("row".equals(name)) {
            ContentValues address = readRecord(reader, RowKind.PROVIDER);
                    if (address.size() > 0) addresses.add(address);
                }
                else reader.skipValue();
            }
            reader.endObject();
        }
        reader.endArray();
    }

    private static void restoreRcsSection(JsonReader reader, ContentResolver resolver,
            RestoreIndex index, RestoreSummary result,
            LruCache<String, Long> threadIds,
            ProgressListener listener, int total) throws IOException {
        MessageDigest digest = keyDigest();
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("chats".equals(name)) {
                reader.beginArray();
                while (reader.hasNext()) {
                    ContentValues row = new ContentValues();
                    reader.beginObject();
                    while (reader.hasNext()) {
                        String child = reader.nextName();
                        if ("row".equals(child)) row.putAll(readRecord(reader, RowKind.PROVIDER));
                        else reader.skipValue();
                    }
                    reader.endObject();
                    String body = firstString(row, "body", "text", "message", "content");
                    String address = firstString(row, "address", "remote_uri", "from", "to", "number");
                    if (body == null || address == null) {
                        result.failed++;
                        reportProgress(listener, result, total);
                        continue;
                    }
                    ContentValues sms = new ContentValues();
                    sms.put("address", address);
                    sms.put("body", body);
                    String timestamp = firstString(row, "date", "timestamp", "inserted_timestamp");
                    if (timestamp != null) {
                        try {
                            long date = exactLong(timestamp);
                            sms.put("date", date < 10_000_000_000L ? Math.multiplyExact(date, 1000L) : date);
                        } catch (IOException | ArithmeticException invalid) {
                            result.failed++;
                            reportProgress(listener, result, total);
                            continue;
                        }
                    }
                    sms.put("read", row.getAsInteger("read") == null ? 1 : row.getAsInteger("read"));
                    sms.put("seen", row.getAsInteger("seen") == null ? 1 : row.getAsInteger("seen"));
                    sms.put("type", row.getAsInteger("type") == null ? Telephony.Sms.MESSAGE_TYPE_INBOX : row.getAsInteger("type"));
                    // A synthesized time cannot prove identity. Match only within this restore,
                    // using the source message ID as well as sender, direction and body.
                    int scope = timestamp == null ? UNDATED_RCS_INDEX : SMS_INDEX;
                    String key = keyFor(sms, true, digest);
                    if (timestamp == null) {
                        Object id = row.get("imdn_message_id");
                        key = id instanceof String && !((String) id).trim().isEmpty()
                                ? compactKey(new StringBuilder(key).append(id), digest) : null;
                        sms.put("date", System.currentTimeMillis());
                    }
                    if (key != null && index.contains(scope, key)) {
                        result.duplicates++;
                    } else {
                        attachThreadId(resolver, sms, threadIds);
                        boolean inserted = false;
                        try {
                            inserted = resolver.insert(Telephony.Sms.CONTENT_URI, sms) != null;
                        } catch (Exception ignored) { }
                        if (inserted) {
                            if (key != null) index.add(scope, key);
                            result.rcsAdded++;
                        } else result.failed++;
                    }
                    reportProgress(listener, result, total);
                }
                reader.endArray();
            } else reader.skipValue();
        }
        reader.endObject();
    }

    private static String firstString(ContentValues values, String... names) {
        for (String name : names) {
            String value = values.getAsString(name);
            if (value != null && !value.isEmpty()) return value;
        }
        return null;
    }

    private static void reportProgress(ProgressListener listener, RestoreSummary result, int total) {
        if (listener == null) return;
        int restored = result.smsAdded + result.callsAdded + result.mmsAdded + result.rcsAdded;
        int completed = restored + result.duplicates + result.failed;
        listener.onProgress(completed, total, restored);
    }

    private static void seedExistingMmsKeys(RestoreIndex index, ContentResolver resolver) throws IOException {
        MessageDigest digest = keyDigest();
        String[] columns = Arrays.copyOf(MMS_KEY_COLUMNS, MMS_KEY_COLUMNS.length + 1);
        columns[MMS_KEY_COLUMNS.length] = "_id";
        try (Cursor cursor = resolver.query(Telephony.Mms.CONTENT_URI, columns, null, null, null)) {
            if (cursor == null) throw new IOException("MMS provider unavailable");
            while (cursor.moveToNext()) {
                StringBuilder key = new StringBuilder();
                for (int i = 0; i < MMS_KEY_COLUMNS.length; i++) {
                    appendKeyField(key, normalizedMmsKeyField(MMS_KEY_COLUMNS[i],
                            cursor.isNull(i) ? null : cursor.getString(i)));
                }
                String header = compactKey(key, digest);
                index.addMmsCandidate(header, cursor.getLong(MMS_KEY_COLUMNS.length));
                index.add(MMS_HEADER_INDEX, header);
            }
        } catch (SecurityException | IllegalArgumentException e) {
            throw new IOException("MMS provider unavailable", e);
        }
    }

    private static String mmsKey(ContentValues values) {
        StringBuilder key = new StringBuilder();
        for (String name : MMS_KEY_COLUMNS) {
            appendKeyField(key, normalizedMmsKeyField(name, values.getAsString(name)));
        }
        return compactKey(key, keyDigest());
    }

    private static String normalizedMmsKeyField(String name, String value) {
        if (value == null || value.length() > 64) return value;
        if (!Telephony.Mms.DATE.equals(name) && !Telephony.Mms.MESSAGE_BOX.equals(name)
                && !Telephony.Mms.MESSAGE_TYPE.equals(name) && !Telephony.Mms.SUBJECT_CHARSET.equals(name)) {
            return value;
        }
        try {
            return Long.toString(new BigDecimal(value.trim()).longValueExact());
        } catch (NumberFormatException | ArithmeticException nonInteger) {
            return value;
        }
    }

    private static final class MmsPart {
        final ContentValues values;
        final String dataRange;
        final boolean omitted;
        MmsPart(ContentValues values, String dataRange, boolean omitted) {
            this.values = values;
            this.dataRange = dataRange;
            this.omitted = omitted;
        }
    }

    private static void seedExistingKeys(RestoreIndex index, int scope, ContentResolver resolver, Uri uri,
            String[] columns, long minDate, long maxDate) throws IOException {
        MessageDigest digest = keyDigest();
        String selection = minDate != Long.MAX_VALUE && maxDate != Long.MIN_VALUE
                ? "date >= ? AND date <= ?" : null;
        String[] selectionArgs = selection == null ? null
                : new String[]{String.valueOf(minDate), String.valueOf(maxDate)};
        try (Cursor cursor = resolver.query(uri, columns, selection, selectionArgs, null)) {
            if (cursor == null) throw new IOException("provider unavailable");
            while (cursor.moveToNext()) {
                StringBuilder key = new StringBuilder();
                for (String column : columns) {
                    int position = cursor.getColumnIndex(column);
                    String value = position < 0 || cursor.isNull(position) ? null : cursor.getString(position);
                    if ("duration".equals(column) && value != null && value.trim().isEmpty()) value = "0";
                    appendKeyField(key, value);
                }
                index.add(scope, compactKey(key, digest));
            }
        } catch (SecurityException e) {
            throw new IOException("read permission required", e);
        }
    }

    private static String keyFor(ContentValues values, boolean sms, MessageDigest digest) {
        String[] columns = sms ? SMS_KEY_COLUMNS : CALL_KEY_COLUMNS;
        StringBuilder key = new StringBuilder();
        for (String column : columns) {
            appendKeyField(key, values.getAsString(column));
        }
        return compactKey(key, digest);
    }

    private static void appendKeyField(StringBuilder key, String value) {
        if (value == null) key.append("-:");
        else key.append(value.length()).append(':').append(value);
    }

    // Don't keep a second copy of every SMS body in memory during large restores.
    private static String compactKey(StringBuilder key, MessageDigest digest) {
        String value = key.toString();
        return Base64.encodeToString(digest.digest(value.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
    }

    private static MessageDigest keyDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static int readAttachmentMask(JsonReader reader) throws IOException {
        if (reader.peek() != JsonToken.NUMBER) throw new IOException("invalid MMS attachment selection");
        long mask = readLong(reader);
        if (mask < 0 || mask > AttachmentFilter.ALL) throw new IOException("invalid MMS attachment selection");
        return (int) mask;
    }

    private static long readLong(JsonReader reader) throws IOException {
        return exactLong(reader.nextString());
    }

    private static long exactLong(String value) throws IOException {
        // JsonReader.nextLong can round overflow or fractions through double. Keep exact
        // integral decimal/exponent forms, with bounded work for untrusted numeric strings.
        if (value.length() > 64) throw new IOException("invalid backup integer");
        try {
            return new BigDecimal(value).longValueExact();
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw new IOException("invalid backup integer");
        }
    }

    private static double finiteDouble(String raw) throws IOException {
        double value = Double.parseDouble(raw);
        if (!Double.isFinite(value)) throw new IOException("invalid backup number");
        return value;
    }

    public static final class RestoreSummary {
        public int smsAdded;
        public int callsAdded;
        public int mmsAdded;
        public int rcsAdded;
        public int duplicates;
        public int failed;
    }

    public static final class ArchiveSummary {
        public int smsCount;
        public int callsCount;
        public int mmsCount;
        public int rcsCount;
        long smsMinDate = Long.MAX_VALUE;
        long smsMaxDate = Long.MIN_VALUE;
        long callsMinDate = Long.MAX_VALUE;
        long callsMaxDate = Long.MIN_VALUE;
    }
}
