#!/usr/bin/env bash
# Installs the APK on the running emulator, starts it and writes down what happened.
# Run by .github/workflows/smoke-test.yml inside the emulator step (adb is on the PATH).
#
# Reads:   APK_DIR  folder that holds the APK (default: apk)
# Writes:  OUT_DIR  (default: smoke-out)
#            RESULT.txt           one-line verdicts
#            install.txt          what "adb install" printed: the reason Android gives when it refuses a package
#            install-logcat.txt   what the package manager logged while installing
#            package-info.txt     what Android knows about the installed package (permissions, signature, flags)
#            logcat-crash.txt     the crash buffer after the launch
#            logcat-app.txt       the lines of the launch that tell about the app (VLC/ tags, crashes, native signals)
#            screen-text.txt      the text that was on the screen after the launch
#            screenshot.png       the screen after the launch
#
# The exit code is 1 only when the package could not be installed: a crash on start is reported in RESULT.txt.
set -u

apk_dir="${APK_DIR:-apk}"
out="${OUT_DIR:-smoke-out}"
mkdir -p "$out"
: > "$out/RESULT.txt"
say() { echo "$*" | tee -a "$out/RESULT.txt"; }

apk="$(ls "$apk_dir"/*.apk 2>/dev/null | head -n 1)"
[ -n "$apk" ] || { say "ERROR: no APK in $apk_dir"; exit 1; }

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
bt="$(ls -d "$sdk"/build-tools/* 2>/dev/null | sort -V | tail -n 1)"
pkg="$("$bt/aapt2" dump badging "$apk" 2>/dev/null | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -n 1)"
say "apk:      $(basename "$apk") ($(stat -c %s "$apk") bytes)"
say "package:  ${pkg:-unknown}"

{
  echo "### emulator"
  for p in ro.product.model ro.build.version.release ro.build.version.sdk ro.product.cpu.abilist ro.build.fingerprint; do
    printf '%s = %s\n' "$p" "$(adb shell getprop "$p" | tr -d '\r')"
  done
} | tee "$out/emulator.txt"

adb logcat -c || true

# ---- install ----------------------------------------------------------------------------------------------------------
{
  echo "### adb install -r -t $(basename "$apk")"
  adb install -r -t "$apk" 2>&1
  echo "exit code: $?"
} | tee "$out/install.txt"

if grep -q "NO_MATCHING_ABIS" "$out/install.txt"; then
  # an x86_64 image without ARM translation: install the arm64 libraries anyway, to test the rest of the package
  {
    echo "### the image has no ARM translation: adb install --abi arm64-v8a"
    adb install -r -t --abi arm64-v8a "$apk" 2>&1
    echo "exit code: $?"
  } | tee -a "$out/install.txt"
fi

adb logcat -d 2>/dev/null | grep -iE "PackageManager|PackageInstaller|installd|ParsingPackageUtils|PackageParser|PermissionManager|InstallPackageHelper|ApkSignatureVerifier" | tail -n 120 > "$out/install-logcat.txt" || true

installed=0
if [ -n "$pkg" ] && adb shell pm path "$pkg" 2>/dev/null | grep -q '^package:'; then installed=1; fi
if [ "$installed" = 1 ]; then say "install:  OK"; else say "install:  FAILED (see install.txt and install-logcat.txt)"; fi
[ "$installed" = 1 ] || exit 1

adb shell dumpsys package "$pkg" 2>/dev/null | head -n 600 > "$out/package-info.txt" || true

# ---- start ------------------------------------------------------------------------------------------------------------
adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
adb shell appops set "$pkg" MANAGE_EXTERNAL_STORAGE allow 2>/dev/null || true
adb logcat -c || true
adb shell monkey -p "$pkg" -c android.intent.category.LAUNCHER 1 2>&1 | tail -n 3 | tee "$out/launch.txt"

# ARM code runs through a translation layer here, so give the app time
for i in 1 2 3 4 5 6 7 8; do sleep 8; if ! adb shell pidof "$pkg" > /dev/null 2>&1; then break; fi; done
sleep 6

pid="$(adb shell pidof "$pkg" 2>/dev/null | tr -d '\r')"
if [ -n "$pid" ]; then say "started:  yes (process $pid is running)"; else say "started:  NO (the process is gone)"; fi

adb logcat -d -b crash > "$out/logcat-crash.txt" 2>&1 || true
adb logcat -d 2>/dev/null | grep -E "FATAL EXCEPTION|AndroidRuntime|Process: ${pkg}|VLC/|libvlc|ANR in|Fatal signal|UnsatisfiedLinkError|ClassNotFoundException|NoClassDefFoundError|SecurityException|ActivityNotFoundException" | tail -n 250 > "$out/logcat-app.txt" || true
if grep -qE "FATAL EXCEPTION|Fatal signal" "$out/logcat-crash.txt" "$out/logcat-app.txt" 2>/dev/null; then say "crash:    YES (see logcat-crash.txt)"; else say "crash:    none seen"; fi

adb shell dumpsys activity activities 2>/dev/null | grep -E "topResumedActivity|mResumedActivity|ResumedActivity" | head -n 3 | tee -a "$out/launch.txt"

adb exec-out screencap -p > "$out/screenshot.png" 2>/dev/null || true
adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 || true
adb pull /sdcard/ui.xml "$out/ui.xml" > /dev/null 2>&1 || true
if [ -f "$out/ui.xml" ]; then
  sed -E 's/></>\n</g' "$out/ui.xml" | sed -nE 's/.* text="([^"]+)".*/\1/p' > "$out/screen-text.txt" || true
  rm -f "$out/ui.xml"
fi
say "screen:   $(wc -l < "$out/screen-text.txt" 2>/dev/null || echo 0) text lines (screen-text.txt), screenshot.png"

# ---- tour (only when the workflow was started with "tour") ---------------------------------------------------------------
# A walk through the screens in the light and in the dark look with a screenshot of each (.github/scripts/stress_tour.py)
if [ "${TOUR:-false}" = "true" ]; then
  here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
  say "tour:     starting"
  APP_PACKAGE="$pkg" OUT_DIR="$out" python3 -I "$here/stress_tour.py" || true
  say "tour:     done, $(ls "$out/tour" 2>/dev/null | grep -c -E '\.(jpg|png)$') screenshots (tour/TOUR.txt)"
fi
exit 0
