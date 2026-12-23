package com.ashkanrafiee.libresmsbackup.archive;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.provider.CallLog;

import androidx.test.platform.app.InstrumentationRegistry;

import com.ashkanrafiee.libresmsbackup.data.RestoreEngine;

import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

import junit.framework.TestCase;

public class PreparedRestoreTest extends TestCase {
    // Opt in with -e multiGiB true. Needs > 4 GiB of scratch space; never touches real records.
    public void testCallAfterTwoGiBOfEncryptedAttachmentData() throws Exception {
        if (!"true".equals(InstrumentationRegistry.getArguments().getString("multiGiB"))) return;
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        assertTrue(context.getCacheDir().getUsableSpace() > (5L << 30));
        TestCallLog callLog = new TestCallLog();
        ContentResolver resolver = ContentResolver.wrap(callLog);
        Context restoreContext = new ContextWrapper(context) {
            @Override public ContentResolver getContentResolver() { return resolver; }
        };
        File archive = File.createTempFile("large-preview-", ".lsb.enc", context.getCacheDir());
        try {
            byte[] block = new byte[65536];
            Arrays.fill(block, (byte) 'A');
            try (OutputStream raw = new java.io.BufferedOutputStream(new FileOutputStream(archive));
                 OutputStream output = ArchiveCrypto.openEncrypted(raw, context, password())) {
                output.write("{\"schema\":2,\"rcs\":{\"files\":[".getBytes(StandardCharsets.UTF_8));
                for (int file = 0; file < 32; file++) {
                    if (file != 0) output.write(',');
                    output.write("{\"dataBase64\":\"".getBytes(StandardCharsets.UTF_8));
                    for (int i = 0; i < 1024; i++) output.write(block);
                    output.write("\"}".getBytes(StandardCharsets.UTF_8));
                }
                output.write(("]},\"calls\":[{\"number\":\"5550100\",\"date\":1700000000000,"
                        + "\"duration\":57,\"type\":1}]}").getBytes(StandardCharsets.UTF_8));
            }
            assertTrue(archive.length() > (2L << 30));
            try (ArchiveFormat.PreparedRestore prepared = ArchiveFormat.prepareRestore(
                    context, Uri.fromFile(archive), password())) {
                assertEquals(1, prepared.summary.callsCount);
                assertTrue(archive.delete());
                assertEquals(1, prepared.restore(restoreContext, false, true).callsAdded);
                assertEquals("5550100", callLog.rows.get(0).getAsString("number"));
            }
        } finally {
            archive.delete();
        }
    }

    private static final byte[] PAYLOAD = "{\"schema\":2,\"sms\":[{}],\"calls\":[]}"
            .getBytes(StandardCharsets.UTF_8);

    public void testPreviewCountsPlainAndEncryptedArchives() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        int before = countStaged(context);
        for (boolean encrypted : new boolean[]{false, true}) {
            File archive = File.createTempFile("preview-test-", ".lsb", context.getCacheDir());
            try {
                writeArchive(archive, encrypted);
                char[] password = encrypted ? password() : new char[0];
                try (ArchiveFormat.PreparedRestore prepared =
                             ArchiveFormat.prepareRestore(context, Uri.fromFile(archive), password)) {
                    assertEquals(encrypted, prepared.encrypted);
                    assertEquals(1, prepared.summary.smsCount);
                    assertEquals(0, prepared.summary.callsCount);
                    assertEquals(before, countStaged(context));
                }
                assertTrue(Arrays.equals(password, new char[password.length]));
            } finally {
                archive.delete();
            }
        }
    }

    public void testLargeLegacyEncryptedArchiveRestoresSelectedCallsOnce() throws Exception {
        // This test uses the streaming provider and a wrapped in-process call-log provider.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        TestCallLog callLog = new TestCallLog();
        ContentResolver resolver = ContentResolver.wrap(callLog);
        Context restoreContext = new ContextWrapper(context) {
            @Override public ContentResolver getContentResolver() { return resolver; }
        };
        File archive = File.createTempFile("preview-test-", ".lsb.enc", context.getCacheDir());
        try {
            writeLargeLegacyArchive(archive);
            int before = countStaged(context);
            char[] password = password();
            try (ArchiveFormat.PreparedRestore prepared =
                         ArchiveFormat.prepareRestore(context, Uri.fromFile(archive), password)) {
                assertTrue(prepared.encrypted);
                assertEquals(1, prepared.summary.smsCount);
                assertEquals(1, prepared.summary.callsCount);
                assertEquals(before, countStaged(context));
                assertTrue(callLog.rows.isEmpty());
                assertEquals(1, prepared.restore(restoreContext, false, true).callsAdded);
                assertEquals(1, prepared.restore(restoreContext, false, true).duplicates);
                assertEquals(1, callLog.rows.size());
                assertEquals("5550100", callLog.rows.get(0).getAsString("number"));
            }
            assertEquals(before, countStaged(context));
            assertTrue(Arrays.equals(password, new char[password.length]));
        } finally {
            archive.delete();
        }
    }

    public void testRestoreProgressCountsSelectedRecordsAndSuccessfulInsertions() throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        TestCallLog callLog = new TestCallLog();
        ContentResolver resolver = ContentResolver.wrap(callLog);
        Context restoreContext = new ContextWrapper(context) {
            @Override public ContentResolver getContentResolver() { return resolver; }
        };
        File archive = File.createTempFile("preview-test-", ".lsb", context.getCacheDir());
        try {
            String call = "{\"number\":\"5550100\",\"date\":\"1700000000000.0\",\"duration\":\"\",\"type\":1,"
                    + "\"numbertype\":\"\",\"features\":\"unknown\",\"new\":\" 1.0 \"}";
            String rejectedCall = "{\"number\":\"5550101\",\"date\":1700000000000,\"duration\":57,\"type\":1}";
            String sameCall = "{\"number\":\"5550100\",\"date\":1700000000000,\"duration\":0,\"type\":1}";
            String json = "{\"schema\":2,\"sms\":[{\"body\":\"keep\"}],\"calls\":[" + call + "," + sameCall + "," + rejectedCall + "]}";
            try (OutputStream raw = new FileOutputStream(archive);
                 OutputStream output = ArchiveCrypto.openOutput(raw, null, new char[0], false)) {
                output.write(json.getBytes(StandardCharsets.UTF_8));
            }
            try (ArchiveFormat.PreparedRestore prepared =
                         ArchiveFormat.prepareRestore(context, Uri.fromFile(archive), new char[0])) {
                List<List<Integer>> progress = new ArrayList<>();
                RestoreEngine.RestoreSummary result = prepared.restore(restoreContext, false, true,
                        (completed, total, restored) -> progress.add(Arrays.asList(completed, total, restored)));
                assertEquals(Arrays.asList(
                        Arrays.asList(0, 3, 0),
                        Arrays.asList(1, 3, 1),
                        Arrays.asList(2, 3, 1),
                        Arrays.asList(3, 3, 1)), progress);
                assertEquals(1, result.callsAdded);
                assertEquals(1, result.duplicates);
                assertEquals(1, result.failed);
                assertEquals(1, callLog.rows.size());
                ContentValues restored = callLog.rows.get(0);
                assertFalse(restored.containsKey("numbertype"));
                assertFalse(restored.containsKey("features"));
                assertEquals(Long.valueOf(0), restored.get("duration"));
                assertEquals(Long.valueOf(1), restored.get("new"));
                assertEquals(Long.valueOf(1700000000000L), restored.get("date"));
                restored.put("duration", " "); // Some providers return blanks for zero-length calls.
                assertEquals(2, prepared.restore(restoreContext, false, true).duplicates);
                assertEquals(1, callLog.rows.size());
            }
        } finally {
            archive.delete();
        }
    }

    public void testInvalidFinalTagBlocksProviderQueriesAndWrites() throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        TestCallLog provider = new TestCallLog();
        ContentResolver resolver = ContentResolver.wrap(provider);
        Context guarded = new ContextWrapper(context) {
            @Override public ContentResolver getContentResolver() { return resolver; }
        };
        File archive = File.createTempFile("auth-test-", ".lsb.enc", context.getCacheDir());
        try {
            // A complete, actionable record precedes the damaged end marker.
            try (OutputStream raw = new FileOutputStream(archive);
                 OutputStream output = ArchiveCrypto.openEncrypted(raw, null, password())) {
                output.write(("{\"schema\":2,\"sms\":[],\"calls\":[{\"number\":\"5550100\","
                        + "\"date\":1700000000000,\"duration\":57,\"type\":1}]}").getBytes(StandardCharsets.UTF_8));
            }
            flipLastByte(archive);
            try {
                ArchiveFormat.restore(guarded, Uri.fromFile(archive), password());
                fail("restore must authenticate the entire archive first");
            } catch (java.io.IOException expected) {
                assertTrue(ArchiveCrypto.isAuthenticationFailure(expected));
            }
            assertEquals(0, provider.queries);
            assertTrue(provider.rows.isEmpty());
        } finally {
            archive.delete();
        }
    }

    private static void flipLastByte(File archive) throws Exception {
        try (RandomAccessFile file = new RandomAccessFile(archive, "rw")) {
            long last = file.length() - 1;
            file.seek(last);
            int tagByte = file.readUnsignedByte();
            file.seek(last);
            file.write(tagByte ^ 1);
        }
    }

    public void testTamperedArchiveDoesNotLeaveAStagedPayload() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File archive = File.createTempFile("preview-test-", ".lsb", context.getCacheDir());
        try {
            writeArchive(archive, true);
            flipLastByte(archive);
            int before = countStaged(context);
            char[] password = password();
            try (ArchiveFormat.PreparedRestore ignored =
                         ArchiveFormat.prepareRestore(context, Uri.fromFile(archive), password)) {
                fail("a tampered archive must not be available for restore");
            } catch (java.io.IOException expected) {
                assertTrue(ArchiveCrypto.isAuthenticationFailure(expected));
            }
            assertEquals(before, countStaged(context));
            assertTrue(Arrays.equals(password, new char[password.length]));
        } finally {
            archive.delete();
        }
    }

    private static int countStaged(Context context) {
        String[] files = context.getCacheDir().list((dir, name) -> name.startsWith("libresmsbackup-restore-"));
        assertNotNull(files);
        return files.length;
    }

    private static char[] password() {
        return "preview test password".toCharArray();
    }

    private static void writeArchive(File archive, boolean encrypted) throws Exception {
        try (OutputStream raw = new FileOutputStream(archive);
             OutputStream output = ArchiveCrypto.openOutput(raw, null, password(), encrypted)) {
            output.write(PAYLOAD);
        }
    }

    // Build an LSMBK002 fixture independently of the current writer and its heap-based cap.
    private static void writeLargeLegacyArchive(File archive) throws Exception {
        byte[] header = ("{\"format\":\"LSMBK\",\"version\":2,\"kdf\":{"
                + "\"algorithm\":\"PBKDF2WithHmacSHA256\",\"iterations\":100000,"
                + "\"salt\":\"AAAAAAAAAAAAAAAAAAAAAA==\",\"keyBits\":256},"
                + "\"cipher\":{\"algorithm\":\"AES/GCM/NoPadding\","
                + "\"iv\":\"AAAAAAAAAAAAAAAA\",\"tagBits\":128}}").getBytes(StandardCharsets.UTF_8);
        PBEKeySpec spec = new PBEKeySpec(password(), new byte[16], 100_000, 256);
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding", "BC");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, new byte[12]));
        cipher.updateAAD(header);
        byte[] padding = new byte[32 * 1024];
        Arrays.fill(padding, (byte) ' ');
        try (DataOutputStream output = new DataOutputStream(new FileOutputStream(archive))) {
            output.writeBytes("LSMBK002");
            output.writeByte(2);
            output.writeInt(header.length);
            output.write(header);
            output.write(cipher.update("{\"schema\":2,\"sms\":[{}],".getBytes(StandardCharsets.UTF_8)));
            for (int chunk = 0; chunk < 78 * 32; chunk++) output.write(cipher.update(padding));
            output.write(cipher.doFinal(("\"calls\":[{\"number\":\"5550100\",\"date\":1700000000000,"
                    + "\"duration\":57,\"type\":1}]}").getBytes(StandardCharsets.UTF_8)));
        }
    }

    private static final class TestCallLog extends ContentProvider {
        final List<ContentValues> rows = new ArrayList<>();
        int queries;

        @Override public boolean onCreate() { return true; }

        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args,
                String order) {
            queries++;
            assertEquals(CallLog.Calls.CONTENT_URI, uri);
            MatrixCursor cursor = new MatrixCursor(projection);
            for (ContentValues values : rows) {
                MatrixCursor.RowBuilder row = cursor.newRow();
                for (String column : projection) row.add(values.get(column));
            }
            return cursor;
        }

        @Override public Uri insert(Uri uri, ContentValues values) {
            assertEquals(CallLog.Calls.CONTENT_URI, uri);
            if ("5550101".equals(values.getAsString("number"))) return null;
            rows.add(new ContentValues(values));
            return Uri.withAppendedPath(uri, String.valueOf(rows.size()));
        }

        @Override public String getType(Uri uri) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
            throw new UnsupportedOperationException();
        }
    }
}
