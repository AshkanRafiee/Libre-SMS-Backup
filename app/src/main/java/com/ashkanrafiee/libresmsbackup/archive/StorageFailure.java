package com.ashkanrafiee.libresmsbackup.archive;

import android.system.ErrnoException;
import android.system.OsConstants;

import java.io.IOException;

/** Preserve the storage boundary where a failure occurred, without exposing file names. */
public final class StorageFailure extends IOException {
    public final boolean internal;
    public final boolean fileSizeLimit;

    private StorageFailure(boolean internal, boolean fileSizeLimit, IOException cause) {
        super("storage limit reached", cause);
        this.internal = internal;
        this.fileSizeLimit = fileSizeLimit;
    }

    static StorageFailure lowSpace() { return new StorageFailure(true, false, null); }

    public static IOException classify(boolean internal, IOException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof StorageFailure) return (StorageFailure) cause;
            if (cause instanceof ErrnoException) {
                int errno = ((ErrnoException) cause).errno;
                if (errno == OsConstants.ENOSPC || errno == OsConstants.EDQUOT)
                    return new StorageFailure(internal, false, failure);
                if (!internal && errno == OsConstants.EFBIG)
                    return new StorageFailure(false, true, failure);
            }
        }
        return failure;
    }
}
