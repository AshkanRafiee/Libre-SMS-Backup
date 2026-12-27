# Libre SMS Backup privacy policy

**Effective date: 2026-12-26**

Libre SMS Backup is local-first software. It does not operate an account,
analytics service, advertising service, cloud backend, or network upload path.
The app does not request the Android `INTERNET` permission.

## Data handled on the device

When you start a manual or scheduled backup, or a restore, Android may grant the app access to the
SMS, MMS, and call-log providers needed for the operation. The app
uses that data on the device to create or restore the archive you selected. It
does not send message bodies, phone numbers, contacts, call records, passwords,
or archive contents to the project or any third party.

## Manual backups

Android’s `dataSync` foreground service type lets a manual backup continue when
you switch apps. A temporary partial wake lock keeps the processor running
with the screen off. Neither grants internet access. Optional notifications
show progress and results, including record counts, and let you cancel the backup.
Progress updates are silent by default. Successful backups, warnings and errors
each have a separate Android notification channel shared by manual and scheduled backups.
After a manual backup, a separate notification can remind you to switch back
to your usual SMS app if Libre SMS Backup is still the default.
Your Android settings control what appears on the lock screen.

## Issue reports

From the About screen, you may create an issue report. Before sharing, the app
asks whether to add an optional diagnostic section at the end of the email. That
section contains only an allow-listed app version, Android version, language,
device model, ROM/build information, app memory limit, feature state, and sanitized error state.
After a manual backup fails, this can include the last known percentage,
record counts and amount written in MiB.
It contains no messages, phone numbers, contacts, passwords, archives, storage
paths, or unique device identifiers. You can
also choose to share only the report template without diagnostics. Nothing is
sent automatically; the email or sharing app you choose controls what leaves
the device, including any text you add.

## Backup storage

You choose the backup destination through Android's Storage Access Framework.
That destination may be local storage or a cloud-backed document provider. Any
syncing, retention, or access provided by that provider is controlled by the
provider and your Android account, not by Libre SMS Backup.

Backups are written to the selected folder under a temporary name ending in
`.partial`. A provider may sync these files before completion. If a backup is
interrupted, a partial file may remain. Like finished backups, these files
can contain readable messages if encryption is off.

## Passwords and encryption

Encryption is optional and off by default. When enabled, the password is used
to protect archives and an Android Keystore-wrapped value may be retained on
the device so scheduled backups can run. The password is not stored as plain
text. Cancelling the prompt to re-enter an unavailable password leaves encryption
enabled. The project cannot recover a forgotten password or encrypted archive.

Password fields provide hints to Android Autofill. If you use a password manager,
its own privacy and sync settings apply to passwords you save with it.

## Default SMS role

Android may require Libre SMS Backup to be the default SMS app temporarily for
restricted-message backups or SMS/MMS restore. The app explains this transition
and guides you back to your preferred SMS app. While the app temporarily holds
that role, incoming MMS delivery is not handled by Libre SMS Backup.

## Retention and deletion

Archives remain wherever you chose to save them until you delete them or the
configured retention policy removes older backup sets. If a backup reports
omitted attachments, the app skips deletion for that run. You can remove app data through
Android Settings; this removes local app preferences and the locally retained
Keystore-wrapped password, but does not automatically delete files in a
Storage Access Framework destination.

## Contact

For privacy questions, contact `libresmsbackup.eject095@passmail.net`.
