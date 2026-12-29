package com.ashkanrafiee.libresmsbackup.archive;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CallLog;
import android.provider.OpenableColumns;
import android.provider.Telephony;
import android.util.Base64;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;

import com.ashkanrafiee.libresmsbackup.SmsAccess;
import com.ashkanrafiee.libresmsbackup.data.RestoreEngine;
import com.ashkanrafiee.libresmsbackup.data.RestoreEngine.RowKind;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Reads and writes the streaming JSON payload inside a Libre SMS Backup archive. */
public final class ArchiveFormat {
    public static final String FILE_EXTENSION = ".lsb";
    public static final String ENCRYPTED_FILE_EXTENSION = ".lsb.enc";
    public static final int PAYLOAD_SCHEMA = 2;
    // Shared with the streaming restore reader.
    public static final int MAX_OBJECT_FIELDS = 1024;
    public static final int MAX_TOKEN_BYTES = 4 * 1024 * 1024;
    public static final int MAX_RECORD_METADATA_BYTES = 8 * 1024 * 1024;
    public static final int MAX_MMS_METADATA_BYTES = MAX_RECORD_METADATA_BYTES;
    public static final int MAX_MMS_CHILDREN = 4096;
    public static final int MAX_THREAD_RECIPIENTS = 256;
    public static final int MAX_THREAD_RECIPIENT_LENGTH = 512;
    public static final int MAX_ATTACHMENT_BYTES = 64 * 1024 * 1024;
    private static final Uri MMS_URI = Uri.parse("content://mms");
    private static final Uri SIMPLE_CONVERSATIONS_URI =
            Uri.parse("content://mms-sms/conversations?simple=true");
    private static final Uri CANONICAL_ADDRESS_URI = Uri.parse("content://mms-sms/canonical-address");
    private static final Uri RCS_CHAT_URI = Uri.parse("content://im/chat");
    private static final Uri RCS_FILE_URI = Uri.parse("content://im/ft");
    private static final ReentrantLock ARCHIVE_LOCK = new ReentrantLock(true);
    private ArchiveFormat() {}

    @FunctionalInterface
    public interface BackupProgressListener {
        /** Return false to skip counting records and receive -1 as the total. */
        default boolean needsTotal() { return true; }
        default void checkCancelled() {}

        /** Reports serialized top-level records on the calling thread, before the archive is saved. */
        void onProgress(int exported, int total);
        /** Cumulative archive bytes written to the destination, including header and encryption. */
        default void onBytesWritten(long bytes) {}
    }

    public static BackupSummary create(Context context, Uri destination, char[] password,
            boolean encrypted, boolean includeSms, boolean includeCalls) throws Exception {
        return create(context, destination, password, encrypted, includeSms, includeCalls, false);
    }

    public static BackupSummary create(Context context, Uri destination, char[] password,
            boolean encrypted, boolean includeSms, boolean includeCalls,
            boolean includeRestrictedMessages) throws Exception {
        return create(context, destination, password, encrypted, includeSms, includeCalls,
                includeRestrictedMessages, null);
    }

    public static BackupSummary create(Context context, Uri destination, char[] password,
            boolean encrypted, boolean includeSms, boolean includeCalls,
            boolean includeRestrictedMessages, BackupProgressListener listener) throws Exception {
        return create(context, destination, password, encrypted, includeSms, includeCalls,
                includeRestrictedMessages, listener, AttachmentFilter.ALL);
    }

    public static BackupSummary create(Context context, Uri destination, char[] password,
            boolean encrypted, boolean includeSms, boolean includeCalls,
            boolean includeRestrictedMessages, BackupProgressListener listener, int attachmentMask) throws Exception {
        if (destination == null || (encrypted && password == null)) throw new IllegalArgumentException();
        File temp = null;
        boolean locked = false;
        boolean internal = false;
        BackupSummary summary;
        AttachmentCounts attachments = new AttachmentCounts(attachmentMask);
        try {
            if ((attachmentMask & ~AttachmentFilter.ALL) != 0) throw new IllegalArgumentException("invalid attachment mask");
            try {
                while (!ARCHIVE_LOCK.tryLock(100, TimeUnit.MILLISECONDS)) {
                    if (listener != null) listener.checkCancelled();
                }
                locked = true;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("backup interrupted");
            }
            if (listener != null) listener.checkCancelled();
            checkInterrupted();
            if (includeRestrictedMessages) {
                SmsAccess.requireReadable(context);
            }
            // Only unpublished documents are safe to truncate before export succeeds.
            internal = !isPartial(context, destination);
            if (internal) temp = File.createTempFile("libresmsbackup-", ".tmp", context.getCacheDir());
            try (OutputStream raw = new BufferedOutputStream(temp == null
                         ? openDestination(context, destination, listener) : new FileOutputStream(temp));
                 AttachmentJsonOutput payload = new AttachmentJsonOutput(new OutputStreamWriter(
                          ArchiveCrypto.openOutput(raw, context, password, encrypted), StandardCharsets.UTF_8));
                 JsonWriter json = new JsonWriter(payload);
                 Cursor sms = includeSms ? queryRequired(context, Telephony.Sms.CONTENT_URI, "SMS") : null;
                 Cursor calls = includeCalls ? queryRequired(context, CallLog.Calls.CONTENT_URI, "call-log") : null;
                 Cursor mms = includeSms ? queryOptional(context, MMS_URI) : null;
                 Cursor chats = includeSms ? queryOptional(context, RCS_CHAT_URI) : null) {
                ExportProgress progress = listener == null ? null
                        : new ExportProgress(listener, sms, calls, mms, chats);
                json.beginObject();
                json.name("schema").value(PAYLOAD_SCHEMA);
                json.name("createdAtMs").value(System.currentTimeMillis());
                json.name("androidApi").value(android.os.Build.VERSION.SDK_INT);
                json.name("sms");
                int smsCount = writeRows(json, sms, RowKind.SMS, progress);
                json.name("calls");
                int callCount = writeRows(json, calls, RowKind.CALL, progress);
                json.name("mms");
                int mmsCount = writeMmsSection(context, json, payload, includeSms, mms, attachments, progress);
                json.name("rcs");
                int rcsCount = writeRcsSection(context, json, payload, includeSms, chats, attachments, progress);
                checkInterrupted();
                json.endObject();
                json.flush();
                boolean checkAccess = includeSms && (mms == null || (smsCount == 0 && SmsAccess.isRestricted(context)));
                summary = new BackupSummary(smsCount, callCount, mmsCount, rcsCount, attachments, checkAccess);
                // Closing JsonWriter also finalizes the encrypted payload.
            }
            checkInterrupted();
            if (temp != null) {
                internal = false;
                copyFileToUri(context, temp, destination, listener);
                checkInterrupted();
            }
            return summary;
        } catch (IOException failure) {
            if (failure instanceof StorageFailure) throw failure;
            throw StorageFailure.classify(internal, failure);
        } finally {
            if (locked) ARCHIVE_LOCK.unlock();
            if (password != null) Arrays.fill(password, '\0');
            if (temp != null) temp.delete();
        }
    }

    private static Cursor queryRequired(Context context, Uri uri, String provider) throws IOException {
        Cursor cursor = context.getContentResolver().query(uri, null, null, null, "date ASC");
        if (cursor == null) throw new IOException(provider + " provider unavailable");
        return cursor;
    }

    private static Cursor queryOptional(Context context, Uri uri) {
        try {
            return context.getContentResolver().query(uri, null, null, null, "date ASC");
        } catch (SecurityException | IllegalArgumentException unavailable) {
            return null;
        }
    }

    private static int writeRows(JsonWriter json, Cursor cursor, RowKind kind, ExportProgress progress) throws IOException {
        int count = 0;
        json.beginArray();
        if (cursor != null) while (cursor.moveToNext()) {
            checkInterrupted();
            writeCursorRow(json, cursor, null, kind);
            count++;
            if (progress != null) progress.recordWritten();
        }
        json.endArray();
        return count;
    }

    public static PreparedRestore prepareRestore(Context context, Uri source, char[] password)
            throws Exception {
        return prepareRestore(context, source, password, null);
    }

    public static PreparedRestore prepareRestore(Context context, Uri source, char[] password,
            java.util.function.LongConsumer progress) throws Exception {
        if (source == null || password == null) throw new IllegalArgumentException();
        File stage = null;
        FileInputStream plaintext = null;
        boolean ownershipTransferred = false;
        ARCHIVE_LOCK.lock();
        try {
            checkInterrupted();
            File cache = context.getCacheDir();
            stage = File.createTempFile("libresmsbackup-restore-", ".json", cache);
            plaintext = new FileInputStream(stage);
            boolean encrypted;
            try (FileOutputStream output = new FileOutputStream(stage)) {
                // Keep only the open descriptors. The OS frees the staged data even if the app dies.
                if (!stage.delete()) throw new IOException("cannot unlink restore stage");
                stage = null;
                try (InputStream raw = context.getContentResolver().openInputStream(source)) {
                    if (raw == null) throw new IOException("cannot open source");
                    encrypted = ArchiveCrypto.stagePayload(new BufferedInputStream(raw),
                            new RestoreStage(output, cache::getUsableSpace, progress), password);
                }
            }
            PreparedRestore prepared = new PreparedRestore(plaintext, encrypted);
            ownershipTransferred = true;
            return prepared;
        } catch (IOException failure) {
            throw StorageFailure.classify(true, failure);
        } finally {
            ARCHIVE_LOCK.unlock();
            Arrays.fill(password, '\0');
            if (stage != null) stage.delete();
            if (!ownershipTransferred && plaintext != null) closeStage(plaintext);
        }
    }

    private static void closeStage(FileInputStream stage) {
        try { stage.close(); } catch (IOException ignored) { }
    }

    public static RestoreEngine.RestoreSummary restore(Context context, Uri source, char[] password)
            throws Exception {
        ARCHIVE_LOCK.lock();
        try (PreparedRestore prepared = prepareRestore(context, source, password)) {
            return prepared.restore(context, true, true);
        } finally {
            ARCHIVE_LOCK.unlock();
        }
    }

    public static final class PreparedRestore implements java.io.Closeable {
        private final FileInputStream plaintext;
        public final RestoreEngine.ArchiveSummary summary;
        public final boolean encrypted;
        private boolean closed;

        private PreparedRestore(FileInputStream plaintext, boolean encrypted) throws IOException {
            this.plaintext = plaintext;
            this.summary = RestoreEngine.inspect(plaintext.getChannel());
            this.encrypted = encrypted;
        }

        public RestoreEngine.RestoreSummary restore(Context context,
                boolean includeSms, boolean includeCalls) throws Exception {
            return restore(context, includeSms, includeCalls, null);
        }

        public synchronized RestoreEngine.RestoreSummary restore(Context context,
                boolean includeSms, boolean includeCalls,
                RestoreEngine.ProgressListener listener) throws Exception {
            if (closed) throw new IOException("restore session is closed");
            return RestoreEngine.restore(context, plaintext.getChannel(), includeSms, includeCalls,
                    includeSms, includeSms, summary, listener);
        }

        @Override public synchronized void close() {
            if (!closed) {
                closed = true;
                closeStage(plaintext);
            }
        }
    }

    private static void writeCursorRow(JsonWriter json, Cursor cursor, MmsMetadata metadata, RowKind kind)
            throws IOException {
        int fields = 0;
        Set<String> exported = new HashSet<>();
        int rowBytes = 2; // Row braces.
        if (metadata != null) metadata.add(rowBytes);
        json.beginObject();
        for (String providerColumn : cursor.getColumnNames()) {
            String column = RestoreEngine.normalizedColumnName(providerColumn);
            if (column == null || isNonPortableColumn(column) || !exported.add(column)) continue;
            if (++fields > MAX_OBJECT_FIELDS) throw new MetadataLimitException("backup object has too many fields");
            int fieldBytes = jsonStringBytes(column) + (fields == 1 ? 1 : 2); // Colon and comma.
            json.name(column);
            int index = cursor.getColumnIndex(providerColumn);
            int valueBytes;
            if (index < 0 || cursor.isNull(index)) {
                json.nullValue();
                valueBytes = 4;
            } else if (kind.isInteger(column) && cursor.getType(index) != Cursor.FIELD_TYPE_INTEGER) {
                Long value = providerInteger(cursor, index, kind, column);
                json.value(value);
                valueBytes = String.valueOf(value).length();
            } else {
                switch (cursor.getType(index)) {
                    case Cursor.FIELD_TYPE_INTEGER:
                        long integer = cursor.getLong(index);
                        json.value(integer);
                        valueBytes = Long.toString(integer).length();
                        break;
                    case Cursor.FIELD_TYPE_FLOAT:
                        double number = cursor.getDouble(index);
                        json.value(number);
                        valueBytes = Double.toString(number).length();
                        break;
                    case Cursor.FIELD_TYPE_BLOB:
                        byte[] blob = cursor.getBlob(index);
                        valueBytes = checkedStringBytes((blob.length + 2L) / 3 * 4)
                                + "{\"encoding\":\"base64\",\"data\":}".length();
                        json.beginObject();
                        json.name("encoding").value("base64");
                        json.name("data").value(Base64.encodeToString(blob, Base64.NO_WRAP));
                        json.endObject();
                        break;
                    default:
                        String value = cursor.getString(index);
                        valueBytes = jsonStringBytes(value);
                        json.value(value);
                        break;
                }
            }
            fieldBytes += valueBytes;
            rowBytes += fieldBytes;
            if (metadata != null) metadata.add(fieldBytes);
            if (rowBytes > MAX_RECORD_METADATA_BYTES)
                throw new MetadataLimitException("backup row is too large");
        }
        json.endObject();
    }

    private static Long providerInteger(Cursor cursor, int index, RowKind kind, String column) throws IOException {
        switch (cursor.getType(index)) {
            case Cursor.FIELD_TYPE_INTEGER: return cursor.getLong(index);
            case Cursor.FIELD_TYPE_FLOAT: return kind.integer(column, Double.toString(cursor.getDouble(index)));
            case Cursor.FIELD_TYPE_STRING: return kind.integer(column, cursor.getString(index));
            default: throw new IOException("invalid provider integer");
        }
    }

    // Counts compact Android JsonWriter output in UTF-8 without allocating an escaped copy.
    private static int jsonStringBytes(String value) throws IOException {
        if (value == null) return 4; // null
        if (value.length() >= MAX_TOKEN_BYTES) throw new MetadataLimitException("backup metadata value is too large");
        int bytes = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': case '\\': case '\t': case '\b': case '\n': case '\r': case '\f':
                    bytes += 2;
                    break;
                default:
                    if (c <= 0x1f || c == '\u2028' || c == '\u2029') bytes += 6;
                    else if (c < 0x80) bytes++;
                    else if (c < 0x800) bytes += 2;
                    else if (Character.isHighSurrogate(c) && i + 1 < value.length()
                            && Character.isLowSurrogate(value.charAt(i + 1))) {
                        bytes += 4;
                        i++;
                    } else {
                        bytes += 3; // Upper bound for a malformed surrogate replaced by the encoder.
                    }
            }
        }
        return checkedStringBytes(bytes);
    }

    private static int checkedStringBytes(long contentBytes) throws IOException {
        // AttachmentJsonInput counts the closing quote as part of the token.
        if (contentBytes >= MAX_TOKEN_BYTES) throw new MetadataLimitException("backup metadata value is too large");
        return (int) contentBytes + 2;
    }

    private static boolean isNonPortableColumn(String column) {
        return "_id".equals(column) || "thread_id".equals(column) || "person".equals(column)
                || "contact_id".equals(column) || "rcsdb_id".equals(column) || "_data".equals(column)
                || "sub_id".equals(column) || "phone_id".equals(column) || "index_on_icc".equals(column)
                || "raw_contact_id".equals(column);
    }

    private static int writeMmsSection(Context context, JsonWriter json, AttachmentJsonOutput payload,
            boolean enabled, Cursor messages, AttachmentCounts attachments, ExportProgress progress)
            throws IOException {
        json.beginObject();
        json.name("status");
        if (!enabled) {
            json.value("not_selected");
            json.name("messages").beginArray().endArray();
            json.name("parts").beginArray().endArray();
            json.name("addresses").beginArray().endArray();
            json.endObject();
            return 0;
        }
        json.value(messages != null ? "available" : "unavailable");
        json.name("messages").beginArray();
        int count = 0;
        if (messages != null) {
            int idIndex = messages.getColumnIndex("_id");
            while (idIndex >= 0 && messages.moveToNext()) {
                checkInterrupted();
                if (messages.isNull(idIndex)) continue;
                String ref = String.valueOf(messages.getLong(idIndex));
                int dateIndex = messages.getColumnIndex("date");
                Long date = dateIndex < 0 || messages.isNull(dateIndex) ? null
                        : providerInteger(messages, dateIndex, RowKind.MMS, "date");
                // A provider-generated date on import would change the duplicate key on every restore.
                if (date == null && dateIndex >= 0 && !messages.isNull(dateIndex)) {
                    throw new IOException("invalid MMS date");
                }
                MmsMetadata metadata = new MmsMetadata(ref);
                Uri uri = Uri.parse("content://mms/" + ref + "/part");
                try (Cursor parts = context.getContentResolver().query(uri, null, null, null, "seq ASC")) {
                    if (parts == null) throw new IOException("MMS parts provider unavailable");
                    int before = attachments.excluded;
                    if (attachments.mask != AttachmentFilter.ALL
                            && !keepMms(messages, parts, attachments, progress)) {
                        attachments.skippedMms++;
                        if (progress != null) progress.recordSkipped();
                        continue;
                    }
                    json.beginObject();
                    json.name("ref").value(ref);
                    json.name("row"); writeCursorRow(json, messages, metadata, RowKind.MMS);
                    if (date != null) {
                        long dateMs = mmsSecondsToMillis(date);
                        metadata.add(",\"dateMs\":".length() + Long.toString(dateMs).length());
                        json.name("dateMs").value(dateMs);
                    }
                    boolean changed = attachments.excluded != before;
                    if (changed) {
                        metadata.add(",\"attachmentMask\":".length() + Integer.toString(attachments.mask).length());
                        json.name("attachmentMask").value(attachments.mask);
                    }
                    json.name("parts").beginArray();
                    writeMmsParts(context, json, payload, ref, metadata, attachments, progress, parts, changed);
                    json.endArray();
                } catch (SecurityException | IllegalArgumentException e) {
                    throw new IOException("MMS parts cannot be read", e);
                }
                json.name("addresses").beginArray();
                writeMmsAddresses(context, json, ref, metadata);
                json.endArray();
                writeMmsThreadRecipients(context, json, messages, metadata);
                json.endObject();
                count++;
                if (progress != null) progress.recordWritten();
            }
        }
        json.endArray();
        json.endObject();
        return count;
    }

    private static void writeMmsThreadRecipients(Context context, JsonWriter json, Cursor message,
            MmsMetadata metadata) throws IOException {
        List<String> recipients = readMmsThreadRecipients(context, message);
        if (recipients == null) return;

        int bytes = ",\"threadRecipients\":[]".length() + recipients.size() - 1;
        for (String recipient : recipients) bytes += jsonStringBytes(recipient);
        if (!metadata.tryAdd(bytes)) return;

        json.name("threadRecipients").beginArray();
        for (String recipient : recipients) json.value(recipient);
        json.endArray();
    }

    private static List<String> readMmsThreadRecipients(Context context, Cursor message) {
        try {
            int threadIndex = message.getColumnIndex("thread_id");
            if (threadIndex < 0 || message.isNull(threadIndex)) return null;
            long threadId = message.getLong(threadIndex);
            if (threadId <= 0) return null;

            String ids = querySingleString(context, SIMPLE_CONVERSATIONS_URI, "recipient_ids",
                    "_id=?", new String[] { Long.toString(threadId) });
            // AOSP stores space-separated positive longs (up to 19 digits plus a separator).
            if (ids == null || ids.length() > MAX_THREAD_RECIPIENTS * 20) return null;
            String[] recipientIds = ids.trim().split(" +");
            if (recipientIds.length > MAX_THREAD_RECIPIENTS) return null;

            List<String> recipients = new ArrayList<>(recipientIds.length);
            for (String recipientId : recipientIds) {
                long id = Long.parseLong(recipientId);
                if (id <= 0) return null;
                String address = querySingleString(context,
                        ContentUris.withAppendedId(CANONICAL_ADDRESS_URI, id), "address", null, null);
                if (address == null || address.length() > MAX_THREAD_RECIPIENT_LENGTH
                        || address.trim().isEmpty() || "insert-address-token".equals(address)) {
                    return null;
                }
                recipients.add(address);
            }
            return recipients;
        } catch (RuntimeException unavailable) {
            // Thread recipients are optional; never emit a partially resolved list.
            return null;
        }
    }

    private static String querySingleString(Context context, Uri uri, String column,
            String selection, String[] selectionArgs) {
        try (Cursor cursor = context.getContentResolver().query(uri, new String[] { column },
                selection, selectionArgs, null)) {
            if (cursor == null || !cursor.moveToFirst()) return null;
            int index = cursor.getColumnIndex(column);
            if (index < 0 || cursor.isNull(index)) return null;
            String value = cursor.getString(index);
            return cursor.moveToNext() ? null : value;
        }
    }

    private static String stringColumn(Cursor cursor, String name) {
        int index = cursor.getColumnIndex(name);
        return index >= 0 && cursor.getType(index) == Cursor.FIELD_TYPE_STRING ? cursor.getString(index) : null;
    }

    private static String mmsType(Cursor parts) {
        String type = stringColumn(parts, "ct");
        if (type == null) return null;
        int end = type.indexOf(';');
        return (end < 0 ? type : type.substring(0, end)).trim();
    }

    private static boolean isMessageText(String type) {
        return "text/plain".equalsIgnoreCase(type) || "text/html".equalsIgnoreCase(type);
    }

    // Inspect the same cursor before emitting the parent. SMIL may precede the media it references.
    private static boolean keepMms(Cursor message, Cursor parts, AttachmentCounts attachments,
            ExportProgress progress) throws IOException {
        int before = attachments.excluded;
        boolean hasContent = false;
        while (parts.moveToNext()) {
            checkInterrupted();
            if (progress != null) progress.listener.checkCancelled();
            String type = mmsType(parts);
            if ("application/smil".equalsIgnoreCase(type)) continue;
            if (isMessageText(type)) {
                String text = stringColumn(parts, "text");
                // Some providers expose only the stream ID, without a path or inline text.
                int id = parts.getColumnIndex("_id");
                hasContent |= hasExternalMmsData(parts) || (text == null
                        ? id >= 0 && !parts.isNull(id) : !text.trim().isEmpty());
            } else if (AttachmentFilter.includes(attachments.mask, type)) {
                hasContent = true;
            } else {
                attachments.excluded++;
            }
        }
        parts.moveToPosition(-1);
        if (before == attachments.excluded || hasContent) return true;
        String subject = stringColumn(message, "sub");
        return subject != null && !subject.trim().isEmpty() && !"(no subject)".equalsIgnoreCase(subject.trim());
    }

    private static void writeMmsParts(Context context, JsonWriter json, AttachmentJsonOutput payload,
            String ref, MmsMetadata metadata, AttachmentCounts attachments, ExportProgress progress,
            Cursor cursor, boolean changed) throws IOException {
        while (cursor.moveToNext()) {
            checkInterrupted();
            if (attachments.mask != AttachmentFilter.ALL) {
                String type = mmsType(cursor);
                if ("application/smil".equalsIgnoreCase(type)) {
                    if (changed) continue;
                } else if (!isMessageText(type) && !AttachmentFilter.includes(attachments.mask, type)) {
                    continue;
                }
            }
            metadata.addChild(ref);
            json.beginObject();
            json.name("messageRef").value(ref);
            json.name("row"); writeCursorRow(json, cursor, metadata, RowKind.PROVIDER);
            int id = cursor.getColumnIndex("_id");
            int text = cursor.getColumnIndex("text");
            boolean savedInline = storesMmsPartInline(stringColumn(cursor, "ct"))
                    && text >= 0 && !cursor.isNull(text) && !hasExternalMmsData(cursor);
            boolean saved = id >= 0 && !cursor.isNull(id) && writeProviderData(context, json, payload,
                    Uri.parse("content://mms/part/" + cursor.getLong(id)), metadata, progress);
            if (!saved && !savedInline) {
                metadata.add(",\"attachmentOmitted\":true".length());
                json.name("attachmentOmitted").value(true);
                attachments.omitted++;
            }
            json.endObject();
        }
    }

    public static boolean storesMmsPartInline(String contentType) {
        return "text/plain".equals(contentType) || "application/smil".equals(contentType);
    }

    private static boolean hasExternalMmsData(Cursor cursor) {
        int path = cursor.getColumnIndex("_data");
        if (path < 0 || cursor.isNull(path)) return false;
        String location = cursor.getString(path);
        return location != null && !location.isEmpty();
    }

    private static void writeMmsAddresses(Context context, JsonWriter json, String ref, MmsMetadata metadata)
            throws IOException {
        Uri uri = Uri.parse("content://mms/" + ref + "/addr");
        try (Cursor cursor = context.getContentResolver().query(uri, null, null, null, null)) {
            if (cursor == null) throw new IOException("MMS address provider unavailable");
            while (cursor.moveToNext()) {
                checkInterrupted();
                metadata.addChild(ref);
                json.beginObject();
                json.name("messageRef").value(ref);
                json.name("row"); writeCursorRow(json, cursor, metadata, RowKind.PROVIDER);
                json.endObject();
            }
        } catch (SecurityException | IllegalArgumentException e) {
            throw new IOException("MMS addresses cannot be read", e);
        }
    }

    private static final class MmsMetadata {
        private int bytes;
        private int children;

        MmsMetadata(String ref) {
            // Count wrapper fields, array delimiters and the closing brace conservatively.
            bytes = "{\"ref\":\"\",\"row\":,\"parts\":[],\"addresses\":[]}".length() + ref.length();
        }

        void add(int count) throws IOException {
            if (!tryAdd(count)) throw new MetadataLimitException("MMS metadata is too large");
        }

        boolean tryAdd(int count) {
            if (count > MAX_MMS_METADATA_BYTES - bytes) return false;
            bytes += count;
            return true;
        }

        void addChild(String ref) throws IOException {
            if (++children > MAX_MMS_CHILDREN) throw new MetadataLimitException("MMS has too many parts or addresses");
            // Include a separator even for the first child of each array.
            add(",{\"messageRef\":\"\",\"row\":}".length() + ref.length());
        }
    }

    private static boolean writeProviderData(Context context, JsonWriter json, AttachmentJsonOutput payload,
            Uri uri, MmsMetadata metadata, ExportProgress progress) throws IOException {
        InputStream source;
        try {
            source = context.getContentResolver().openInputStream(uri);
        } catch (IOException | SecurityException | IllegalArgumentException unavailable) {
            return false;
        }
        if (source == null) return false;
        File stage = null;
        boolean sourceClosed = false;
        try {
            try {
                stage = File.createTempFile("libresmsbackup-part-", ".tmp", context.getCacheDir());
            } catch (IOException failure) {
                throw StorageFailure.classify(true, failure);
            }
            try (FileInputStream staged = new FileInputStream(stage)) {
                boolean complete;
                try (FileOutputStream output = new FileOutputStream(stage)) {
                    if (!stage.delete()) throw new IOException("cannot unlink backup attachment stage");
                    complete = stageProviderData(source, output, progress);
                } catch (IOException failure) {
                    throw StorageFailure.classify(true, failure);
                }
                sourceClosed = true;
                try { source.close(); } catch (IOException unavailable) { return false; }
                if (!complete) return false;
                // The reader substitutes offset:length (at most two 19-digit numbers and a colon).
                if (metadata != null) metadata.add(",\"dataBase64\":\"\"".length() + 2 * 19 + 1);
                payload.writeAttachment(json, staged);
                return true;
            }
        } finally {
            if (!sourceClosed) try { source.close(); } catch (IOException ignored) { }
            if (stage != null) stage.delete();
        }
    }

    private static boolean stageProviderData(InputStream input, OutputStream output, ExportProgress progress) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        int remaining = MAX_ATTACHMENT_BYTES;
        try {
            while (true) {
                checkInterrupted();
                if (progress != null) progress.listener.checkCancelled();
                int count;
                try {
                    count = input.read(buffer, 0, Math.min(buffer.length, remaining + 1));
                } catch (IOException unavailable) {
                    return false;
                }
                if (count == -1) return true;
                if (count == 0 || count > remaining) return false;
                output.write(buffer, 0, count);
                remaining -= count;
            }
        } finally {
            Arrays.fill(buffer, (byte) 0);
        }
    }

    private static int writeRcsSection(Context context, JsonWriter json, AttachmentJsonOutput payload,
            boolean enabled, Cursor chats, AttachmentCounts attachments, ExportProgress progress)
            throws IOException {
        json.beginObject();
        if (!enabled) {
            json.name("status").value("not_selected");
            json.name("chats").beginArray().endArray();
            json.name("files").beginArray().endArray();
            json.endObject();
            return 0;
        }
        json.name("status").value(chats != null ? "available" : "unavailable");
        int count = 0;
        json.name("chats").beginArray();
        if (chats != null) while (chats.moveToNext()) {
            checkInterrupted();
            json.beginObject();
            json.name("row"); writeCursorRow(json, chats, null, RowKind.PROVIDER);
            json.endObject();
            count++;
            if (progress != null) progress.recordWritten();
        }
        json.endArray();
        json.name("files").beginArray();
        if (chats != null) {
            try (Cursor files = queryRcsFiles(context)) {
                if (files != null) while (files.moveToNext()) {
                    checkInterrupted();
                    if (attachments.mask != AttachmentFilter.ALL) {
                        if (progress != null) progress.listener.checkCancelled();
                        String mime = stringColumn(files, "content_type");
                        if (mime == null) mime = stringColumn(files, "mime_type");
                        if (mime == null) mime = stringColumn(files, "ct");
                        if (!AttachmentFilter.includes(attachments.mask, mime)) {
                            attachments.excluded++;
                            continue;
                        }
                    }
                    json.beginObject();
                    json.name("row"); writeCursorRow(json, files, null, RowKind.PROVIDER);
                    int id = files.getColumnIndex("_id");
                    if (id < 0 || files.isNull(id) || !writeProviderData(context, json, payload,
                            Uri.parse("content://im/ft/" + files.getLong(id)), null, progress)) {
                        attachments.omitted++;
                    }
                    json.endObject();
                }
            }
        }
        json.endArray();
        json.endObject();
        return count;
    }

    private static Cursor queryRcsFiles(Context context) {
        try {
            return context.getContentResolver().query(RCS_FILE_URI, null, null, null, "date ASC");
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static long mmsSecondsToMillis(long value) {
        return value > 9_999_999_999L ? value : Math.multiplyExact(value, 1000L);
    }

    private static boolean isPartial(Context context, Uri destination) {
        if ("file".equals(destination.getScheme())) {
            String name = destination.getLastPathSegment();
            return name != null && name.endsWith(".partial");
        }
        // SAF document IDs can be opaque; only trust the provider's display name.
        try (Cursor cursor = context.getContentResolver().query(destination,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) return false;
            int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
            String name = index < 0 ? null : cursor.getString(index);
            return name != null && name.endsWith(".partial");
        } catch (SecurityException | IllegalArgumentException | UnsupportedOperationException unavailable) {
            return false;
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("backup interrupted");
    }

    private static OutputStream openDestination(Context context, Uri destination,
            BackupProgressListener listener) throws IOException {
        checkInterrupted();
        OutputStream output = context.getContentResolver().openOutputStream(destination, "wt");
        if (output == null) throw new IOException("cannot open destination");
        return new OutputStream() {
            private long written;
            private long reported;

            @Override public void write(int value) throws IOException {
                write(new byte[]{(byte) value}, 0, 1);
            }

            @Override public void write(byte[] buffer, int offset, int count) throws IOException {
                checkInterrupted();
                output.write(buffer, offset, count);
                written += count;
                if (listener != null && written - reported >= 1024 * 1024) {
                    reported = written;
                    listener.onBytesWritten(written);
                }
            }

            @Override public void flush() throws IOException { output.flush(); }

            @Override public void close() throws IOException {
                output.close();
                if (listener != null && written > reported) listener.onBytesWritten(written);
            }
        };
    }

    private static void copyFileToUri(Context context, File source, Uri destination,
            BackupProgressListener listener) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        try (InputStream input = new FileInputStream(source);
             OutputStream output = openDestination(context, destination, listener)) {
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            output.flush();
        } finally {
            Arrays.fill(buffer, (byte) 0);
        }
    }

    private static final class ExportProgress {
        private final BackupProgressListener listener;
        private int total;
        private int exported;

        ExportProgress(BackupProgressListener listener, Cursor sms, Cursor calls, Cursor mms, Cursor chats)
                throws InterruptedIOException {
            this.listener = listener;
            total = listener.needsTotal()
                    ? Math.toIntExact((long) rowCount(sms) + rowCount(calls) + rowCount(chats) + mmsCount(mms))
                    : -1;
            listener.onProgress(0, total);
        }

        void recordWritten() {
            listener.onProgress(++exported, total);
        }

        void recordSkipped() {
            if (total > 0) listener.onProgress(exported, --total);
        }

        private static int rowCount(Cursor cursor) {
            return cursor == null ? 0 : cursor.getCount();
        }

        private int mmsCount(Cursor cursor) throws InterruptedIOException {
            if (cursor == null) return 0;
            int idIndex = cursor.getColumnIndex("_id");
            if (idIndex < 0) return 0;

            // Validate IDs on the export cursor itself. Only inspect the ID and rewind;
            // Android can page subsequent CursorWindows without keeping all rows in memory.
            int count = 0;
            while (cursor.moveToNext()) {
                checkInterrupted();
                listener.checkCancelled();
                if (!cursor.isNull(idIndex)) count++;
            }
            cursor.moveToPosition(-1);
            return count;
        }
    }

    public static final class BackupSummary {
        public final int smsCount;
        public final int callCount;
        public final int mmsCount;
        public final int rcsCount;
        public final int omittedAttachments;
        public final int excludedAttachments;
        public final int skippedMms;
        public final boolean checkAccess;
        BackupSummary(int smsCount, int callCount, int mmsCount, int rcsCount, AttachmentCounts attachments,
                boolean checkAccess) {
            this.smsCount = smsCount;
            this.callCount = callCount;
            this.mmsCount = mmsCount;
            this.rcsCount = rcsCount;
            this.omittedAttachments = attachments.omitted;
            this.excludedAttachments = attachments.excluded;
            this.skippedMms = attachments.skippedMms;
            this.checkAccess = checkAccess;
        }
    }

    private static final class AttachmentCounts {
        final int mask;
        int omitted;
        int excluded;
        int skippedMms;

        AttachmentCounts(int mask) { this.mask = mask; }
    }

    public static final class MetadataLimitException extends IOException {
        MetadataLimitException(String message) { super(message); }
    }
}
