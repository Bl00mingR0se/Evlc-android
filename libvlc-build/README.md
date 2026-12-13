# libvlc rebuild

E-VLC plays media with libvlc, the engine of VLC. Until now it has used the finished package that VideoLAN publishes on Maven
Central, `org.videolan.android:libvlc-all:4.0.0-eap29`, with one repair made to the compiled library after the fact
(`.github/scripts/patch-libvlc.py`). That works for a change of a few machine instructions and for nothing bigger. This folder
is the start of something better: building libvlc ourselves from VLC's source, with a few reviewed source fixes on top.

The test (debug) builds of the app take the rebuilt package from the release `libvlc-rebuilt-4.0.0-eap29` as soon as it exists
and is pinned (see "Using the rebuilt package" below); the stable builds still take the package from Maven Central, repaired,
until a rebuilt package has been tried on a phone. The build of the app and this rebuild do not start each other: the app's
workflow ignores every change in this folder and in the workflows of the rebuild.

## Why

* The package was built from VLC commit `c84ef1eda4` (10 June 2026; the library says `4.0.0-dev-37538-gc84ef1eda4`). No newer
  libvlc 4 package is published, and the VLC source has moved on since: the fixes in the table below were made after it.
* Several problems of the roadmap are in libvlc's native code, where the app cannot reach them. VideoLAN has already fixed some
  of them in the source after that commit:

  | Roadmap item | What VideoLAN fixed after the package was built | VLC commit |
  |---|---|---|
  | 8: speed and A/V sync | the delay of the audio stream was computed wrongly at a playback speed other than 1; the samples that the filters give back when the stream ends were not counted | `486fbfbe83`, `8b56c47860` |
  | 8: speed and A/V sync | after buffering, the clock was started without the playback speed (a long stall at 0.25x, and buffering again above 1x) | `77a5cc11b4` |
  | 11: external display | the native window of the video was not released when the video output closed (only in the output that uses ASurfaceControl) | `e31609fda8` |
  | 12: Opus | the Opus sample rate was reported as the original input rate instead of 48 kHz (VideoLAN says playback is not affected, the times of Opus inside MP4 were) | `e94dce30f9` |
  | 7: audio, possibly | the audio clock kept a stale id after a seek, which gave silence right after the seek (not shown to be the second-video problem) | `95ca11a5bf` |
  | the preparser crash | the race that `patch-libvlc.py` repairs in the binary | `ee4c2d8e` |

  The other items (9, 10) have no fix in libvlc to take: 9 is about files the app has to find, and for 10 there is nothing
  since that commit that touches the listing of SMB folders.
* Later items need a rebuild too: for example the NTLMv2 timestamp bug of the SMB library (roadmap item 20) is in a library that
  is compiled into libvlc.

## What is in this folder

* `README.md`: this file.
* `build-trigger.txt`: the settings of the rebuild (CPU types, variants, publish yes or no). Push a change to it and the
  workflow `libvlc-build.yml` starts with them.
* `patches/vlc/`: the fixes for VLC, one file per VLC commit, in the order of `series.txt` (which also names the roadmap item of
  each). Each file is the commit as VideoLAN wrote it (author, date, message, a link to the commit) plus a note of E-VLC.
  Number 7 of them is adapted: the package's VLC has `b_paused` where today's VLC has `EsOutIsPaused()`.
* `prepare-sources.sh`: fetches libvlcjni at the commit of the package, VLC at the commit that libvlcjni pins, and puts on the
  six patches of libvlcjni itself and (for the variant `patched`) the patches of `patches/vlc`.
* `build-in-container.sh`: what runs inside VideoLAN's build image: VideoLAN's finished contribs, then `compile-libvlc.sh` of
  libvlcjni exactly as its own CI runs it, then the libraries stripped as the package has them.
* `compare-libs.py`: compares rebuilt libraries with the published ones (size, compiler, alignment, the sections, the symbols).
* `assemble-aar.py`: puts the rebuilt libraries into a copy of the published package, writes the Maven files (`.aar`, `.pom`,
  `.module` with the new size and checksums) and `SHA256SUMS`.
* `use-rebuilt-libvlc.py`: what the app builds run to take the rebuilt package (see below), and to check that the finished APK
  holds it.
* `rebuilt-package.txt`: the pin: the SHA-256 of the package that the app builds may use, and the CPU types that were rebuilt.
* `recon-trigger.txt`: change the number in it and push, and the workflow `libvlc-recon.yml` runs once more.

The workflows are in `.github/workflows/`:

* `libvlc-build.yml` ("libvlc rebuild (manual)"): the rebuild. One job per CPU type and variant (about three minutes each, the
  contribs come finished from VideoLAN), then
  one job that compares, assembles the package and, when asked, publishes it as the release `libvlc-rebuilt-4.0.0-eap29`. The
  log of each build job is on its own branch, `libvlc-build-<cpu type>-<variant>`, and the comparison and the report of the
  package are on the branch `libvlc-build`.
* `libvlc-recon.yml` ("libvlc rebuild, look around"): builds nothing. It reads the build scripts of libvlcjni, checks which commit
  of it matches the package, whether VideoLAN still publishes the finished contribs for the VLC commit, whether the patches
  apply and how big the build image is. The answers are on the branch `libvlc-recon`.

## How the rebuild is checked

The published package was built from libvlcjni `a8d53a9151` and VLC `c84ef1eda4`, with assertions on (it is not a release
build), by Android clang 21 of NDK r29. The variant `plain` repeats exactly that. It is not expected to be the same file bit
for bit (VLC puts the date and the hashes of its own commits into the library), but the compiler, the alignment of the
segments, the sizes of the sections and the set of exported symbols have to match the published library. Only when they do
is the variant `patched` trusted to be the same engine plus the patches, and nothing else.

Result of the second run (all four CPU types, `plain` against the published package): compiler and linker (Android clang
21.0.0, LLD 21), the alignment of the segments (16 KB), the libraries that each one needs, the number of assertion messages
(210; 208 on x86) and the exported symbols (37,966 on arm64-v8a, 39,466 on armeabi-v7a, 35,686 on x86, 38,544 on x86_64) are the
same; libvlcjni.so has exactly the size of the published one, libvlc.so is 320 to 448 bytes smaller (the sections `.text` and
`.rodata` differ by that, the paths of the build and the hash of the commit that VLC prints are different); libc++_shared.so is
the same file. The variant `patched` has the same figures, with libvlc.so a little different (the patches) and the version
string of VLC `4.0.0-dev-37556-g144ddacfb5` (12 commits more than `plain`).

## Using the rebuilt package

1. Run the workflow with `publish=yes` (all four CPU types, variant `patched`): it makes the package and publishes the files as
   the release `libvlc-rebuilt-4.0.0-eap29` (prerelease). Two runs do not give the same bytes, so the SHA-256 of the package is
   new every time.
2. Write the SHA-256 of the `.aar` (it is in the notes of the release and on the branch `libvlc-build`) into
   `rebuilt-package.txt` and push. Only a package with that SHA-256 is used.
3. `use-rebuilt-libvlc.py` downloads the release, checks every file against the SHA-256 list of the release and the package
   against the pin, and writes it to `build/repaired-libvlc`, the local Maven repository that `build.gradle.kts` puts first. If
   anything does not fit it removes what it wrote and the build goes on with the package of Maven Central (the debug build then
   repairs that one instead). After the build, `--check-apk` compares the GNU build-id of every `libvlc.so` and `libvlcjni.so`
   of the APK with the one in the package: an APK that was not built with the rebuilt libraries is reported.

## Licence

libvlc is free software under the GNU Lesser General Public License, version 2.1 or later. Every change that a rebuilt libvlc
carries is a patch file in this repository, so the source of what E-VLC ships is public. A rebuilt library is a modified copy
and not VideoLAN's own file: VideoLAN did not make it and does not support it.
