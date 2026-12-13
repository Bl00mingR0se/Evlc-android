# tags-check

A snapshot used by the "tags" job of `.github/workflows/libvlc-recon.yml` (branch master): the Kotlin engine of the E-VLC tag editor
(`application/vlc-android/src/org/videolan/vlc/tags`, without the Android parts), a command line harness (`TagsCli.kt`), the
reference version in Python (`tags_mirror.py`), the test files (short synthetic tones made with ffmpeg) and the comparison driver
(`diff_test.py`). The job compiles the engine with the Kotlin compiler of the app, runs both on the same files (also damaged ones) and
compares the results byte for byte. The answers are published on the branch `tags-recon`.
