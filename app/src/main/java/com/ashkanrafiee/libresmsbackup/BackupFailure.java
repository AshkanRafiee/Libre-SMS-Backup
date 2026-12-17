package com.ashkanrafiee.libresmsbackup;

import android.content.Context;

import com.ashkanrafiee.libresmsbackup.archive.ArchiveCrypto;
import com.ashkanrafiee.libresmsbackup.archive.ArchiveFormat;
import com.ashkanrafiee.libresmsbackup.archive.StorageFailure;

final class BackupFailure {
    private BackupFailure() {}

    static String message(Context context, Exception error) {
        if (error instanceof ArchiveCrypto.PayloadTooLargeException)
            return context.getString(R.string.backup_error_archive_too_large);
        if (error instanceof ArchiveFormat.MetadataLimitException)
            return context.getString(R.string.backup_error_metadata_limit);
        if (error instanceof StorageFailure) {
            StorageFailure storage = (StorageFailure) error;
            if (storage.internal) return context.getString(R.string.error_internal_space);
            return context.getString(storage.fileSizeLimit ? R.string.error_destination_size
                    : R.string.error_destination_space);
        }
        return null;
    }
}
