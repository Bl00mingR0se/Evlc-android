Self-test of the music file router of E-VLC (MidiSynth, WavWriter, ChiptuneFormat). It uses no Android class and runs on a desktop JDK 8 or later.
It builds Standard MIDI Files, renders them and checks the WAV header and length, the tuning of every instrument family (Goertzel), bad and truncated files,
4000 fuzzed files, RMID and SMPTE files, cancellation, 100 voices at once, the speed of a 15 minute piece and the recognition of every file type.

From the root of the repository:

  mkdir -p /tmp/chip-out
  javac --release 8 -d /tmp/chip-out application/vlc-android/src/org/videolan/vlc/media/chiptune/*.java tools/chiptune-selftest/org/videolan/vlc/media/chiptune/SelfTest.java
  java -cp /tmp/chip-out org.videolan.vlc.media.chiptune.SelfTest

It prints the number of checks and failures, and exits with 1 if one failed. It is not part of any Gradle module and the CI build does not run it.
