# Privacy Policy for Audiobook Drive

**Last Updated:** December 22, 2026

Audiobook Drive ("the App") is an Android M4B audiobook player developed by GoldCD that connects directly to folders you choose in your Google Drive account.

## 1. Data Accessed & How It Is Used

Audiobook Drive operates strictly **client-to-Google-Drive** on your Android device. We do **not** operate any backend servers, analytics trackers, or advertising networks, and the developer never receives, stores, or views your personal data or files.

When you choose to connect your Google Account, the App requests the following permissions:

- **Google Account Email (`email`):** Displayed inside the App's Settings and folder picker so you know which Google Account is currently connected.
- **Google Drive Read-Only Access (`https://www.googleapis.com/auth/drive.readonly`):** Used strictly read-only to browse folders you select (from *My Drive*, *Shared with me*, or a Google Drive folder link you paste), read `.m4b` audiobook metadata/chapters, and download `.m4b` audiobooks you toggle for offline playback onto your device. The App never modifies or deletes your Google Drive files.
- **Google Drive Application Data Folder (`https://www.googleapis.com/auth/drive.appdata`):** Used to store and synchronize your private app preferences, connected library list, metadata cache, and per-book listening positions across your own devices inside Google Drive's hidden `appDataFolder`.

## 2. Data Storage, Security & Sharing

- **On Your Device:** Downloaded `.m4b` audiobooks, cached book cover thumbnails, and local state JSON files are stored solely in the App's private Android application storage on your device.
- **In Your Google Drive:** Synced listening progress and configuration are stored privately inside your own Google Account's hidden `appDataFolder` over HTTPS (TLS encryption in transit).
- **Third-Party Sharing:** **None.** Your data is never sold, transmitted to third parties, or used for advertising or profiling.

## 3. Data Retention & Deletion

You retain full control over all data at all times:

- **Delete Local Data:** Turning off the *Local* toggle for any book inside the App deletes its local copy from your device, and uninstalling the App removes all local app data from your device.
- **Delete Cloud Sync Data & Revoke Access:** You can view and delete Audiobook Drive's hidden App Data at any time in Google Drive on the web (**Settings → Manage apps → Audiobook Drive → Options → Delete hidden app data**), and revoke Google Account permissions at [myaccount.google.com/permissions](https://myaccount.google.com/permissions).

## 4. Contact

If you have any questions about this Privacy Policy, please contact the developer via the support email listed on the Audiobook Drive Google Play Store page.
