package com.ashkanrafiee.libresmsbackup.archive;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/** Limit private staging by actual bytes, including for providers with no reported size. */
final class RestoreStage extends OutputStream {
    private static final long MIB = 1024 * 1024;
    private static final long RESERVE = 128 * MIB;
    private final OutputStream stage;
    private final LongSupplier available;
    private final LongConsumer progress;
    private long written;
    private long budget;

    RestoreStage(OutputStream stage, LongSupplier available, LongConsumer progress) {
        this.stage = stage;
        this.available = available;
        this.progress = progress;
    }

    @Override public void write(int value) throws IOException {
        write(new byte[]{(byte) value}, 0, 1);
    }

    @Override public void write(byte[] bytes, int offset, int length) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        if (length > budget) {
            long space = available.getAsLong() - RESERVE;
            if (length > space) throw StorageFailure.lowSpace();
            budget = Math.min(space, Math.max(length, 8 * MIB));
        }
        stage.write(bytes, offset, length);
        budget -= length;
        long before = written;
        written += length;
        if (progress != null && written / MIB != before / MIB) progress.accept(written);
    }
}
