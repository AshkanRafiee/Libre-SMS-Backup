# Libre SMS Backup user guide

## Make your first backup

1. Open **Backup content** and choose messages, call logs, or both. Android asks for access to the records you select. Libre SMS Backup does not ask for Contacts access.
2. Choose a **Backup location**. Manual and scheduled backups use the same folder. Pick local storage for offline use; a cloud-backed folder can sync through its provider even though the app has no internet permission.
3. For password protection, turn on **Encryption** before making a backup. Tap **Back up now** and check the result.

### While a manual backup runs

You can switch apps or turn off the screen. The progress notification lets you follow the backup and cancel before the final save. You can also reopen the app to check progress or cancel.

The percentage tracks records processed. A single MMS with large attachments can take longer than many text messages. Progress stops at 99% while the archive finishes saving. If a manual backup fails, check the last known percentage, record counts and amount written in MiB, when available.

If the app reports an interruption or timeout, tap **Back up now** to start a new backup. An unfinished backup cannot resume. Check the result before relying on the new copy.

### What gets saved

- **Messages:** SMS and any MMS the device makes available.
- **Call logs:** Call-history entries, not audio recordings.
- **RCS:** Only records exposed by a compatible provider. This is not a full backup of your messaging app. Compatible RCS text can be restored **as SMS**, not as native RCS conversations; RCS attachments are not restored.
- **Restricted messages:** Android may hide some messages unless the backup app temporarily holds the default SMS role. This is a separate option for manual backups, not a guarantee that all RCS records are readable.

### Choose message attachments

In **Backup content**, under **Messages**, turn off **Include attachments** to save text only, or choose **Images**, **Videos**, **Audio** and **Other files** individually. All types are on by default for manual and scheduled backups. These choices apply to MMS and RCS where available. Captions stay in the backup. If excluding files leaves an MMS empty, the app skips it. Files without a recognized type count as **Other files**.

Files you exclude don’t trigger warnings. If the device lists a selected attachment but the app can’t read it or it exceeds 64 MiB, the backup result warns you and counts it as omitted. An MMS missing such a file may not restore. The app can’t count files the device doesn’t list.

## Choose backup notifications

On the home screen, tap **Notifications** beside **Encryption**. All three options are on by default and apply to both manual and scheduled backups. You can turn off **Successful backups** and still hear about problems. The app asks for confirmation before you turn off **Warnings** (canceled, potentially incomplete or delayed backups) or **Errors** (failed or skipped backups).

The home screen counts only result types enabled in both the app and Android. Tap **Android settings** in the dialog to check notification permission and individual channels. Manual backup progress uses a separate channel, silent by default. If alerts are missing after an update, check older channels too: Android settings for previous versions can still apply. You can always check the latest result on the home screen.

## Schedule backups and manage old copies

Choose a daily, weekly, or monthly schedule. Each run uses your current content and encryption settings. Android's **Alarms & reminders** access can help backups run at the chosen time. Battery and background restrictions can delay or skip a run. Optional notifications show what each scheduled backup saved.

Selecting **Restricted messages** turns off scheduled backups. When you deselect it, the app can restore the previous schedule. Check the next run after changing this setting or moving the backup folder.

**Backup retention** controls what the app keeps in your selected folder. Keep the newest sets (five by default), keep all sets, or choose separate day, week, and month windows. With a 7-day, 4-week, 3-month policy, the app keeps the newest available backup in each covered day, week, and month. These periods can overlap and empty periods don't create copies.

Retention applies separately to each attachment selection. For example, text-only backups won’t replace backups with images. Message backups with the same attachment selection share a history whether or not they include calls. New calls-only backups have their own history. All backups made before 1.5.0, including calls-only backups, belong to the all-attachments history.

After a successful backup, the app tries to remove matching archives outside the policy. It skips cleanup for that run if a selected attachment was omitted, MMS access was unavailable, or Android restricted message access and returned no SMS. If you see **Check message access**, compare the saved message counts with your messaging app before relying on the backup. A later backup can still trigger cleanup. Copy any archive you want to preserve to another folder.

## Passwords and archives

Each backup is a versioned Libre SMS Backup archive. An unencrypted `.lsb` can be read by anyone with access to it. An encrypted `.lsb.enc` uses AES-256-GCM with a key derived from your password. Android Keystore protects the password saved on the device for unattended backups.

Encryption is off by default. Turning it on or off only affects future backups. Keep the original password separately from the archive: a different phone cannot retrieve it for you, and the project cannot recover it. Clearing app data removes the app's settings and saved password but does not remove the archives from your chosen folder.

Password fields give Android Autofill hints. Whether you see a suggestion depends on your device and password manager. If the app cannot read the saved password, cancelling the password prompt leaves encryption on. Enter a password before trying another encrypted backup. Existing archives still require their original passwords.

Backups are written directly to your selected folder. Some internal space is still needed to process individual attachments. A file ending in `.partial` is unfinished. You can cancel the check before importing. If a storage location limits the size of one file, try a different location even if plenty of space is free.

New backups can contain up to 32 GiB of encoded data with or without encryption. Attachments take about a third more space in the archive than the original files. A backup also fails if a single field reaches 4 MiB once encoded, a record exceeds 8 MiB or 1,024 fields, or an MMS has more than 8 MiB of information apart from its attachment files or more than 4,096 parts and address entries combined. If a record exceeds a limit, no new backup is saved.

**Use version 1.2.0 or later to restore new encrypted backups.** Older archives are still supported, but large older encrypted files may still be limited by Android’s memory allowance. Keep the original file if it cannot be opened. Restore needs free internal space for a temporary copy of the backup data, the duplicate check and the imported records, even when the file is on an SD card.

## Restore or move to a new phone

1. Before resetting or replacing your phone, copy a recent archive somewhere you can reach without it. Keep the password if the archive is encrypted.
2. Install Libre SMS Backup on the destination phone, open **Restore from backup**, and choose the archive. Enter its password if prompted. The app authenticates an encrypted archive before writing records and warns you if the archive is not encrypted.
3. Review the preview and choose messages, calls, or both. Android may require the default SMS role for message restore and write access for restoring call logs. Matching records are skipped; check the final summary for anything that could not be restored.

While the app writes records, the percentage includes duplicates skipped and records that could not be restored. Check the final summary for the number restored.

If restoring several backups, restore the one with all attachments first. The app checks whether a filtered MMS is already present with its attachments. If you restore text first and attachments later, you may see both copies: the app keeps the existing message and imports the fuller one. Messages with identical details can be hard to distinguish when their only difference was an excluded attachment.

An MMS is reported as unrestored if its attachment data is missing or its incoming group conversation cannot be recreated. Backups can preserve group conversation information when the source phone makes it available. Keep the original archive if any messages could not be restored.

**Switch back to your regular SMS app after backup or restore.** Libre SMS Backup does not handle incoming MMS while it is the default SMS app. Avoid the temporary switch when you're expecting MMS. The reminder after a manual backup has its own Android notification channel. Turning off backup results in the app leaves this reminder enabled as long as Android allows it. The app guides you back to Android's default-app settings.

## Display, help, and privacy

Use **Display** at the bottom of the home screen to choose the app language and system, light, or dark theme. In **About**, tap the app card to read what’s new without an internet connection. Choose **Report a problem** to create a report with or without technical diagnostics. Diagnostics can include device and build information, progress at failure, record counts and the amount written, but no messages or call details. Review the report before sharing; nothing is sent automatically. The [privacy policy](../PRIVACY.md) explains what stays on the device and what a provider or sharing app can access.
