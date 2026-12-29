<p align="center">
  <img src="fastlane/metadata/android/en-US/images/icon.png" width="88" alt="Libre SMS Backup icon">
</p>

<h1 align="center">Libre SMS Backup</h1>

<p align="center">
  <strong>Back up your messages and call history without giving the app internet access.</strong>
  <br>
  No account · No ads · No analytics or tracking
</p>

<p align="center">
  <a href="https://github.com/AshkanRafiee/Libre-SMS-Backup/releases">Download APK</a> ·
  <a href="https://cafebazaar.ir/app/com.ashkanrafiee.libresmsbackup">Cafe Bazaar</a>
</p>

Keep a copy of your SMS, available MMS, and call history in a folder you choose. Manual backups continue when you switch apps or turn off the screen. Follow progress by percentage during manual backups and while restoring records. You can cancel a manual backup from its progress notification.

Under **Notifications**, choose which alerts to receive for manual and scheduled backups. Successes, warnings and errors are on by default. The count shows how many alert types both the app and Android allow.

## Private by design

Libre SMS Backup has **no Android internet permission** and does not ask for Contacts access. Back up and restore offline with local storage. If you choose a cloud-backed folder, its provider may sync the files; Libre SMS Backup does not upload them.

**Encryption is optional.** Enable it to protect new archives with AES-256-GCM. Without encryption, anyone with access to the file can read it. Keep the original password. To restore a new encrypted backup on another phone, use version 1.2.0 or later. Older backups are still supported.

Large backups save directly to your chosen folder, including on an SD card. Restoring needs free internal storage to check the backup before importing it.

## What you control

| Feature | What you can do |
| --- | --- |
| **Scheduled backups** | Choose a time for daily, weekly, or monthly backups. Keep messages, call logs, or both. |
| **Message attachments** | Save space by choosing which images, videos, audio and other files to keep from available MMS and RCS messages. Manual and scheduled backups include all types by default. |
| **Automatic retention** | Keep all backups, the newest sets, or one per day, week, and month. Each attachment selection has its own history, so a text-only backup won’t replace one with all attachments. |
| **Restore without starting over** | Restore just messages, just calls, or both. The app checks encrypted archives before writing any records and skips detected duplicates. |

## A look inside

<p align="center">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/01-overview-dark.png" width="230" alt="Dark backup overview with storage, schedule, retention and encryption settings">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/02-schedule.png" width="230" alt="Schedule dialog showing daily, weekly and monthly backup options">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/03-retention.png" width="230" alt="Retention settings for daily, weekly and monthly backup windows">
</p>

## Before you start

Requires **Android 8.0+**. Restricted-message backups and SMS/MMS restore may temporarily require making Libre SMS Backup your default SMS app. It can’t receive MMS while it’s the default. Switch back after backup or restore. The reminder after a manual backup has its own Android notification channel. Restricted-message backups pause scheduling, and RCS coverage depends on your device. See the [user guide](docs/USER-GUIDE.md) before switching phones or resetting one. Find what’s new in **About**, even offline.

[Privacy policy](PRIVACY.md) · [GPL‑3.0 license](LICENSE) · [Report an issue](https://github.com/AshkanRafiee/Libre-SMS-Backup/issues)
