package com.ashkanrafiee.libresmsbackup.archive;

import android.system.ErrnoException;
import android.system.OsConstants;

import junit.framework.TestCase;

import java.io.IOException;
import java.io.OutputStream;

public class RestoreStageTest extends TestCase {
    public void testFallingFreeSpaceStopsStagingBeforeNextWrite() throws Exception {
        long[] available = {1L << 30};
        long[] written = {0};
        OutputStream sink = new OutputStream() {
            @Override public void write(int value) { fail(); }
            @Override public void write(byte[] b, int off, int len) { written[0] += len; }
        };
        RestoreStage stage = new RestoreStage(sink, () -> available[0], null);
        byte[] block = new byte[65536];
        for (int i = 0; i < 128; i++) stage.write(block);
        available[0] = 1024;
        try {
            stage.write(block);
            fail();
        } catch (StorageFailure expected) {
            assertTrue(expected.internal);
            assertEquals(8L << 20, written[0]);
        }
    }

    public void testStorageErrorsKeepTheirOriginalLocation() {
        IOException full = new IOException(new ErrnoException("write", OsConstants.ENOSPC));
        IOException internal = StorageFailure.classify(true, full);
        assertTrue(((StorageFailure) StorageFailure.classify(false, internal)).internal);
        assertFalse(((StorageFailure) StorageFailure.classify(false, full)).internal);
        IOException big = new IOException(new ErrnoException("write", OsConstants.EFBIG));
        assertTrue(((StorageFailure) StorageFailure.classify(false, big)).fileSizeLimit);
        IOException unknown = new IOException("other");
        assertSame(unknown, StorageFailure.classify(false, unknown));
    }
}
