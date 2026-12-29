package com.ashkanrafiee.libresmsbackup;

import android.content.Context;

import com.ashkanrafiee.libresmsbackup.archive.ArchiveFormat;

/** Formats the record counts reported after a backup has been written. */
final class BackupSummaryFormatter {
    private BackupSummaryFormatter() {}

    static String format(Context context, ArchiveFormat.BackupSummary summary) {
        String counts = format(context, summary.smsCount, summary.callCount, summary.mmsCount, summary.rcsCount);
        return withWarnings(context, summary.omittedAttachments, summary.checkAccess,
                withExclusions(context, counts, summary.excludedAttachments, summary.skippedMms));
    }

    static String withExclusions(Context context, String detail, int excluded, int skipped) {
        if (excluded > 0) detail += "\n" + context.getString(R.string.backup_excluded_count, excluded);
        if (skipped > 0) detail += "\n" + context.getString(R.string.backup_skipped_mms_count, skipped);
        return detail;
    }

    static int title(ArchiveFormat.BackupSummary summary, int complete) {
        if (summary.checkAccess) return R.string.backup_check_access_title;
        return summary.omittedAttachments == 0 ? complete : R.string.backup_saved_with_omissions;
    }

    static String withWarnings(Context context, int omitted, boolean checkAccess, String detail) {
        if (omitted > 0) detail = context.getString(R.string.backup_summary_with_warning,
                omittedAttachments(context, omitted), detail);
        return checkAccess ? context.getString(R.string.backup_summary_with_warning,
                context.getString(R.string.backup_check_access_detail), detail) : detail;
    }

    static String omittedAttachments(Context context, int count) {
        String warning = context.getResources().getQuantityString(R.plurals.backup_omitted_attachments, count, count);
        return context.getString(R.string.backup_omission_detail, warning);
    }

    static String format(Context context, int smsCount, int callCount, int mmsCount, int rcsCount) {
        if (mmsCount > 0 || rcsCount > 0) {
            return context.getString(R.string.backup_summary_extended, smsCount, callCount, mmsCount, rcsCount);
        }
        return context.getString(R.string.backup_summary, smsCount, callCount);
    }
}
