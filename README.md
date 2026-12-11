# Cleaner — free up phone space with Google Drive

Android app that moves your **videos, photos and audio** to your own Google Drive
until the phone's used space drops to a target you choose (for example: 125 GB used → 90 GB),
and brings any file back to the phone with one tap.

## How it works

1. **Scan** – reads MediaStore on internal storage (skips ringtones/alarms, hidden
   folders, `Android/data`, favorites, and anything newer than *Keep recent days*).
2. **Plan** – picks the oldest (or largest) files until `used − target` bytes would be freed,
   and checks there is room in Google Drive.
3. **Upload** – resumable upload in 8 MiB chunks to `Cleaner Backup/{Images,Videos,Audio}/<phone folder>`,
   e.g. `Images/Camera`, `Images/Screenshots`, `Images/WhatsApp Images/Sent`, `Audio/Recordings`.
4. **Verify** – compares size + MD5 of the bytes sent with what Drive reports.
   **Nothing is deleted unless this check passes.**
5. **Delete** – with *All files access* the local file is deleted right away; otherwise
   it waits for you to confirm in the Android delete popup ("Delete from phone" button).
6. **Placeholder** – a tiny `<name>.cloud` file (~500 bytes) is left where the original was
   (or in `Documents/Cleaner/<folder>` without *All files access*). Open it from any file
   manager → Cleaner downloads the original from Drive, puts it back in its place and opens it.
   The first time, the file manager may ask which app to use: pick **Cleaner → Always**.
   Gallery apps don't show `.cloud` files; use a file manager or the *In Drive* tab (**Open**).
7. **Use from other apps** – Cleaner registers a *Documents provider*, so a
   **"Cleaner (Google Drive)"** entry appears in the Android file picker (side menu) with
   Photos / Videos / Audio folders, thumbnails, search and Recents. Any app that uses the
   system picker (WhatsApp *Document*, Gmail, Telegram *File*, browsers, Drive uploads…) can
   pick a moved file; it is downloaded on demand to a temporary cache (max 3 GB, oldest
   removed first) and handed to that app — the gallery stays clean.
   Apps with their own built-in gallery picker (e.g. WhatsApp's photo grid) read only real
   files, so for those use **Share** in the *In Drive* tab → pick WhatsApp.
8. **Restore** – the *In Drive* tab lists everything that was moved. Tap **Restore**
   (or select many) and the files download back to their original folder
   (or `Pictures|Movies|Music/Restored` if the original folder is not writable).
   The Drive copy is kept as a backup.

Runs as a foreground WorkManager job (notification with progress), Wi-Fi only by default,
and can run automatically once a day.

Only the `drive.file` scope is used: the app can see **only the files it created**, nothing else in your Drive.

> Free Google accounts have 15 GB. To move ~35 GB you need a Google One plan (100 GB+).
> The app checks Drive's free space before uploading.

## One-time Google Cloud setup (≈5 minutes)

1. Go to <https://console.cloud.google.com/> → create a project (e.g. `cleaner`).
2. **APIs & Services → Library** → enable **Google Drive API**.
3. **APIs & Services → OAuth consent screen** (Google Auth Platform):
   - User type **External**, app name `Cleaner`, your email.
   - Scopes: add `.../auth/drive.file`.
   - **Audience → Test users**: add your Gmail address (or press *Publish app*;
     `drive.file` is a non-sensitive scope so no verification is needed).
4. **Credentials → Create credentials → OAuth client ID → Android**:
   - Package name: `com.sabet.cleaner`
   - SHA-1: `0F:38:DB:8D:40:33:0B:92:37:AD:40:89:84:46:22:81:61:51:51:EB`

   (That's the SHA-1 of `app/debug.keystore` committed in this repo, so every build — CI
   or Android Studio — is signed with the same key.)

No client ID goes into the code; Google matches the app by package name + SHA-1.

## Build / install

- **GitHub Actions** builds the APK on every push → download it from **Releases**
  (`app-debug.apk`) or from the workflow run artifacts, and install it on the phone.
- Or open the project in Android Studio and press Run.

Requirements: Android 11 (API 30) or newer.

## First run on the phone

1. Allow photos/videos/music + notifications.
2. **Sign in with Google** and allow Drive access.
3. Tap **Allow all files access** (recommended) so deletes happen automatically.
4. Settings → set *Target used space* (e.g. 90 GB) → back to *Free up* → **Free up space now**.

## Project layout

```
app/src/main/java/com/sabet/cleaner/
├── data/   Prefs, MediaScanner (scan + plan), OffloadDb (SQLite index)
├── drive/  DriveAuth (AuthorizationClient), DriveClient (REST v3 + resumable upload), DriveFolders
├── work/   OffloadWorker, RestoreWorker, Scheduler, Notifier
└── ui/     MainViewModel, HomeScreen, CloudScreen, SettingsScreen
```
