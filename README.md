# Transfer

[العربية](README.ar.md)

A fast Android app (نقل سريع) that sends files, apps and game data straight from one phone to another: no internet,
no account and no file-size limit. One phone shows a QR code, the other scans it.

> The interface of Transfer is in **Arabic and English**: Arabic (right to left) when the phone is set to Arabic, English otherwise.

## Features

- **Direct, no internet**: the phones talk to each other over Wi-Fi. If both are already on the same network, that
  network is used. Otherwise the sending phone starts a private hotspot (Android 8+) and puts its name and password
  inside the QR code, so the other phone joins it by itself (on Android 10+ Android asks you to tap *Connect* once).
- **Scan and go**: the sender ticks what to send and a QR code appears; the receiver taps *Receive files* (استلام ملفات)
  and scans it. Nothing to pair and nothing to type.
- **Encrypted**: every connection is authenticated and encrypted, and the secret in the QR code is never sent over the
  air (see Privacy).
- **Everything in tabs**: *Apps*, *Photos*, *Videos*, *Music*, *Documents* and *Files*, with a counter on each tab.
  - **Apps**: search by name and show or hide system apps. An app made of several split APKs travels complete and
    installs in one go.
  - **Game data**: tick an app and add *+ OBB* or *+ data* to send its game files with it.
  - **Photos and videos**: albums and a full-screen preview (swipe, pinch or double-tap to zoom, play / pause and seek).
  - **Music**: a search that understands Arabic spelling (searching "اغنية" finds "أغنية"), voice notes of chat apps and
    ringtones left out of the list, and a small player.
  - **Files**: an in-app file browser; a ticked folder is sent whole.
- **Select many**: long-press an item to start selecting, then long-press another to tick everything in between.
- **Both ways**: after one scan either phone can send. The receiver can send back in the same session without scanning again.
- **Queue**: add more files while a transfer is running; they go right after it.
- **Progress per file**: both phones show one main bar on top (whole size, time left) and every file, app or game under
  it with its own progress line and a tick when it is in.
- **Cancel one file**: a cross beside every item that is not finished asks "Are you sure you want to cancel this file?";
  on *yes* only that item stops, on both phones, and the rest of the batch carries on. Either phone can cancel. This needs
  the same app version on both phones (wire protocol 7).
- **Pause one file**: next to the cross, a ⏸ button holds that file and ▶ carries on from the same byte (the connection stays
  open). The other files carry on meanwhile and the paused file gives its place to the next one; pausing a file that has not
  started makes the batch pass it over until it is resumed. Either phone can pause, and either can resume.
- **Several files at once**: Settings, *Files at the same time* (1 to 6, default 2). With 1 the files go one after the other;
  with more, that many files travel together, so small files do not wait behind a big one and reading, writing and checking
  overlap. The number used is the smaller of the two phones' settings. The speed of the Wi-Fi link itself does not change.
- **Carries on when the connection breaks**: what already arrived is kept and the transfer continues from where it
  stopped, not from the start. The app retries by itself (Settings: off, normal or intensive), or you tap *Try again*.
- **Receive by itself** (Settings, off by default): files from the phone you connected to are saved without asking each
  time. Apps and game data still ask first, unless you allow them too.
- **Library** of everything you received, sorted by type, with search, selecting several files to share or delete them
  together, and *Install* for received apps.
- **Share through a web browser**: for an iPhone, a computer or any phone without the app. The other device opens a page and
  downloads your files, or uploads files to your phone. You approve every device before it can do anything. The page
  looks like the app's own screens: a list of what you can receive (everything ticked, untick what you do not want),
  and one main bar on top (whole size, speed, time left) with every file under it with its own bar, a tick when it is in
  and a cross to cancel a file you are sending.
- **Share the app itself**: send the installed app to someone who does not have it, through a web page or Bluetooth.
- **Share from other apps**: Transfer appears in the system's Share menu of the file manager, the gallery and so on.
- Light, dark or system theme, and notes about crashes and "why did the app close" in Settings > Diagnostics.

## How it works

1. Install Transfer on both phones.
2. **Sender**: tap *Send files* (إرسال ملفات), tick what you want and tap *Send now*. A QR code appears.
3. **Receiver**: tap *Receive files* (استلام ملفات) and point the camera at the QR code.
4. The receiver sees what is offered (names and sizes), untick what is not wanted and taps *Receive files*.
5. Files are saved in `Download/<app name>/` (`Download/نقل سريع/` or `Download/Transfer/`), in the folders `Apps`, `Videos`, `Audio`, `Images`
   and `Files`, and show in the Library. A received app is installed only when you tap *Install* and Android agrees.

The connection stays open after the transfer, so either phone can send more until someone taps *End connection*.

## Install

1. Open the [Releases](../../releases) page and download `Transfer-v<version>.apk`. It is one APK for every phone.
2. Allow installing from your browser or file manager when Android asks.
3. For automatic updates, add this repository to [Obtainium](https://github.com/ImranR98/Obtainium).

Needs Android 5.0 (API 21) or newer. **Both phones must run versions of Transfer that speak the same protocol**:
if they do not, the app says so and asks you to update both, so keep them up to date.

What depends on your Android version:

| Android | Private hotspot made by the app | Game data (`Android/data`) | OBB (`Android/obb`) |
|---|---|---|---|
| 5 to 7 | no: connect both phones to the same Wi-Fi, or turn the hotspot on yourself | yes | yes |
| 8 to 9 | yes | yes | yes |
| 10 | yes | yes | yes |
| 11 to 12 | yes | after you pick the app's folder once | after you pick the app's folder once |
| 13 and newer | yes | not possible: Android blocks it for every app | yes, once you allow Transfer to *install unknown apps* |

Game data that arrives before it can be placed waits in the app's own folder and moves by itself, with a progress bar,
after the app is installed (or the permission is given).

## Privacy

No account, no ads and no analytics: Transfer sends nothing to its developers and has no server of its own. The
network permission is only used to reach the other phone over your local Wi-Fi or the hotspot, and to serve the web page
when you share through a browser.

- **Phone to phone**: encrypted with keys made for that one connection (ephemeral ECDH on P-256, AES-256-GCM). The code in
  the QR is a 128-bit secret that is never transmitted, and recorded traffic cannot be decrypted later, even if someone
  photographs the QR afterwards. Every file is also checked with a CRC32 when it arrives.
- **Treat the QR code like a password.** Whoever holds it while the connection is open can join it. Show it only to
  people you trust, tap *End connection* when you are done, and turn *Receive by itself* off in public places.
- **Sharing through a browser** uses plain HTTP: on a shared Wi-Fi others could read the traffic. On the private hotspot
  the app creates, the Wi-Fi password protects it. Every device must be approved by you and you can cut one off at any time.
- **Location**: Transfer does not use your location. Android 8 to 12 asks for the location permission (and the Location
  switch must be on), and Android 13 and newer asks for *Nearby devices*, only because starting a local hotspot needs it.
- **Camera**: only to scan the QR code.

Your settings and received files stay on the device; Android backup is turned off for the app. The About screen has the
developer's info and a WhatsApp link that opens only when you tap it.

## Build

Open the folder in Android Studio (JDK 17+), or run `gradle assembleDebug` (Gradle 8.10.2, Android SDK 35).

Release APKs are built by GitHub Actions when a tag such as `vX.Y.Z` is pushed, and appear on the Releases page.

## Contributors

- MWMods: developer
- [Claude](https://claude.com) (Anthropic): AI assistant, helped with development

## License

Copyright (C) MWMods.

Transfer is free software: you can redistribute it and/or modify it under the terms of the
[GNU General Public License](LICENSE) as published by the Free Software Foundation, either version 3 of the License, or
(at your option) any later version (SPDX: `GPL-3.0-or-later`). It is distributed in the hope that it will be useful, but
WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. The full
text is in the [LICENSE](LICENSE) file.

It uses [ZXing](https://github.com/zxing/zxing) and [ZXing Android Embedded](https://github.com/journeyapps/zxing-android-embedded),
AndroidX, Jetpack Compose and Material Components, and Kotlin coroutines, all under the Apache-2.0 license, which is compatible with
the GPL version 3; the full list is in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md); check each project's own license for the exact terms.

## Contributing

Bug reports and suggestions are welcome as issues. Contributions are accepted under the same license as the project
(GPL-3.0-or-later). For a crash or a sudden close, open Settings > Diagnostics, copy the
report and add it to the issue. Please do not post security problems publicly: contact the developer privately (the
About screen has the contact).

---

## Developer notes

### Source layout

```
app/src/main/kotlin/com/mwmods/transfer/
  core/                        plain Kotlin, no Android APIs: unit-tested on a desktop JVM
    Protocol.kt                wire format, offers (groups and files), the QR link (mwtransfer://)
    Crypto.kt                  ephemeral ECDH, HKDF-SHA256, AES-GCM records
    FileTransferSender.kt      one batch: offer, accept, resume, bytes, CRC
    FileTransferReceiver.kt
    Session.kt                 two-way sessions (host / guest), the batch queue, RetryPolicy
    Resume.kt                  ledger of the files that arrived complete, resume points
    IO.kt                      FileSource / FileSink, send groups, destinations below Android 10
    ReceiveFolders.kt          file type -> Apps / Videos / Audio / Images / Files
    AutoAccept.kt              the rules of "receive by itself"
    DataAccessPolicy.kt        how Android/data and Android/obb can be reached, per Android version
    BrowserServer.kt           HTTP server and web page (BrowserPage) for devices without the app
    Library.kt, MultiSelection.kt, PathPicks.kt, AudioRules.kt   the logic behind the screens
  android/                     everything that touches Android
    MainActivity.kt            activity, navigation, home screen
    SendScreens.kt             the tabs and the selection; MediaBrowser, AudioBrowser, AudioPlayer, MediaPreview,
                               FileBrowser and PickerSelection are the pickers (with their *Data.kt)
    ReceiveScreens.kt          QR, incoming offer, progress, result; InterruptedScreen when a transfer breaks
    TransferService.kt         foreground service that runs the sends and receives; TransferSession is the
                               state shared with the screens
    Connectivity.kt, Net.kt    private hotspot, joining it, local address, QR codes
    ApkInstaller.kt, AppCatalog.kt, AppIcons.kt, AppLibrary.kt, AppStatus.kt, AppCards.kt   apps: list, send, install
    GameData.kt, InstallerObb.kt, PendingData.kt, DataMoveService.kt, DataMoveUi.kt        game data and OBB
    Storage.kt                 where received files are written (MediaStore on Android 10+)
    LibraryScreen.kt, LibraryData.kt        the Library
    ShareApp.kt, BrowserScreens.kt          sharing the app itself, sharing through a browser
    IncomingShare.kt           files handed over by another app's Share button
    ResumeStore.kt             what survives a broken transfer
    SettingsScreen.kt, AppSettings.kt, ThemePrefs.kt, AboutSheet.kt, DiagnosticsScreen.kt, CrashLog.kt
app/src/test/kotlin/com/mwmods/transfer/core/   tests of core/: loopback transfers, a proxy that cuts the connection
                                                mid-file, encryption, sessions, resuming...
```

The texts of the interface are written directly in the Kotlin files, in Arabic and English, through `tr(ar, en)` in
`L10n.kt`; only the app name is in `strings.xml`. The folder under `Download/` is `نقل سريع` or `Transfer`: an existing one
is kept. `targetSdk` is 34 on purpose: 35 forces drawing under the
system bars on Android 15, and the screens do not handle insets.

### How a transfer works

The QR code holds `mwtransfer://<ipv4>:<port>/<code>`, plus `?ssid=..&pass=..&sec=..` when the sender made a hotspot. The
code is 128 random bits. The phone that scans is the *guest* and always dials; the phone that shows the QR is the *host*.

1. **Handshake** (plaintext, the code is never sent): magic, protocol version and an ephemeral P-256 public key from each
   side. Both derive two AES-256-GCM keys (one per direction) with HKDF-SHA256 from the ECDH secret and the code. Someone
   without the code gets different keys and is rejected by the first record.
2. **Offer**: the sender lists groups (plain files, an app with its splits, the data or OBB of an app), each with its files.
   Paths are checked so that nothing can escape the destination folder, and package names are validated.
3. **Accept**, then **resume**: the receiver says which groups it wants and what it already holds of each file (bytes and the
   CRC32 of those bytes).
4. **Bytes**: for each file the sender checks that CRC against the same bytes of its own file; if it matches it sends only
   the rest, otherwise the file goes again from the start. A CRC32 of the whole file ends each file, and files that
   failed it are reported back and sent again. The accept message also carries how many files the receiver allows at once;
   the sender uses the smaller of that and its own setting (1 to 6). The bytes travel as tagged frames (begin, data, end,
   abort, plus heartbeat and cancel / pause notices), so frames of several files can be interleaved on the one encrypted
   connection; with one lane the order is the same as before.

Wrong code, wrong protocol or a stray connection are dropped; the sender keeps waiting. A different protocol version is
reported as "update the app on both devices".

### Two-way sessions, retry and resume

After the first scan both phones can send. Every batch travels over its own TCP connection, always dialled by the guest,
with the same encrypted handshake. The first byte the guest sends inside the encrypted channel is its mode:

- `MODE_CONTROL` stays open for the whole session: the host writes "a batch is waiting" on it, and the guest answers by
  dialling `MODE_PULL`. If the guest closes it, the session is over.
- `MODE_PULL`: the host sends a queued batch to the guest. `MODE_PUSH`: the guest sends a batch to the host.

Only one batch moves at a time; a batch asked for meanwhile is queued and goes right after it, in order.

When something breaks (a Wi-Fi hiccup, a phone that went to sleep, a connection that stalled for 40 s) the batch is not lost:
the guest runs it again by itself with `RetryPolicy` (normal: three tries after 2, 5 and 10 s; intensive: eight tries over
about four minutes), the host keeps its batch at the front of the queue, and the receiving side keeps what had arrived
(`Resume.kt`, `ResumeStore.kt`; on Android 10+ a half-written file waits as a hidden entry in Downloads, and anything
older than a day is forgotten).
A control channel that vanishes without a goodbye is a lost network, not a phone that left, so both sides wait for it to
come back. A tampered record, a malformed offer or another app version is not retried.

### Game data and OBB

`core/DataAccessPolicy.kt` is the one table the sender, the receiver and the screens all use.

- **Android 10 and below**: plain files, with the storage permission.
- **Android 11 and 12**: a folder grant per app through the Storage Access Framework; the app must be installed first, so
  data that arrives earlier waits in `pending-data/` inside the app's own folder, and `DataMoveService` moves it after the
  install.
- **Android 13 and newer**: `Android/data` is closed to every app. OBB works only for an app you allowed to *install unknown
  apps* (an installer may put OBB files next to the apps it installs), and the app need not be installed. Nothing in the
  permission says that Android has really switched the app's view of the storage, so `InstallerObb.kt` decides by writing
  a test file, not by looking at the permission.

### Receive by itself

`core/AutoAccept.kt`. A connection only exists because someone scanned the QR code, so the code is what authorises it; the
rules only decide what is still worth a question. The user is still asked when the offer has apps or game data (unless
the second switch is on), when it would leave less than 150 MB free, or when this Android version cannot take it (game
data on Android 13+). It works only inside a connection you started, and the setting is per phone.

### Sharing through a browser

`BrowserServer` is a small HTTP/1.1 server (port 8080 if free, otherwise any free port); every connection serves one request.

```
GET  /<token>/                 the page
POST /<token>/api/join         asks to join; the owner sees an approval prompt
GET  /<token>/api/status?sid=  pending | approved | denied
GET  /<token>/api/files?sid=   the files on offer
GET  /<token>/dl/<index>?sid=  one file (Range supported, so downloads resume)
PUT  /<token>/up?sid=&name=    a file from the browser
```

Protection: a random 64-bit token in the path, the owner's approval of each device, and a session id bound to the device's
IP address. When the app made the hotspot, the first step of the screen is a standard "join this Wi-Fi" QR and the second
is the page's QR. The app can also offer its own APK on the page (*Share the app itself*); apps split into several APKs
are not offered through a browser, because a browser cannot install them.

### Permissions

| Permission | Used for |
|---|---|
| `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE` | the local sockets between the phones, joining and leaving the temporary Wi-Fi |
| `NEARBY_WIFI_DEVICES` (13+, never for location), `ACCESS_FINE_LOCATION` (up to 12) | starting the private hotspot |
| `ACCESS_LOCAL_NETWORK` (17+, same *Nearby devices* group) | Android 17 fails every socket to or from the other phone (EACCES) without it, so it is asked at start-up and before a receive |
| `CAMERA` (optional hardware) | scanning the QR code |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `WAKE_LOCK`, `POST_NOTIFICATIONS` | keeping a transfer alive with its progress notification |
| `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO` (13+), `READ_EXTERNAL_STORAGE` (up to 12), `WRITE_EXTERNAL_STORAGE` (up to 10) | the photo, video and music pickers and the Library |
| `MANAGE_EXTERNAL_STORAGE` (11+, *All files access*) | the in-app file browser of the *Files* tab |
| `REQUEST_INSTALL_PACKAGES` | installing received apps, and writing OBB on Android 13+ |
