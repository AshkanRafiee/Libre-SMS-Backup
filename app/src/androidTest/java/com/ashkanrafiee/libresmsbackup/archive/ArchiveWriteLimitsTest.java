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
import android.os.ParcelFileDescriptor;

import androidx.test.platform.app.InstrumentationRegistry;

import com.ashkanrafiee.libresmsbackup.data.RestoreEngine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import junit.framework.TestCase;

public class ArchiveWriteLimitsTest extends TestCase {
    private static final Uri DESTINATION = Uri.parse("content://test.archive/output");
    private static final int TOKEN_BYTES = 4 * 1024 * 1024;

    private Context context;
    private TestProvider provider;

    @Override protected void setUp() throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        Context targetContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
        provider = new TestProvider();
        provider.archive = File.createTempFile("archive-limits-", ".lsb", targetContext.getCacheDir());
        ContentResolver resolver = ContentResolver.wrap(provider);
        context = new ContextWrapper(targetContext) {
            @Override public ContentResolver getContentResolver() { return resolver; }
        };
    }

    @Override protected void tearDown() {
        if (provider != null && provider.archive != null) provider.archive.delete();
        if (provider != null && provider.attachment != null) provider.attachment.delete();
    }

    public void testAccessWarningOnlyForRequestedMessages() throws Exception {
        if (context == null) return;
        provider.sms = row(new String[]{"body"}, "visible");
        assertTrue(create().checkAccess);
        provider.calls = new MatrixCursor(new String[]{"number"});
        assertFalse(createWithProgress(false, true).checkAccess);
        provider.sms = row(new String[]{"body"}, "visible");
        provider.mmsRows = new MatrixCursor(new String[]{"_id"});
        assertFalse(create().checkAccess);
    }

    public void testProviderNumericMetadataRoundTrips() throws Exception {
        if (context == null) return;
        provider.sms = row(new String[]{"date", "read", "date_sent"}, "10.0", "", 1.25);
        provider.calls = row(new String[]{"date", "duration", "numbertype", "features"}, "3e1", 5.0, "", "unknown");
        provider.mmsRows = row(new String[]{"_id", "date"}, 1L, "12.0");
        provider.parts = new MatrixCursor(new String[]{"_id"});
        assertEquals(1, createWithProgress(true, true).callCount);
    }

    public void testInvalidIdentityValueCannotReplaceArchive() throws Exception {
        if (context == null) return;
        provider.partial = false;
        byte[] original = {1, 2, 3};
        Files.write(provider.archive.toPath(), original);
        for (Object date : new Object[]{"oops", 1.25, new byte[]{1}}) {
            provider.sms = row(new String[]{"date"}, date);
            try {
                create();
                fail("invalid date exported");
            } catch (IOException expected) { }
            assertTrue(Arrays.equals(original, Files.readAllBytes(provider.archive.toPath())));
        }
        provider.sms = new MatrixCursor(new String[]{"body"});
        provider.mmsRows = row(new String[]{"_id", "date"}, 1L, "");
        try {
            create();
            fail("malformed MMS date lost its duplicate identity");
        } catch (IOException expected) {
            assertEquals("invalid MMS date", expected.getMessage());
        }
        assertTrue(Arrays.equals(original, Files.readAllBytes(provider.archive.toPath())));
    }

    public void testLimitsCountExportedColumnsOnly() throws Exception {
        if (context == null) return;
        provider.sms = wideRow(1024);
        assertEquals(1, create().smsCount);
        assertEquals(1, inspectSmsCount());
        provider.sms = wideRow(1025);
        assertRejected("backup object has too many fields");
    }

    public void testTokenLimitCountsUtf8JsonEscapesAndClosingQuote() throws Exception {
        if (context == null) return;
        // U+2028 uses six escaped bytes, é uses two, 😀 uses four, and the closing quote uses one.
        String atLimit = repeated('a', TOKEN_BYTES - 13) + "\u2028é😀";
        provider.sms = row(new String[]{"body"}, atLimit);
        assertEquals(1, create().smsCount);
        assertEquals(1, inspectSmsCount());
        provider.sms = row(new String[]{"body"}, atLimit + "a");
        assertRejected("backup metadata value is too large");
    }

    public void testInlineBlobMustFitInOneTokenAfterBase64Encoding() throws Exception {
        if (context == null) return;
        provider.sms = row(new String[]{"blob"}, new byte[3 * 1024 * 1024]);
        assertRejected("backup metadata value is too large");
    }

    public void testIndividuallyValidTokensCanExceedSmsRowBudget() throws Exception {
        if (context == null) return;
        String body = repeated('a', TOKEN_BYTES - 1);
        provider.sms = row(new String[]{"body", "extra"}, body, body);
        assertRejected("backup row is too large");
    }

    public void testMmsMetadataBudgetIncludesChildWrappers() throws Exception {
        if (context == null) return;
        // The two encoded rows fit on their own; the MMS wrappers put them over the limit.
        String body = repeated('a', TOKEN_BYTES - "{\"text\":\"\"}".length());
        MatrixCursor parts = new MatrixCursor(new String[]{"text"});
        parts.addRow(new Object[]{body});
        parts.addRow(new Object[]{body});
        provider.mms = true;
        provider.parts = parts;
        assertRejected("MMS metadata is too large");
    }

    public void testMmsCountsPartsAndAddressesTogether() throws Exception {
        if (context == null) return;
        provider.mms = true;
        provider.parts = children("ct", "text/plain", 2048);
        provider.addresses = children("address", "5550100", 2048);
        assertEquals(1, create().mmsCount);
        try (ArchiveFormat.PreparedRestore prepared =
                     ArchiveFormat.prepareRestore(context, DESTINATION, new char[0])) {
            assertEquals(1, prepared.summary.mmsCount);
        }
        provider.parts = children("ct", "text/plain", 2048);
        provider.addresses = children("address", "5550100", 2049);
        assertRejected("MMS has too many parts or addresses");
    }

    public void testMmsAttachmentExemptFromMetadataTokenAndByteLimits() throws Exception {
        if (context == null) return;
        provider.mms = true;
        provider.parts = row(new String[]{"_id", "ct"}, 1L, "image/png");
        provider.attachment = File.createTempFile("archive-attachment-", ".bin", context.getCacheDir());
        try (RandomAccessFile file = new RandomAccessFile(provider.attachment, "rw")) {
            file.setLength(64L * 1024 * 1024);
        }
        ArchiveFormat.BackupSummary summary = create();
        assertEquals(1, summary.mmsCount);
        assertEquals(0, summary.omittedAttachments);
        assertTrue(provider.archive.length() > 85L * 1024 * 1024);
        try (ArchiveFormat.PreparedRestore prepared =
                     ArchiveFormat.prepareRestore(context, DESTINATION, new char[0])) {
            assertEquals(1, prepared.summary.mmsCount);
        }
        try (RandomAccessFile file = new RandomAccessFile(provider.attachment, "rw")) {
            file.setLength(64L * 1024 * 1024 + 1);
        }
        MatrixCursor parts = new MatrixCursor(new String[]{"_id", "ct", "text", "_data"});
        parts.addRow(new Object[]{1L, "image/png", null, null});
        parts.addRow(new Object[]{2L, "text/plain", "", null});
        parts.addRow(new Object[]{3L, "image/jpeg", null, null});
        parts.addRow(new Object[]{4L, "text/plain", null, null});
        parts.addRow(new Object[]{5L, "text/plain", "", "attachment"});
        provider.parts = parts;
        summary = create();
        assertEquals(4, summary.omittedAttachments);
        try (ArchiveFormat.PreparedRestore prepared =
                     ArchiveFormat.prepareRestore(context, DESTINATION, new char[0])) {
            assertEquals(1, prepared.summary.mmsCount);
        }
    }

    public void testMmsExportsResolvedConversationAddressesWithoutLocalIds() throws Exception {
        if (context == null) return;
        provider.mms = true;
        provider.conversation = true;
        provider.parts = new MatrixCursor(new String[]{"ct"});
        assertEquals(1, create().mmsCount);
        String archive = new String(Files.readAllBytes(provider.archive.toPath()), StandardCharsets.UTF_8);
        assertTrue(archive.contains("\"threadRecipients\":[\"2025550101\",\"2025550102\"]"));
        assertFalse(archive.contains("\"thread_id\""));
        try (ArchiveFormat.PreparedRestore prepared =
                     ArchiveFormat.prepareRestore(context, DESTINATION, new char[0])) {
            assertEquals(1, prepared.summary.mmsCount);
        }
    }

    public void testUnreadableFileBackedInlineMmsIsNotRestoredAsBlankText() throws Exception {
        if (context == null) return;
        provider.mms = true;
        provider.parts = row(new String[]{"_id", "ct", "text", "_data"}, 2L, "text/plain", "", "provider-file");
        assertEquals(1, create().omittedAttachments);
        try (ArchiveFormat.PreparedRestore prepared =
                     ArchiveFormat.prepareRestore(context, DESTINATION, new char[0])) {
            RestoreEngine.RestoreSummary restored = prepared.restore(context, true, false);
            assertEquals(0, restored.mmsAdded);
            assertEquals(1, restored.failed);
            assertEquals(0, provider.inserts);
        }
    }

    public void testEncryptedAttachmentPaddingAndMissingValues() throws Exception {
        if (context == null) return;
        provider.mms = true;
        provider.attachment = File.createTempFile("archive-attachment-", ".bin", context.getCacheDir());
        for (byte[] bytes : new byte[][]{{'a', 'b'}, {}}) {
            Files.write(provider.attachment.toPath(), bytes);
            MatrixCursor parts = new MatrixCursor(new String[]{"_id", "ct"});
            parts.addRow(new Object[]{1L, "application/octet-stream"});
            parts.addRow(new Object[]{2L, "application/octet-stream"});
            provider.parts = parts;
            ArchiveFormat.BackupSummary summary = ArchiveFormat.create(
                    context, DESTINATION, "fixture-pass".toCharArray(), true, true, false);
            assertEquals(1, summary.omittedAttachments);
            ByteArrayOutputStream plaintext = new ByteArrayOutputStream();
            try (FileInputStream input = new FileInputStream(provider.archive)) {
                assertTrue(ArchiveCrypto.stagePayload(input, plaintext, "fixture-pass".toCharArray()));
            }
            String json = new String(plaintext.toByteArray(), StandardCharsets.UTF_8);
            String value = bytes.length == 0 ? "" : "YWI=";
            assertTrue(json.contains("\"dataBase64\":\"" + value + "\""));
            assertEquals(json.indexOf("\"dataBase64\""), json.lastIndexOf("\"dataBase64\""));
        }
    }

    public void testFilterKeepsFileBackedTextWithoutOpeningRemovedParts() throws Exception {
        if (context == null) return;
        provider.mmsRows = row(new String[]{"_id", "date"}, 1L, 123L);
        provider.attachment = File.createTempFile("archive-text-", ".txt", context.getCacheDir());
        Files.write(provider.attachment.toPath(), new byte[]{'a', 'b'});
        MatrixCursor parts = row(new String[]{"_id", "ct", "text", "_data"},
                2L, "application/smil", "stale presentation", null);
        parts.addRow(new Object[]{1L, "text/plain", "", "provider-file"});
        parts.addRow(new Object[]{3L, "image/png", repeated('x', TOKEN_BYTES), null});
        provider.parts = parts;
        ArchiveFormat.BackupSummary summary = createFiltered(0);
        assertEquals(1, summary.mmsCount);
        assertEquals(1, summary.excludedAttachments);
        assertEquals(0, summary.skippedMms);
        assertEquals(0, summary.omittedAttachments);
        assertEquals(Collections.singletonList("content://mms/part/1"), provider.opened);
        String archive = new String(Files.readAllBytes(provider.archive.toPath()), StandardCharsets.UTF_8);
        assertTrue(archive.contains("\"dateMs\":123000,\"attachmentMask\":0,\"parts\":["));
        assertTrue(archive.contains("\"dataBase64\":\"YWI=\""));
        assertFalse(archive.contains("image/png"));
        assertFalse(archive.contains("smil"));
        try (ArchiveFormat.PreparedRestore prepared = ArchiveFormat.prepareRestore(context, DESTINATION, new char[0])) {
            assertEquals(1, prepared.summary.mmsCount);
        }
    }

    public void testEncryptedFilterExcludesAttachedDocumentsAndKeepsInlineCaptions() throws Exception {
        if (context == null) return;
        provider.mmsRows = row(new String[]{"_id", "date"}, 1L, 123L);
        MatrixCursor parts = row(new String[]{"_id", "ct", "cd", "text"},
                1L, "text/plain", "Attachment; filename=notes.txt", "private");
        parts.addRow(new Object[]{2L, "text/html", "attachment", "document"});
        parts.addRow(new Object[]{3L, "application/smil", "attachment", "standalone"});
        parts.addRow(new Object[]{null, "Text/Plain; charset=utf-8", "inline", "caption"});
        parts.addRow(new Object[]{null, "text/html", null, "formatted"});
        provider.parts = parts;
        String password = "fixture-pass";
        ArchiveFormat.BackupSummary summary = ArchiveFormat.create(context, DESTINATION, password.toCharArray(), true,
                true, false, false, null, 0);
        assertTrue(provider.opened.isEmpty());
        assertEquals(3, summary.excludedAttachments);
        assertEquals(0, summary.omittedAttachments);
        try (ArchiveFormat.PreparedRestore prepared = ArchiveFormat.prepareRestore(context, DESTINATION, password.toCharArray())) {
            assertTrue(prepared.encrypted);
            assertEquals(1, prepared.summary.mmsCount);
        }
    }

    public void testFilterSkipsEmptyMmsAndAdjustsProgress() throws Exception {
        if (context == null) return;
        provider.mmsRows = row(new String[]{"_id", "sub"}, 1L, "  ");
        MatrixCursor parts = row(new String[]{"_id", "ct", "text"}, 1L, "video/mp4", null);
        parts.addRow(new Object[]{2L, "text/plain", "  "});
        parts.addRow(new Object[]{3L, "application/smil", "presentation"});
        provider.parts = parts;
        List<String> progress = new ArrayList<>();
        ArchiveFormat.BackupSummary summary = ArchiveFormat.create(context, DESTINATION, null, false,
                true, false, false, (done, total) -> progress.add(done + "/" + total), 0);
        assertEquals(Arrays.asList("0/1", "0/0"), progress);
        assertEquals(0, summary.mmsCount);
        assertEquals(1, summary.skippedMms);
        assertEquals(1, summary.excludedAttachments);
        assertEquals(0, summary.omittedAttachments);
        assertTrue(provider.opened.isEmpty());
        assertFalse(provider.queries.contains("content://mms/1/addr"));
        assertTrue(parts.isClosed());
    }

    public void testFilterMediaOnlyMmsKeepsOnlySelectedTypes() throws Exception {
        if (context == null) return;
        provider.mms = true;
        provider.parts = row(new String[]{"_id", "ct"}, 2L, "video/mp4");
        assertEquals(1, createFiltered(AttachmentFilter.IMAGES).skippedMms);
        assertTrue(provider.opened.isEmpty());
        MatrixCursor parts = row(new String[]{"_id", "ct"}, 2L, "video/mp4");
        parts.addRow(new Object[]{1L, "image/jpeg"});
        provider.parts = parts;
        ArchiveFormat.BackupSummary summary = createFiltered(AttachmentFilter.IMAGES);
        assertEquals(1, summary.mmsCount);
        assertEquals(1, summary.excludedAttachments);
        assertEquals(1, summary.omittedAttachments);
        assertEquals(Collections.singletonList("content://mms/part/1"), provider.opened);
    }

    public void testFilterPreservesSubjectAndUnchangedPresentation() throws Exception {
        if (context == null) return;
        provider.mmsRows = row(new String[]{"_id", "sub"}, 1L, "Meeting tomorrow");
        provider.parts = row(new String[]{"_id", "ct"}, 1L, "audio/mpeg");
        assertEquals(1, createFiltered(0).mmsCount);
        String archive = new String(Files.readAllBytes(provider.archive.toPath()), StandardCharsets.UTF_8);
        assertTrue(archive.contains("Meeting tomorrow"));
        assertTrue(archive.contains("\"attachmentMask\":0,\"parts\":[]"));
        provider.mmsRows = row(new String[]{"_id"}, 1L);
        MatrixCursor parts = row(new String[]{"ct", "text"}, "application/smil", "presentation");
        parts.addRow(new Object[]{"text/plain", "message"});
        provider.parts = parts;
        assertEquals(0, createFiltered(0).excludedAttachments);
        archive = new String(Files.readAllBytes(provider.archive.toPath()), StandardCharsets.UTF_8);
        assertTrue(archive.contains("presentation"));
        assertTrue(archive.contains("message"));
        assertFalse(archive.contains("attachmentMask"));
    }

    public void testFilterRcsFilesKeepsChatsAndCountsOnlyAttemptedFailures() throws Exception {
        if (context == null) return;
        provider.rcs = true;
        MatrixCursor files = row(new String[]{"_id", "content_type", "name"}, 1L, "image/jpeg", "photo");
        files.addRow(new Object[]{2L, null, "unknown file"});
        provider.files = files;
        ArchiveFormat.BackupSummary summary = createFiltered(AttachmentFilter.IMAGES);
        assertEquals(1, summary.rcsCount);
        assertEquals(1, summary.excludedAttachments);
        assertEquals(1, summary.omittedAttachments);
        assertEquals(Collections.singletonList("content://im/ft/1"), provider.opened);
        String archive = new String(Files.readAllBytes(provider.archive.toPath()), StandardCharsets.UTF_8);
        assertTrue(archive.contains("photo"));
        assertFalse(archive.contains("unknown file"));
    }

    private ArchiveFormat.BackupSummary createFiltered(int mask) throws Exception {
        return ArchiveFormat.create(context, DESTINATION, null, false, true, false, false, null, mask);
    }

    public void testUnavailableRcsFileCountsAsOmittedAttachment() throws Exception {
        if (context == null) return;
        provider.rcs = true;
        ArchiveFormat.BackupSummary summary = create();
        assertEquals(1, summary.rcsCount);
        assertEquals(1, summary.omittedAttachments);
        try (ArchiveFormat.PreparedRestore prepared =
                     ArchiveFormat.prepareRestore(context, DESTINATION, new char[0])) {
            assertEquals(1, prepared.summary.rcsCount);
        }
    }

    public void testBackupProgressCountsBothScopesAndExcludesNestedRecords() throws Exception {
        if (context == null) return;
        provider.sms = children("body", "SMS message", 2);
        provider.calls = children("number", "2025550100", 2);
        MatrixCursor messages = new MatrixCursor(new String[]{"_id"});
        messages.addRow(new Object[]{null});
        messages.addRow(new Object[]{1L});
        messages.addRow(new Object[]{null});
        provider.mmsRows = messages;
        provider.parts = row(new String[]{"ct", "text"}, "text/plain", "MMS text");
        provider.addresses = row(new String[]{"address"}, "2025550101");
        provider.rcs = true;

        ArchiveFormat.BackupSummary summary = createWithProgress(true, true);
        assertEquals(2, summary.smsCount);
        assertEquals(2, summary.callCount);
        assertEquals(1, summary.mmsCount);
        assertEquals(1, summary.rcsCount);
        assertEquals(1, summary.omittedAttachments);
        for (String uri : Arrays.asList("content://sms", "content://call_log/calls",
                "content://mms", "content://im/chat", "content://im/ft")) {
            assertEquals(uri, 1, Collections.frequency(provider.queries, uri));
        }
        assertTrue(messages.isClosed());
    }

    public void testBackupProgressMessagesOnly() throws Exception {
        if (context == null) return;
        provider.sms = row(new String[]{"body"}, "SMS message");
        provider.mmsRows = row(new String[]{"body"}, "MMS without an ID column");
        provider.rcs = true;

        ArchiveFormat.BackupSummary summary = createWithProgress(true, false);
        assertEquals(1, summary.smsCount);
        assertEquals(0, summary.callCount);
        assertEquals(0, summary.mmsCount);
        assertEquals(1, summary.rcsCount);
        assertFalse(provider.queries.contains("content://call_log/calls"));
    }

    public void testBackupProgressCallsOnly() throws Exception {
        if (context == null) return;
        provider.calls = children("number", "2025550100", 3);

        ArchiveFormat.BackupSummary summary = createWithProgress(false, true);
        assertEquals(0, summary.smsCount);
        assertEquals(3, summary.callCount);
        assertEquals(0, summary.mmsCount);
        assertEquals(0, summary.rcsCount);
        assertEquals(Collections.singletonList("content://call_log/calls"), provider.queries);
    }

    public void testBackupProgressWithUnavailableOptionalProviders() throws Exception {
        if (context == null) return;
        provider.rcsDenied = true;

        ArchiveFormat.BackupSummary summary = createWithProgress(true, false);
        assertEquals(0, summary.smsCount);
        assertEquals(0, summary.mmsCount);
        assertEquals(0, summary.rcsCount);
        String archive = new String(Files.readAllBytes(provider.archive.toPath()), StandardCharsets.UTF_8);
        assertTrue(archive.contains("\"mms\":{\"status\":\"unavailable\""));
        assertTrue(archive.contains("\"rcs\":{\"status\":\"unavailable\""));
    }

    public void testBackupProgressEncryptedWithRestrictedAccessCheck() throws Exception {
        if (context == null) return;
        provider.sms = row(new String[]{"body"}, "SMS message");
        List<String> restrictedChecks = new ArrayList<>();
        Context fakeAccess = new ContextWrapper(context) {
            @Override public Object getSystemService(String name) {
                if (!Context.APP_OPS_SERVICE.equals(name)) return super.getSystemService(name);
                assertTrue(provider.queries.isEmpty());
                restrictedChecks.add(name);
                return null; // Exercise the guard without reading or changing the device's SMS access.
            }
        };
        char[] password = "fixture-pass".toCharArray();
        List<String> progress = new ArrayList<>();
        ArchiveFormat.BackupSummary summary = ArchiveFormat.create(fakeAccess, DESTINATION, password,
                true, true, false, true, (exported, total) -> progress.add(exported + "/" + total));
        assertEquals(Collections.singletonList(Context.APP_OPS_SERVICE), restrictedChecks);
        assertEquals(Arrays.asList("0/1", "1/1"), progress);
        assertEquals(1, summary.smsCount);
        assertTrue(Arrays.equals(new char[password.length], password));
        try (ArchiveFormat.PreparedRestore prepared =
                     ArchiveFormat.prepareRestore(context, DESTINATION, "fixture-pass".toCharArray())) {
            assertTrue(prepared.encrypted);
            assertEquals(summary.smsCount, prepared.summary.smsCount);
        }
    }

    public void testPartialStreamsBeforeExportCompletesAndReportsDestinationBytes() throws Exception {
        if (context == null) return;
        provider.sms = row(new String[]{"body"}, repeated('a', 2 * 1024 * 1024));
        Context noCache = new ContextWrapper(context) {
            @Override public File getCacheDir() { throw new AssertionError("unexpected archive stage"); }
        };
        List<Long> bytes = new ArrayList<>();
        ArchiveFormat.create(noCache, DESTINATION, null, false, true, false, false,
                new ArchiveFormat.BackupProgressListener() {
                    @Override public void onProgress(int exported, int total) {
                        if (exported == 1) assertTrue(provider.archive.length() >= 1024 * 1024);
                    }
                    @Override public void onBytesWritten(long written) { bytes.add(written); }
                });
        assertTrue(bytes.size() >= 2 && bytes.size() <= 3);
        assertEquals(provider.archive.length(), bytes.get(bytes.size() - 1).longValue());
        assertEquals(1, inspectSmsCount());
    }

    public void testQueuedBackupChecksCancellationBeforeOpeningDestination() throws Exception {
        if (context == null) return;
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FutureTask<ArchiveFormat.BackupSummary> active = new FutureTask<>(() ->
                ArchiveFormat.create(context, DESTINATION, null, false, true, false, false, (done, total) -> {
                    started.countDown();
                    try {
                        assertTrue(release.await(15, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        throw new AssertionError(interrupted);
                    }
                }));
        new Thread(active).start();
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            char[] password = "queued".toCharArray();
            FutureTask<Void> queued = new FutureTask<>(() -> {
                try {
                    ArchiveFormat.create(null, DESTINATION, password, true, true, false, false,
                            new ArchiveFormat.BackupProgressListener() {
                                int checks;
                                @Override public void onProgress(int done, int total) { fail(); }
                                @Override public void checkCancelled() {
                                    if (++checks == 2) throw new CancellationException();
                                }
                            });
                    fail("queued backup ignored cancellation");
                } catch (CancellationException expected) { }
                return null;
            });
            new Thread(queued).start();
            queued.get(5, TimeUnit.SECONDS);
            assertTrue(Arrays.equals(new char[password.length], password));
        } finally {
            release.countDown();
            active.get(5, TimeUnit.SECONDS);
        }
        assertEquals(0, inspectSmsCount());
    }

    public void testCancelWhileStagingOrEncryptingAnAttachment() throws Exception {
        if (context == null) return;
        provider.mms = true;
        provider.attachment = File.createTempFile("cancel-attachment-", ".bin", context.getCacheDir());
        try (RandomAccessFile file = new RandomAccessFile(provider.attachment, "rw")) {
            file.setLength(3L << 20);
        }
        for (boolean duringStage : new boolean[]{true, false}) {
            provider.parts = row(new String[]{"_id", "ct"}, 1L, "image/png");
            char[] password = "fixture-pass".toCharArray();
            try {
                ArchiveFormat.create(context, DESTINATION, password, true, true, false, false,
                        new ArchiveFormat.BackupProgressListener() {
                            int checks;
                            @Override public void onProgress(int exported, int total) {}
                            @Override public void checkCancelled() {
                                if (duringStage && ++checks == 5) throw new java.util.concurrent.CancellationException();
                            }
                            @Override public void onBytesWritten(long bytes) {
                                if (!duringStage && bytes >= (1L << 20)) throw new java.util.concurrent.CancellationException();
                            }
                        });
                fail("cancelled backup returned success");
            } catch (java.util.concurrent.CancellationException expected) {
                assertEquals(duringStage, provider.archive.length() < (1L << 20));
                assertTrue(Arrays.equals(new char[password.length], password));
            }
        }
    }

    public void testInterruptedPartialFailsEvenAfterLastRecord() throws Exception {
        if (context == null) return;
        provider.sms = row(new String[]{"body"}, "last message");
        char[] password = "fixture-pass".toCharArray();
        try {
            ArchiveFormat.create(context, DESTINATION, password, true, true, false, false,
                    (exported, total) -> { if (exported == 1) Thread.currentThread().interrupt(); });
            fail("interrupted backup returned success");
        } catch (InterruptedIOException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertTrue(provider.sms.isClosed());
        assertTrue(Arrays.equals(new char[password.length], password));
    }

    public void testPartialDestinationWriteFailurePropagates() throws Exception {
        if (context == null) return;
        provider.readOnly = true;
        provider.sms = row(new String[]{"body"}, "message");
        try {
            create();
            fail("failed destination write returned success");
        } catch (IOException expected) {
            assertTrue(provider.sms.isClosed());
            assertEquals(0L, provider.archive.length());
        }
    }

    public void testBackupProgressDoesNotAdvanceForFailedRecordOrPublishPartialArchive() throws Exception {
        if (context == null) return;
        MatrixCursor messages = new MatrixCursor(new String[]{"body"});
        messages.addRow(new Object[]{repeated('a', 64 * 1024)});
        messages.addRow(new Object[]{repeated('a', TOKEN_BYTES)});
        provider.sms = messages;
        List<String> progress = new ArrayList<>();
        try {
            ArchiveFormat.create(context, DESTINATION, null, false, true, false, false,
                    (exported, total) -> progress.add(exported + "/" + total));
            fail("writer published an archive exceeding its restore limits");
        } catch (ArchiveFormat.MetadataLimitException expected) {
            assertEquals("backup metadata value is too large", expected.getMessage());
        }
        assertEquals(Arrays.asList("0/2", "1/2"), progress);
        assertTrue(messages.isClosed());
        assertTrue(provider.archive.length() > 0);
        assertEquals(0, provider.inserts);
    }

    private ArchiveFormat.BackupSummary create() throws Exception {
        return ArchiveFormat.create(context, DESTINATION, null, false, true, false);
    }

    private ArchiveFormat.BackupSummary createWithProgress(boolean includeSms, boolean includeCalls)
            throws Exception {
        List<String> progress = new ArrayList<>();
        ArchiveFormat.BackupSummary summary = ArchiveFormat.create(context, DESTINATION, null,
                false, includeSms, includeCalls, false,
                (exported, total) -> progress.add(exported + "/" + total));
        int total = summary.smsCount + summary.callCount + summary.mmsCount + summary.rcsCount;
        assertEquals(total + 1, progress.size());
        for (int exported = 0; exported <= total; exported++) {
            assertEquals(exported + "/" + total, progress.get(exported));
        }
        try (ArchiveFormat.PreparedRestore prepared =
                     ArchiveFormat.prepareRestore(context, DESTINATION, new char[0])) {
            assertEquals(summary.smsCount, prepared.summary.smsCount);
            assertEquals(summary.callCount, prepared.summary.callsCount);
            assertEquals(summary.mmsCount, prepared.summary.mmsCount);
            assertEquals(summary.rcsCount, prepared.summary.rcsCount);
        }
        return summary;
    }

    private int inspectSmsCount() throws Exception {
        try (ArchiveFormat.PreparedRestore prepared =
                     ArchiveFormat.prepareRestore(context, DESTINATION, new char[0])) {
            return prepared.summary.smsCount;
        }
    }

    private void assertRejected(String message) throws Exception {
        provider.partial = false;
        byte[] original = {1, 2, 3};
        Files.write(provider.archive.toPath(), original);
        try {
            create();
            fail("writer published an archive exceeding its restore limits");
        } catch (ArchiveFormat.MetadataLimitException expected) {
            assertEquals(message, expected.getMessage());
        }
        assertTrue(Arrays.equals(original, Files.readAllBytes(provider.archive.toPath())));
    }

    private static MatrixCursor wideRow(int exportedFields) {
        String[] columns = new String[exportedFields + 1];
        columns[0] = "_id";
        for (int i = 1; i < columns.length; i++) columns[i] = "column" + i;
        return row(columns, new Object[columns.length]);
    }

    private static MatrixCursor row(String[] columns, Object... values) {
        MatrixCursor cursor = new MatrixCursor(columns);
        cursor.addRow(values);
        return cursor;
    }

    private static MatrixCursor children(String field, String value, int count) {
        MatrixCursor cursor = new MatrixCursor(new String[]{field}, count);
        for (int i = 0; i < count; i++) cursor.addRow(new Object[]{value});
        return cursor;
    }

    private static String repeated(char value, int count) {
        char[] characters = new char[count];
        Arrays.fill(characters, value);
        return new String(characters);
    }

    private static final class TestProvider extends ContentProvider {
        File archive;
        boolean partial = true;
        boolean readOnly;
        File attachment;
        final List<String> queries = new ArrayList<>();
        final List<String> opened = new ArrayList<>();
        Cursor files;
        Cursor sms;
        Cursor calls;
        Cursor mmsRows;
        Cursor parts;
        Cursor addresses;
        boolean mms;
        boolean conversation;
        boolean rcs;
        boolean rcsDenied;
        int inserts;

        @Override public boolean onCreate() { return true; }

        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args,
                String order) {
            if (DESTINATION.equals(uri)) return row(projection, partial ? "backup.lsb.partial" : "backup.lsb");
            queries.add(uri.toString());
            switch (uri.toString()) {
                case "content://sms": return sms == null ? new MatrixCursor(new String[]{"body"}) : sms;
                case "content://call_log/calls": return calls;
                case "content://mms":
                    if (projection != null) return new MatrixCursor(projection);
                    if (mmsRows != null) return mmsRows;
                    if (!mms) return null;
                    return conversation ? row(new String[]{"_id", "thread_id"}, 1L, 99L)
                            : row(new String[]{"_id"}, 1L);
                case "content://mms-sms/conversations?simple=true":
                    return row(new String[]{"recipient_ids"}, "100 101");
                case "content://mms-sms/canonical-address/100":
                    return row(new String[]{"address"}, "2025550101");
                case "content://mms-sms/canonical-address/101":
                    return row(new String[]{"address"}, "2025550102");
                case "content://im/chat":
                    if (rcsDenied) throw new SecurityException("RCS provider is not accessible");
                    return rcs ? row(new String[]{"body", "address"}, "RCS message", "2025550103") : null;
                case "content://im/ft":
                    if (files != null) return files;
                    return rcs ? row(new String[]{"_id"}, 1L) : null;
                case "content://mms/1/part": return parts;
                case "content://mms/1/addr":
                    return addresses == null ? new MatrixCursor(new String[]{"address"}) : addresses;
                default: return null;
            }
        }

        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            if (DESTINATION.equals(uri)) return ParcelFileDescriptor.open(archive,
                    readOnly ? ParcelFileDescriptor.MODE_READ_ONLY : ParcelFileDescriptor.parseMode(mode));
            opened.add(uri.toString());
            if ("content://mms/part/1".equals(uri.toString()) && attachment != null)
                return ParcelFileDescriptor.open(attachment, ParcelFileDescriptor.MODE_READ_ONLY);
            throw new FileNotFoundException();
        }

        @Override public String getType(Uri uri) { return null; }
        @Override public Uri insert(Uri uri, ContentValues values) {
            inserts++;
            throw new UnsupportedOperationException();
        }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
            throw new UnsupportedOperationException();
        }
        @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    }
}
