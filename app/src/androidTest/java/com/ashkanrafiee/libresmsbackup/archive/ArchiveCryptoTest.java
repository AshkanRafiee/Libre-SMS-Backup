package com.ashkanrafiee.libresmsbackup.archive;

import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.InterruptedIOException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import junit.framework.TestCase;

/** Format-level tests that do not touch the SMS or call-log providers. */
public class ArchiveCryptoTest extends TestCase {
    public void testRoundTripAuthenticatesPayload() throws Exception {
        byte[] original = "private records stay authenticated".getBytes(StandardCharsets.UTF_8);
        byte[] archive = ArchiveCrypto.encryptForTest(original, "correct horse battery staple".toCharArray());
        byte[] restored = ArchiveCrypto.decryptForTest(archive, "correct horse battery staple".toCharArray());
        assertTrue(Arrays.equals(original, restored));
    }

    public void testWrongPasswordAndTamperingAreRejected() throws Exception {
        byte[] archive = ArchiveCrypto.encryptForTest(new byte[] {1, 2, 3, 4}, "password-123".toCharArray());
        try {
            ArchiveCrypto.decryptForTest(archive, "password-124".toCharArray());
            fail("wrong password must fail authentication");
        } catch (Exception expected) { assertTrue(ArchiveCrypto.isAuthenticationFailure(expected)); }

        archive[archive.length - 1] ^= 1;
        try {
            ArchiveCrypto.decryptForTest(archive, "password-123".toCharArray());
            fail("tampering must fail authentication");
        } catch (Exception expected) { assertTrue(ArchiveCrypto.isAuthenticationFailure(expected)); }
    }

    public void testExplicitlyUnencryptedArchiveCanBeReadWithoutPassword() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        OutputStream payload = ArchiveCrypto.openOutput(output, null, null, false);
        payload.write("readable test archive".getBytes(StandardCharsets.UTF_8));
        payload.close();
        ByteArrayOutputStream restoredOutput = new ByteArrayOutputStream();
        assertFalse(ArchiveCrypto.stagePayload(new ByteArrayInputStream(output.toByteArray()),
                restoredOutput, new char[0]));
        assertEquals("readable test archive", new String(restoredOutput.toByteArray(), StandardCharsets.UTF_8));
    }

    public void testHeaderReportsWhetherPasswordIsRequired() throws Exception {
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        OutputStream plainPayload = ArchiveCrypto.openOutput(plain, null, null, false);
        plainPayload.close();
        assertFalse(ArchiveCrypto.requiresPassword(new ByteArrayInputStream(plain.toByteArray())));

        byte[] encrypted = ArchiveCrypto.encryptForTest(new byte[] {1}, "password-123".toCharArray());
        assertTrue(ArchiveCrypto.requiresPassword(new ByteArrayInputStream(encrypted)));
    }

    public void testHeaderDepthCountsContainersButNotEscapedStringContents() throws Exception {
        String metadata = "\"quoted: \\\" [[[[[[[[[[{{{{ \\u0022 trailing slash: \\\\\"";
        for (int version : new int[] {2, 3}) {
            String prefix = headerPrefix(version) + "\"label\":" + metadata + ",\"extra\":";
            assertInvalidHeader(containerHeader(version, prefix + "[[[[[[{\"x\":[]}]]]]]]}"));
            byte[] boundary = containerHeader(version, prefix + "[[[[[[{\"x\":-1.5e+2}]]]]]]} \n");
            assertEquals(version == 3, ArchiveCrypto.requiresPassword(new ByteArrayInputStream(boundary)));

            StringBuilder deep = new StringBuilder();
            for (int i = 0; i < 6000; i++) deep.append('[');
            assertInvalidHeader(containerHeader(version, prefix + deep));
            for (int i = 0; i < 6000; i++) deep.append(']');
            assertInvalidHeader(containerHeader(version, prefix + deep + "}"));
            // A quote inside a lenient comment or single-quoted string can fool a delimiter scan.
            assertInvalidHeader(containerHeader(version, prefix + "/* \" */" + deep + "}"));
            assertInvalidHeader(containerHeader(version, prefix + "['\"'," + deep + "]}"));
        }
    }

    public void testHeaderRejectsMalformedAndLenientJson() throws Exception {
        for (int version : new int[] {2, 3}) {
            for (String tail : new String[] {"'x':true}", "x:1}", "\"x\"=1}", "\"x\":/*comment*/1}",
                    "\"x\":[1,,2]}", "\"x\":[1}}", "\"x\":01}", "\"x\":\"\\q\"}", "\"x\":\"\\u00gg\"}",
                    "\"x\":\"raw\nline\"}", "\"x\":\"unfinished}", "\"x\":null} {}"}) {
                assertInvalidHeader(containerHeader(version, headerPrefix(version) + tail));
            }
        }
    }

    private static String headerPrefix(int version) {
        return "{\"format\":\"LSMBK\",\"version\":" + version + ",\"encryption\":\""
                + (version == 2 ? "none" : "password") + "\",";
    }

    private static byte[] containerHeader(int version, String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        byte[] magic = version == 2 ? ArchiveCrypto.MAGIC : ArchiveCrypto.CHUNKED_MAGIC;
        return ByteBuffer.allocate(magic.length + 5 + bytes.length).put(magic).put((byte) version)
                .putInt(bytes.length).put(bytes).array();
    }

    private static void assertInvalidHeader(byte[] archive) throws Exception {
        try {
            ArchiveCrypto.requiresPassword(new ByteArrayInputStream(archive));
            fail("password probe accepted malformed header");
        } catch (IOException expected) { }
        ByteArrayOutputStream stage = new ByteArrayOutputStream();
        try {
            ArchiveCrypto.stagePayload(new ByteArrayInputStream(archive), stage, new char[0]);
            fail("restore accepted malformed header");
        } catch (IOException expected) {
            assertEquals("invalid archive header", expected.getMessage());
            assertEquals(0, stage.size());
        }
    }

    public void testCurrentEncryptedWriterRoundTripsThroughShortReads() throws Exception {
        byte[] original = new byte[2 * ChunkedGcm.CHUNK_BYTES + 19];
        new java.util.Random(42).nextBytes(original);
        char[] password = "round trip test password".toCharArray();
        ByteArrayOutputStream destination = new ByteArrayOutputStream();
        try (OutputStream output = ArchiveCrypto.openEncrypted(destination, null, password)) {
            output.write(original, 0, 19);
            output.write(original, 19, original.length - 19);
        }
        ByteArrayInputStream source = new ByteArrayInputStream(destination.toByteArray()) {
            @Override public synchronized int read(byte[] bytes, int offset, int length) {
                return super.read(bytes, offset, Math.min(length, pos < 32 ? 1 : 111));
            }
        };
        ByteArrayOutputStream recovered = new ByteArrayOutputStream();
        assertTrue(ArchiveCrypto.stagePayload(source, recovered, password));
        assertTrue(Arrays.equals(original, recovered.toByteArray()));
    }

    public void testV3AuthenticatesFrameContentsOrderAndEnd() throws Exception {
        char[] password = "frame test password".toCharArray();
        ByteArrayOutputStream destination = new ByteArrayOutputStream();
        byte[] chunk = new byte[ChunkedGcm.CHUNK_BYTES];
        int first, second, end;
        // Capture boundaries from the streaming writer without duplicating its framing logic.
        try (OutputStream output = ArchiveCrypto.openEncrypted(destination, null, password)) {
            first = destination.size();
            output.write(chunk);
            second = destination.size();
            Arrays.fill(chunk, (byte) 42);
            output.write(chunk);
            end = destination.size();
        }
        byte[] archive = destination.toByteArray();
        assertEquals("LSMBK003", new String(archive, 0, 8, StandardCharsets.US_ASCII));
        assertEquals(3, archive[8]);
        assertTrue(ArchiveCrypto.requiresPassword(new ByteArrayInputStream(archive)));
        assertTrue(second > first && end > second && archive.length > end);
        assertEquals(2 * chunk.length, ArchiveCrypto.decryptForTest(archive, password).length);

        byte[] header = Arrays.copyOf(archive, first);
        byte[] a = Arrays.copyOfRange(archive, first, second);
        byte[] b = Arrays.copyOfRange(archive, second, end);
        byte[] marker = Arrays.copyOfRange(archive, end, archive.length);
        assertEquals(4 + chunk.length + 16, a.length);
        assertEquals(chunk.length, ByteBuffer.wrap(a).getInt());
        assertEquals(4 + 16, marker.length);
        assertEquals(0, ByteBuffer.wrap(marker).getInt());
        assertRejected("missing frame", true, password, header, a, marker);
        assertRejected("duplicate frame", true, password, header, a, a, b, marker);
        assertRejected("swapped frames", true, password, header, b, a, marker);
        assertRejected("missing end", false, password, header, a, b);
        assertRejected("duplicate end", false, password, archive, marker);
        assertRejected("truncated end", false, password, Arrays.copyOf(archive, archive.length - 1));
        assertRejected("wrong password", true, "different password".toCharArray(), archive);
        byte[] badLength = a.clone();
        ByteBuffer.wrap(badLength).putInt(Integer.MAX_VALUE);
        assertRejected("oversized frame", false, password, header, badLength, b, marker);
        ByteBuffer.wrap(badLength).putInt(-1);
        assertRejected("negative frame", false, password, header, badLength, b, marker);

        archive[first + a.length / 2] ^= 1;
        ByteArrayOutputStream stage = new ByteArrayOutputStream();
        try {
            ArchiveCrypto.stagePayload(new ByteArrayInputStream(archive), stage, password);
            fail("modified ciphertext must fail");
        } catch (IOException expected) {
            assertTrue(ArchiveCrypto.isAuthenticationFailure(expected));
            assertEquals("unauthenticated frame reached stage", 0, stage.size());
        }
    }

    private static void assertRejected(String reason, boolean badTag, char[] password, byte[]... pieces)
            throws Exception {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        for (byte[] piece : pieces) archive.write(piece);
        try {
            ArchiveCrypto.decryptForTest(archive.toByteArray(), password);
            fail(reason);
        } catch (IOException expected) {
            if (badTag) assertTrue(reason, ArchiveCrypto.isAuthenticationFailure(expected));
        }
    }

    public void testV3EmptyPayloadRequiresAuthenticatedEnd() throws Exception {
        char[] password = "empty archive test".toCharArray();
        ByteArrayOutputStream destination = new ByteArrayOutputStream();
        OutputStream output = ArchiveCrypto.openEncrypted(destination, null, password);
        int headerSize = destination.size();
        output.close();
        byte[] archive = destination.toByteArray();
        assertEquals(headerSize + 4 + 16, archive.length);
        assertEquals(0, ArchiveCrypto.decryptForTest(archive, password).length);
        archive[archive.length - 1] ^= 1;
        assertRejected("tampered empty archive", true, password, archive);
    }

    public void testV3InterruptedWriteCannotSealPartialBackupOnClose() throws Exception {
        char[] password = "writer interruption test".toCharArray();
        ByteArrayOutputStream destination = new ByteArrayOutputStream();
        boolean[] interrupt = {false};
        OutputStream sink = new FilterOutputStream(destination) {
            @Override public void write(int value) throws IOException {
                if (interrupt[0]) throw new InterruptedIOException();
                out.write(value);
            }

            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                if (interrupt[0]) throw new InterruptedIOException();
                out.write(bytes, offset, length);
            }
        };
        int before;
        try (OutputStream output = ArchiveCrypto.openEncrypted(sink, null, password)) {
            byte[] chunk = new byte[ChunkedGcm.CHUNK_BYTES];
            output.write(chunk);
            before = destination.size();
            interrupt[0] = true;
            try {
                output.write(chunk);
                fail("interruption must reach the caller");
            } catch (InterruptedIOException expected) {
                interrupt[0] = false; // Cleanup could now mistakenly retry or seal the prefix.
            }
        }
        assertEquals(before, destination.size());
        assertRejected("interrupted writer", false, password, destination.toByteArray());
    }

    public void testV3InterruptedFrameReadIsNotAcceptedAsEof() throws Exception {
        char[] password = "interruption test password".toCharArray();
        ByteArrayOutputStream destination = new ByteArrayOutputStream();
        try (OutputStream output = ArchiveCrypto.openEncrypted(destination, null, password)) {
            output.write(new byte[ChunkedGcm.CHUNK_BYTES]);
        }
        InputStream interrupted = new FilterInputStream(new ByteArrayInputStream(destination.toByteArray())) {
            int remaining = destination.size() / 2;

            @Override public int read() throws IOException {
                if (remaining == 0) throw new InterruptedIOException();
                remaining--;
                return super.read();
            }

            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                if (remaining == 0) throw new InterruptedIOException();
                int count = super.read(bytes, offset, Math.min(length, remaining));
                remaining -= count;
                return count;
            }
        };
        ByteArrayOutputStream stage = new ByteArrayOutputStream();
        try {
            ArchiveCrypto.stagePayload(interrupted, stage, password);
            fail("interrupted frame must not be accepted");
        } catch (InterruptedIOException expected) {
            assertEquals(0, stage.size());
        }
    }

    public void testTruncatedAndExtendedLegacyPayloadsFailAuthentication() throws Exception {
        char[] password = "legacy password".toCharArray();
        byte[] archive = ArchiveCrypto.encryptForTest(new byte[32 * 1024 + 7], password);
        for (int length : new int[]{archive.length - 1, archive.length + 1}) {
            try {
                ArchiveCrypto.decryptForTest(Arrays.copyOf(archive, length), password);
                fail("adding or removing bytes must invalidate the GCM tag");
            } catch (IOException expected) {
                assertTrue(ArchiveCrypto.isAuthenticationFailure(expected));
            }
        }
    }

    public void testChangingValidHeaderMetadataFailsAuthentication() throws Exception {
        char[] password = "header test password".toCharArray();
        ByteArrayOutputStream destination = new ByteArrayOutputStream();
        try (OutputStream output = ArchiveCrypto.openEncrypted(destination, null, password)) {
            output.write(42);
        }
        byte[] archive = destination.toByteArray();
        String field = "\"appVersion\":\"";
        int fieldOffset = new String(archive, StandardCharsets.ISO_8859_1).indexOf(field);
        assertTrue(fieldOffset >= 0);
        archive[fieldOffset + field.length()] = 'x'; // "unknown" becomes "xnknown"; still valid JSON.
        try {
            ArchiveCrypto.decryptForTest(archive, password);
            fail("header metadata is authenticated");
        } catch (IOException expected) {
            assertTrue(ArchiveCrypto.isAuthenticationFailure(expected));
        }
    }

    public void testEncryptedFinalWriteFailureIsNotSwallowed() throws Exception {
        final boolean[] failWrites = {false};
        OutputStream destination = new OutputStream() {
            @Override public void write(int value) throws IOException {
                if (failWrites[0]) throw new IOException("test write failure");
            }
        };
        OutputStream encrypted = ArchiveCrypto.openEncrypted(destination, null, "test password".toCharArray());
        encrypted.write(new byte[]{1, 2, 3});
        failWrites[0] = true;
        try {
            encrypted.close();
            fail("a backup with an unwritten authentication tag must fail");
        } catch (IOException expected) {
            assertEquals("test write failure", expected.getMessage());
        }
    }

    public void testSizeLimitAtEofAndOneByteOver() throws Exception {
        for (boolean encrypted : new boolean[]{false, true}) {
            byte[] payload = {1, 2, 3};
            try (InputStream input = PayloadLimit.read(new ByteArrayInputStream(payload), 3, encrypted, false)) {
                assertEquals(3, input.read(new byte[8]));
                assertEquals(-1, input.read());
            }
            try (InputStream input = PayloadLimit.read(new ByteArrayInputStream(payload), 2, encrypted, encrypted)) {
                assertEquals(2, input.read(new byte[2]));
                try {
                    input.read(new byte[8]);
                    fail("data beyond the limit must not reach the caller");
                } catch (ArchiveCrypto.PayloadTooLargeException expected) {
                    assertEquals(encrypted, expected.encrypted);
                    assertEquals(encrypted, expected.heapLimited);
                }
            }
            ByteArrayOutputStream destination = new ByteArrayOutputStream();
            try (OutputStream limited = PayloadLimit.write(destination, 2, encrypted)) {
                limited.write(payload, 0, 2);
                try {
                    limited.write(3);
                    fail("data beyond the limit must not be written");
                } catch (ArchiveCrypto.PayloadTooLargeException expected) {
                    assertEquals(encrypted, expected.encrypted);
                }
            }
            assertTrue(Arrays.equals(new byte[]{1, 2}, destination.toByteArray()));
        }
    }
}
