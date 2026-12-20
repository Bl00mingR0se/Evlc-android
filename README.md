# EVLC Media Player

**EVLC Media Player** (EVLC stands for Extended Legacy Video Client & Media Player) is an independent, open-source media player for Android and Android TV. It is built on the code of
[VLC for Android](https://code.videolan.org/videolan/vlc-android) and adds a live TV guide, live-stream recording (DVR)
and an optional Cloud DVR that keeps your recordings in your own Google Drive or OneDrive.

> **EVLC is an unofficial fork. It is not VLC.** It is not made, endorsed or supported by VideoLAN, and it is not the
> official Android port of VLC. It is based on VLC for Android, which is made by VideoLAN and the VLC for Android
> contributors, and it keeps their license (GPLv2 or later). *VLC* and the VLC cone are trademarks of VideoLAN.
> Please report problems with EVLC in [this project's issues](https://github.com/Bl00mingR0se/Evlc-android/issues),
> not to VideoLAN.

Website: <https://extendedmediaplayer.com> ·
[Privacy Policy](https://extendedmediaplayer.com/privacy/) ·
[Terms of Use](https://extendedmediaplayer.com/terms/)

- [What EVLC adds](#what-evlc-adds)
- [Download](#download)
- [Source code and license](#source-code-and-license)
- [Project Structure](#project-structure)
- [LibVLC](#libvlc)
- [Build](#build)
- [Contribute](#contribute)
  - [Translations](#translations)
- [Issues and feature requests](#issues-and-feature-requests)
- [Acknowledgements](#acknowledgements)

## What EVLC adds

- **Your own TV guides.** Add M3U playlists and XMLTV guides, browse channels with what is on now and next, and play a
  channel with one tap.
- **Live-stream recording (DVR).** Record a stream while you watch something else. Long-press a show in the guide to
  record it or to schedule it; recording carries on in the background.
- **Cloud DVR (in development).** Optionally sign in to your own Google Drive or OneDrive. Recordings are saved to one
  place at a time: a folder on the phone, or the drive. With a drive, they go to an "EVLC DVR" folder in your account
  (and are deleted from the phone once the drive holds them), and every device signed in to the same account sees the
  same library.
- **Dolby Atmos routing.** The app detects what your audio output can take and routes the sound accordingly, with a
  manual override in Advanced settings.
- **A song and its music video.** Link an audio track to a video and switch between the two from the same moment.
- **Better live streams.** A larger buffer for network streams, and a stop button for live streams.
- **Installs next to VLC.** EVLC has its own application ID (`io.github.bl00mingr0se.evlc`), so it does not replace or
  clash with the VLC app.

Everything else is what VLC for Android already does: it plays almost any video and audio format, supports subtitles and
several audio tracks, and can browse local folders and network shares.

EVLC has no accounts, no ads and no analytics, and the developer runs no server that receives your data. See the
[Privacy Policy](https://extendedmediaplayer.com/privacy/).

## Download

EVLC is in active development. The builds on the [Releases page](https://github.com/Bl00mingR0se/Evlc-android/releases)
are test builds (debug APKs, one universal file for ARM phones with arm64-v8a and armeabi-v7a code): they can be unstable,
and features may change.

## Source code and license

EVLC is licensed under [GPLv2 (or later)](COPYING), the same license as VLC for Android. Android libraries make this,
de facto, a GPLv3 application. The VLC engine (LibVLC) is licensed under the LGPL by VideoLAN; see the
[VideoLAN legal page](https://www.videolan.org/legal.html).

- **The complete source code is in this repository.** Every APK on the Releases page is built by GitHub Actions
  ([`.github/workflows/build.yml`](.github/workflows/build.yml)) from the commit that its release notes name, so the
  source of a build is that commit.
- **What was changed.** EVLC modifies VLC for Android. Every change, with its date, is recorded in this repository's
  [commit history](https://github.com/Bl00mingR0se/Evlc-android/commits/master). The copyright and license notices of
  the original files are kept.
- **Native libraries.** LibVLC and the medialibrary are VideoLAN's prebuilt libraries from Maven Central
  (`org.videolan.android:libvlc-all` and `org.videolan.android:medialibrary-all`; the versions are set in
  [`build.gradle.kts`](build.gradle.kts)). EVLC does not rebuild or change them. Their source code is published by
  VideoLAN at <https://code.videolan.org/videolan>. If you cannot find the source of something that is in an EVLC
  build, open an issue and it will be pointed out to you.

## Project Structure

EVLC keeps the folder layout of VLC for Android. Here are the current folders of the project:

- application : Android application source code, organized by modules.
- buildsystem : Build scripts, CI and maven publication configuration
- build-logic : Gradle convention plugins used by the build
- medialibrary : Medialibrary gradle module
- docs : The pages of the EVLC website (home page, privacy policy, terms of use)
- .github : The GitHub Actions workflow that builds EVLC, and its helper scripts

## LibVLC

LibVLC is the Android library embedding the VLC engine, developed by VideoLAN, which provides a lot of multimedia
features, like:

- Play every media file formats, every codec and every streaming protocols
- Hardware and efficient decoding on every platform, up to 8K
- Network browsing for distant filesystems (SMB, FTP, SFTP, NFS...) and servers (UPnP, DLNA)
- Playback of Audio CD, DVD and Bluray with menu navigation
- Support for HDR, including tonemapping for SDR streams
- Audio passthrough with SPDIF and HDMI, including for Audio HD codecs, like DD+, TrueHD or DTS-HD
- Support for video and audio filters
- Support for 360 video and 3D audio playback, including Ambisonics
- Ability to cast and stream to distant renderers, like Chromecast and UPnP renderers.

And more.

![LibVLC stack](https://images.videolan.org/images/libvlc_stack.png)

VideoLAN publishes the `.aar` of LibVLC on [Maven](https://search.maven.org/artifact/org.videolan.android/libvlc-all),
and sample code in its [libvlc-android-samples](https://code.videolan.org/videolan/libvlc-android-samples) project.

## Build

EVLC builds with Gradle. The debug APK is built by GitHub Actions on every change; the exact steps are in
[`.github/workflows/build.yml`](.github/workflows/build.yml). In short, after the setup steps of the workflow:

```bash
buildsystem/compile-remoteaccess.sh --download --main
buildsystem/compile.sh --init -vlc4
./gradlew assembleDebug -PforceVlc4=true
```

The native libraries are downloaded from Maven as prebuilt libraries; EVLC does not build LibVLC itself. To build LibVLC
from source, follow VideoLAN's [AndroidCompile wiki page](https://wiki.videolan.org/AndroidCompile/).

## Contribute

EVLC is free and open source software, and contributions are welcome. If you want to contribute to the UI or add a new
feature, please open an issue first so there can be a discussion about it. Pull requests are proposed here, on GitHub.

### Translations

EVLC includes the translations of VLC for Android, which VideoLAN's translators maintain on
[Transifex](https://app.transifex.com/yaron/vlc-trans/dashboard/). The screens that EVLC adds are in English only for now.

## Issues and feature requests

Use the [issues of this project](https://github.com/Bl00mingR0se/Evlc-android/issues). Look for existing issues first and
give as much useful detail as you can: the app version (shown in the About screen), your device and your Android version.

**Please do not report problems with EVLC to VideoLAN.** VideoLAN does not support this app. Its own bug tracker, forum
and mailing lists are for the official VLC apps.

## Acknowledgements

EVLC would not exist without VLC, LibVLC and VLC for Android, made by [VideoLAN](https://www.videolan.org/) and its many
contributors, who release them as free software.
