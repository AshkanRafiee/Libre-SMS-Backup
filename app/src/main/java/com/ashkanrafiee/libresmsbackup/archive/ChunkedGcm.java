package com.ashkanrafiee.libresmsbackup.archive;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** LSMBK003: repeated big-endian int length, ciphertext and 16-byte tag.
 * Only the last data frame may be short. An authenticated empty frame ends every archive. */
final class ChunkedGcm {
    static final int CHUNK_BYTES = 64 * 1024;
    private static final int TAG_BYTES = 16;

    private final Cipher cipher;
    private final SecretKey key;
    private final byte[] baseIv;
    private final byte[] header;
    private long index;

    ChunkedGcm(SecretKey key, byte[] iv, byte[] json) throws GeneralSecurityException {
        this.key = key;
        baseIv = iv.clone();
        cipher = Cipher.getInstance("AES/GCM/NoPadding");
        header = ByteBuffer.allocate(ArchiveCrypto.CHUNKED_MAGIC.length + 5 + json.length)
                .put(ArchiveCrypto.CHUNKED_MAGIC).put((byte) ArchiveCrypto.CHUNKED_VERSION)
                .putInt(json.length).put(json).array();
    }

    private byte[] frame(int mode, byte[] input, int length) throws GeneralSecurityException {
        // The payload cap and fixed frame size bound the counter well below wraparound.
        // XOR the zero-based frame number into the low 64 bits of the random archive IV.
        byte[] nonce = baseIv.clone();
        for (int i = 0; i < 8; i++) nonce[nonce.length - 1 - i] ^= (byte) (index >>> (8 * i));
        cipher.init(mode, key, new GCMParameterSpec(TAG_BYTES * 8, nonce));
        cipher.updateAAD(header);
        cipher.updateAAD(ByteBuffer.allocate(12).putLong(index++).putInt(length).array());
        return cipher.doFinal(input, 0, mode == Cipher.ENCRYPT_MODE ? length : length + TAG_BYTES);
    }

    void read(DataInputStream input, OutputStream stage) throws IOException, GeneralSecurityException {
        long remaining = PayloadLimit.bytes(false);
        byte[] sealed = new byte[CHUNK_BYTES + TAG_BYTES];
        boolean shortFrame = false;
        while (true) {
            int length = input.readInt();
            if (length < 0 || length > CHUNK_BYTES || (shortFrame && length != 0))
                throw new IOException("invalid archive frame length");
            if (length > remaining) throw new ArchiveCrypto.PayloadTooLargeException(false);
            input.readFully(sealed, 0, length + TAG_BYTES);
            byte[] plaintext = frame(Cipher.DECRYPT_MODE, sealed, length);
            try {
                if (length == 0) {
                    if (input.read() != -1) throw new IOException("trailing archive data");
                    return;
                }
                stage.write(plaintext);
            } finally {
                Arrays.fill(plaintext, (byte) 0);
            }
            remaining -= length;
            shortFrame = length < CHUNK_BYTES;
        }
    }

    OutputStream writer(OutputStream destination) {
        DataOutputStream output = new DataOutputStream(destination);
        return new OutputStream() {
            private final byte[] buffer = new byte[CHUNK_BYTES];
            private long remaining = PayloadLimit.bytes(false);
            private int used;
            private boolean failed;
            private boolean closed;

            private void reserve(int length) throws IOException {
                if (closed || failed) throw new IOException("encrypted output is closed");
                if (length > remaining) {
                    failed = true;
                    throw new ArchiveCrypto.PayloadTooLargeException(false);
                }
                remaining -= length;
            }

            @Override public void write(int value) throws IOException {
                reserve(1);
                buffer[used++] = (byte) value;
                if (used == CHUNK_BYTES) emit();
            }

            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                if (offset < 0 || length < 0 || offset > bytes.length - length)
                    throw new IndexOutOfBoundsException();
                reserve(length);
                while (length > 0) {
                    int count = Math.min(length, CHUNK_BYTES - used);
                    System.arraycopy(bytes, offset, buffer, used, count);
                    offset += count;
                    used += count;
                    length -= count;
                    if (used == CHUNK_BYTES) emit();
                }
            }

            private void emit() throws IOException {
                // Never retry a failed frame or seal a partial archive during cleanup.
                failed = true;
                byte[] sealed;
                try {
                    sealed = frame(Cipher.ENCRYPT_MODE, buffer, used);
                } catch (GeneralSecurityException | RuntimeException e) {
                    throw new IOException("could not encrypt archive frame", e);
                }
                output.writeInt(used);
                output.write(sealed);
                used = 0;
                failed = false;
            }

            @Override public void flush() throws IOException {
                // Retain a partial frame until close so framing is independent of flush calls.
                reserve(0);
                failed = true;
                output.flush();
                failed = false;
            }

            @Override public void close() throws IOException {
                if (closed) return;
                closed = true;
                try (DataOutputStream ignored = output) {
                    if (failed) return;
                    if (used != 0) emit();
                    emit();
                } finally {
                    Arrays.fill(buffer, (byte) 0);
                }
            }
        };
    }
}
