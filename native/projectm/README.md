# libevlc_projectm: Milkdrop presets for the E-VLC visualizer

E-VLC's visualizer can show Milkdrop style presets (`.milk` files) that the user imports from the phone. The engine that
reads and draws a preset is **libprojectM** ([projectM-visualizer/projectm](https://github.com/projectM-visualizer/projectm),
GNU Lesser General Public License 2.1 or later), the same engine that VLC uses for its "projectM" visualization on the
desktop. It supports Android (OpenGL ES 3).

## What is here

| File | What it is |
| --- | --- |
| `evlc_projectm.cpp` | The JNI bridge (about 200 lines): make an engine, give it the sound, load a preset, draw a frame, destroy it. Every error that can be caught is given back to Kotlin as a message. |
| `CMakeLists.txt` | Builds libprojectM as a static library and links it with the bridge into ONE library, `libevlc_projectm.so`, per CPU type. Segments are aligned for 16 KB memory pages and nothing but the JNI functions is exported. |

The Kotlin side is `application/vlc-android/src/org/videolan/vlc/gui/visualizer/projectm/`.

## How it gets into the app

The build of the APK does **not** compile this. The manual workflow `.github/workflows/projectm-android.yml`
("libprojectM for Android (manual)") fetches libprojectM, compiles the library for `arm64-v8a` and `armeabi-v7a` with the
Android NDK, checks the result (CPU type, 16 KB alignment, what it needs, what it exports) and publishes the two files as the
release `projectm-android-<version>` of this repository. The build of the APK (`.github/scripts/fetch-projectm.py`, step
"Fetch libprojectM" of `build.yml`) downloads them from there, checks them against `SHA256SUMS` and puts them in
`application/vlc-android/jniLibs/`. When the release is not there the app still builds; the visualizer then has its four
built-in effects and no preset import.

Start the workflow by hand (Actions, "libprojectM for Android (manual)", Run workflow) the first time, and again when the
bridge or the libprojectM version changes.

## Licence

`evlc_projectm.cpp` is part of E-VLC (GNU General Public License 2 or later, see `COPYING` in the root of the repository).
libprojectM is LGPL 2.1 or later; it is linked into `libevlc_projectm.so`, which is therefore distributed under the terms
of the GPL (section 3 of the LGPL allows that). The source of the libprojectM version that was used is named in the notes of
the release (a tag and a commit of the projectM repository), together with the commands that were run (this file, the
`CMakeLists.txt` and the workflow).
