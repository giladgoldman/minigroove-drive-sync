# How MiniGroove syncs through Google Drive

MiniGroove is a baby tracker. Two parents can share the same records without us running a server or holding anyone's data.

## The idea in one minute

- Each phone keeps the full records itself. It works with no internet.
- If you turn on Google Drive, the app makes one file in your own Drive, `MiniGroove backup.json`.
- To share, you give your partner's Google account access to that one file.
- Both phones read it, merge it with what they have, and save it back.

For example:

- Mum logs a feed at 2:00 am. Her phone saves it straight away.
- About 10 seconds later her phone sends it to the file in Drive.
- Dad's phone picks it up within about 10 seconds if the app is open. In the background Android allows a check about every 15 minutes, and may delay it.
- If either phone has no signal, it keeps working and catches up later.

## Why not a central server

- **We never receive your records.** There is no database of families for us to leak, lose, sell or mine.
- **No MiniGroove account.** Nothing new to sign up to, and no password for us to look after.
- **You hold the file.** You can delete it, stop sharing it, or remove the app's access in your Google account.
- **Little access.** The app asks for Google's `drive.file` permission only. It sees the file it made and any file you pick, not the rest of your Drive.
- **No server bill**, which helps keep it free.
- **It doesn't depend on us.** If we stopped tomorrow, your records are still on your phone and in your Drive.

## What it does not do

- **It is still in a cloud: Google's.** The file is in your own account, but Google stores it.
- **It is not end-to-end encrypted.** It travels over an encrypted connection, but the app adds no password. Compression is not encryption.
- **Anyone you share with can read and change everything** in the file, and can keep a copy.
- **It is not instant.** There is no push message from a server.
- **The whole file is re-sent** for bigger changes, and it grows with your history.
- **Built for two parents.** It is not designed for a large group.
- **Tried on Android.** Google sign-in and file picking on iPhone are not proven yet.
- **The app can have other copies.** Android's own phone backup may copy app data to your Google account. In-app feedback goes to our support server, without baby records.

## How the merge works

- Every record has its own id and a "last changed" time. The latest change wins.
- A delete is kept as a marker, so an old phone can't bring the record back.
- If both parents stop the same running timer, the first one to finish it wins.
- A phone reads and merges before it saves, so a new, empty phone can't wipe the file.
- Small changes are saved as short notes attached to the file, so the whole file isn't uploaded every time.

## Where to look in the code

All in `src/commonMain/kotlin/`:

- `DriveBackup.kt`: the Google Drive web calls (find, download, upload, share).
- `DriveRound.kt`: one sync pass. **Start here.**
- `Backup.kt`: the file layout, compression and merge rules.
- `DriveNotes.kt`: the short notes for small changes.
- `Model.kt`: what a record looks like.
- `Platform.kt`: web calls and compression. The versions for each kind of phone are in `src/jvmMain` and `src/iosMain`.

`android-reference/DriveSync.kt` shows Google sign-in, the file picker and background timing. It relies on the rest of the app, so it won't compile on its own.

## Trying it

- Build the shared part with `gradle compileKotlinJvm` (needs Java and Gradle).
- To talk to real Drive you need your own Google Cloud project with the Drive API on and an OAuth client for your app. No keys are included here.

## Using this code

It is shared so you can read how it works. No licence is attached, so ask before reusing it in something of your own.
