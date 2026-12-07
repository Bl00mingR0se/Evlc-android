#!/usr/bin/env bash
# A stress test of the E-VLC APK on an Android 15 emulator, with the adb log watched the whole time.
# Run by .github/workflows/stress-test.yml inside the emulator step (adb is on the PATH, the working directory is the checkout).
#
# What it does, in this order (every step is also written to TIMELINE.txt):
#   setup        install the APK, become root, start the log capture, the log monitor and the snapshots
#   onboarding   walk through the first-run screens (the DVR buttons are checked there)
#   tour         the five tabs of the main screen, the More tab (the DVR tile must not be there yet)
#   churn        many cold starts, some of them killed in the middle of the start
#   lifecycle    rotations, dark/light, font and display size, Home and back, memory trimming, kill and restore, screen off
#   screens      About, Streams, History, the DVR browser (before the setup), the settings, the feedback screen
#   audio        a few MP3s: play, pause, seek, stop, and a minute of playback with the screen off
#   video        real and generated clips: play, seek, rotate, Home and back
#   streams      a local web server: live MPEG-TS, HLS, progressive HTTP, Kodi style headers, and streams that stall or fail
#   guide-kodi   the user's playlist (kodi.m3u8 and its programme listing) added through the real "Add a TV guide" dialog
#   guide-local  a local playlist with programmes: now and next, Kodi headers, recording is refused before the setup
#   dvr          the recordings folder through the system picker, the DVR browser, a recording and its deletion
#   visualizer   the visualizer with music: the built-in effects, then Milkdrop presets imported through the system folder
#                picker, shown, changed, paused, rotated and deleted (a native crash of the engine is what this looks for)
#   monkey       random taps, swipes and keys
#   final        crash, ANR and native crash counts, memory, open files, the verdict
#
# Output (everything in OUT_DIR is published on the branch "stress-test", the folder RAW_DIR never is):
#   RESULT.txt  the verdict and the numbers          CHECKS.txt  every check with PASS, WARN or FAIL
#   TIMELINE.txt  the phases with their times        MONITOR.txt  the suspicious lines of the adb log, live
#   memory-timeline.txt  memory, files and threads once a minute      logcat-full.txt.gz  the whole adb log (at the end)
#   crash-excerpts.txt  the log around every crash   screens/  what was on the screen   shots/  screenshots
# Web addresses are hidden in everything that is published (stress_redact.py): the repository is public.
#
# The emulator is an x86_64 image that runs the arm64 code of the APK through a translation layer: a crash that has frames
# of the translator is not necessarily a crash on a phone, and the speed says nothing about a phone.
#
# The exit code is 1 only when the package could not be installed or used at all.
set -u

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
apk_dir="${APK_DIR:-apk}"
quick="${QUICK:-false}"
port="${MEDIA_PORT:-8080}"
guide_url="${GUIDE_URL:-https://raw.githubusercontent.com/doms9/iptv/refs/heads/default/M3U8/kodi.m3u8}"
guide_xmltv="${GUIDE_XMLTV:-https://raw.githubusercontent.com/doms9/iptv/refs/heads/default/M3U8/TV.xml}"
host="10.0.2.2"

mkdir -p "${OUT_DIR:-stress-out}/shots" "${OUT_DIR:-stress-out}/screens" "${RAW_DIR:-stress-raw}"
out="$(cd "${OUT_DIR:-stress-out}" && pwd)"
raw="$(cd "${RAW_DIR:-stress-raw}" && pwd)"
media="$(cd "${MEDIA_DIR:-stress-media}" 2>/dev/null && pwd)" || media="$PWD/${MEDIA_DIR:-stress-media}"
: > "$out/RESULT.txt"; : > "$out/CHECKS.txt"; : > "$out/TIMELINE.txt"; : > "$raw/logcat-all.txt"; : > "$raw/monitor.raw"
echo init > "$raw/phase.txt"

if [ "$quick" = "true" ]; then
  mode=quick; max_seconds=1800
  churn=3; rotations=4; lifecycle_loops=2; scroll_rounds=5; guide_plays=2; soak_seconds=10
  monkey_seeds="1337"; monkey_events=150
  audio_files="music-gen-tags.mp3"; video_files="video-gen-subs.mkv"
else
  mode=full; max_seconds=4500
  churn=25; rotations=20; lifecycle_loops=8; scroll_rounds=30; guide_plays=5; soak_seconds=45
  monkey_seeds="1337 7 424242"; monkey_events=1500
  audio_files="music-1.mp3 music-2.mp3 music-3.mp3 music-gen-tags.mp3 music-gen-mono.mp3"
  video_files="video-bbb-360.mp4 video-bbb-720.mp4 video-gen-hevc.mp4 video-gen-vp9.webm video-gen-subs.mkv"
fi

# ---- small helpers ----------------------------------------------------------------------------------------------------
t0=$(date +%s)
elapsed() { echo $(( $(date +%s) - t0 )); }
mmss() { printf '%02d:%02d' $(( $1 / 60 )) $(( $1 % 60 )); }
nap() { if [ "${STRESS_FAST:-0}" = 1 ]; then return 0; fi; sleep "$1"; }
bgnap() { if [ "${STRESS_FAST:-0}" = 1 ]; then sleep 1; else sleep "$1"; fi; }
log() { echo "[$(mmss "$(elapsed)")] $*" | tee -a "$out/TIMELINE.txt"; }
out_of_time() { [ $(( max_seconds - $(elapsed) )) -le 0 ]; }

checks_pass=0; checks_warn=0; checks_fail=0; shots_taken=0; crash_dialogs=0
check() {  # check PASS|WARN|FAIL text...
  local level="$1"; shift
  case "$level" in PASS) checks_pass=$((checks_pass + 1));; WARN) checks_warn=$((checks_warn + 1));; *) level=FAIL; checks_fail=$((checks_fail + 1));; esac
  echo "[$(cat "$raw/phase.txt" 2>/dev/null)] $level  $*" | tee -a "$out/CHECKS.txt"
}
phase() { echo "$1" > "$raw/phase.txt"; log "PHASE $1"; }

ash() { timeout "${ADB_T:-60}" adb shell "$@" 2>&1 | tr -d '\r'; }
ui() { python3 -I "$here/stress_ui.py" "$@"; }
redact() { python3 -I "$here/stress_redact.py" "$@"; }

pkg=""; rooted=0; width=1080; height=2400
pid_of() { ash "pidof $pkg" | head -n 1 | tr -d '[:space:]'; }
alive() { [ -n "$(pid_of)" ]; }
top_activity() { ash "dumpsys activity activities" | grep -m 1 "topResumedActivity" | sed -E 's/.* ([^ /]+\/[^ ]+) t[0-9]+.*/\1/'; }
playback_state() { ash "dumpsys media_session" | ui mediastate "$pkg"; }
launch_app() { ash "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $pkg/org.videolan.vlc.StartActivity"; }
key() { ash "input keyevent $*" > /dev/null; }
swipe() { ash "input swipe $1 $2 $3 $4 ${5:-300}" > /dev/null; }
shot() {  # a screenshot that is published
  [ "$shots_taken" -ge 45 ] && return 0
  shots_taken=$((shots_taken + 1))
  timeout 40 adb exec-out screencap -p > "$out/shots/$1.png" 2>/dev/null || true
  [ -s "$out/shots/$1.png" ] || rm -f "$out/shots/$1.png"
}

ui_dump() {  # the screen as XML in $raw/ui.xml; 0 when it worked (uiautomator often fails while a video plays)
  local i
  for i in 1 2 3; do
    ash "rm -f /sdcard/stress-ui.xml" > /dev/null
    if timeout 40 adb shell uiautomator dump /sdcard/stress-ui.xml 2>&1 | grep -q "dumped to"; then
      timeout 30 adb exec-out cat /sdcard/stress-ui.xml > "$raw/ui.xml" 2>/dev/null
      [ -s "$raw/ui.xml" ] && return 0
    fi
    nap 2
  done
  return 1
}
tap_xy() { ash "input tap $1 $2" > /dev/null; }
tap() {  # tap [selectors of stress_ui.py find]: looks at the screen and taps the first match; 1 when there is none
  local xy
  ui_dump || return 1
  xy="$(ui find "$raw/ui.xml" "$@")" || return 1
  # shellcheck disable=SC2086
  tap_xy $xy
}
tap_nav() { tap --text "$1" --exact --below 0.8; }
see() { ui_dump && ui find "$raw/ui.xml" "$@" > /dev/null; }   # is it on the screen
wait_for() {  # wait_for SECONDS selectors...
  local limit="$1" end; shift
  [ "${STRESS_FAST:-0}" = 1 ] && limit=2
  end=$(( $(date +%s) + limit ))
  while [ "$(date +%s)" -lt "$end" ]; do
    see "$@" && return 0
    nap 2
  done
  return 1
}
screen_texts() { ui_dump && ui texts "$raw/ui.xml"; }
type_text() { local t="${1// /%s}"; ash "input text '$t'" > /dev/null; }
hide_keyboard() { if ash "dumpsys input_method" | grep -q "mInputShown=true"; then key KEYCODE_BACK; nap 1; fi; }
wait_playing() {  # wait_playing SECONDS: 0 as soon as the media session of the app says PLAYING
  local limit="$1" end
  [ "${STRESS_FAST:-0}" = 1 ] && limit=2
  end=$(( $(date +%s) + limit ))
  while [ "$(date +%s)" -lt "$end" ]; do
    [ "$(playback_state)" = PLAYING ] && return 0
    nap 3
  done
  return 1
}
stop_playback() {
  key KEYCODE_BACK; nap 1; key KEYCODE_MEDIA_STOP; nap 2
  if [ "$(playback_state)" = PLAYING ]; then ash "am force-stop $pkg" > /dev/null; nap 2; check WARN "playback did not stop after Back and Stop: the app was stopped"; fi
}
dismiss_dialogs() {  # a crash or "not responding" dialog of Android blocks every tap: close it and count it
  ui_dump || return 0
  if ui find "$raw/ui.xml" --text "periodically look for updates" > /dev/null; then   # leftover question of older builds
    tap --text "No" --exact; nap 2; ui_dump || return 0
  fi
  if ui find "$raw/ui.xml" --text "keeps stopping" > /dev/null || ui find "$raw/ui.xml" --text "has stopped" > /dev/null || ui find "$raw/ui.xml" --text "isn't responding" > /dev/null; then
    crash_dialogs=$((crash_dialogs + 1))
    check WARN "Android showed a crash or not-responding dialog (number $crash_dialogs)"
    shot "crash-dialog-$crash_dialogs"
    tap --text "Close app" --exact || tap --text "OK" --exact || tap --text "Wait" --exact || key KEYCODE_BACK
    nap 2
  fi
}
count_log() { local n; n="$(grep -a -c -E "$1" "$raw/logcat-all.txt" 2>/dev/null)"; echo "${n:-0}"; }

# ---- results ----------------------------------------------------------------------------------------------------------
apk=""; apk_name=""; app_version=""; installed=0; verdict_text="not finished yet"; final_done=0
guide_rows_seconds="-"; guide_m3u_entries="-"; guide_programmes="-"; header_result="not tested"; startups_ok="-"
write_result() {
  local crashes native anrs
  crashes="$(count_log "Process: $pkg")"
  native="$(grep -a "Fatal signal" "$raw/logcat-all.txt" 2>/dev/null | grep -a -c -F "${pkg: -15}")"
  anrs="$(count_log "ANR in $pkg")"
  {
    echo "stress test of the E-VLC APK on an Android 15 emulator   ($mode run, $(mmss "$(elapsed)") so far)"
    echo "apk:        ${apk_name:-none} ${app_version}"
    echo "package:    ${pkg:-unknown}   installed: $([ "$installed" = 1 ] && echo yes || echo NO)   root: $([ "$rooted" = 1 ] && echo yes || echo no)"
    echo "phase now:  $(cat "$raw/phase.txt" 2>/dev/null)"
    echo "checks:     $checks_pass pass, $checks_warn warn, $checks_fail FAIL (CHECKS.txt)"
    echo "java crashes of the app in the log:   $crashes"
    echo "native crashes of the app in the log: ${native:-0}"
    echo "ANRs of the app in the log:           $anrs"
    echo "crash dialogs seen on the screen:     $crash_dialogs"
    echo "cold starts that worked:  $startups_ok (startup-times.txt)"
    echo "guide: first channels after ${guide_rows_seconds} s; playlist entries in the cache: ${guide_m3u_entries}; programmes in the listing: ${guide_programmes}"
    echo "kodi headers (User-Agent, Referer) sent to the server: ${header_result}"
    echo "verdict:    ${verdict_text}"
  } > "$out/RESULT.txt"
}

# ---- the app ----------------------------------------------------------------------------------------------------------
apk="$(ls "$apk_dir"/*.apk 2>/dev/null | head -n 1)"
if [ -z "$apk" ]; then echo "ERROR: no APK in $apk_dir"; echo "ERROR: no APK in $apk_dir" > "$out/RESULT.txt"; exit 1; fi
apk_name="$(basename "$apk") ($(stat -c %s "$apk") bytes)"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
bt="$(ls -d "$sdk"/build-tools/* 2>/dev/null | sort -V | tail -n 1)"
pkg="$("$bt/aapt2" dump badging "$apk" 2>/dev/null | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -n 1)"
app_version="$("$bt/aapt2" dump badging "$apk" 2>/dev/null | sed -n "s/^package: .* versionName='\([^']*\)'.*/\1/p" | head -n 1)"
[ -n "$pkg" ] || pkg="${APP_PACKAGE:-io.github.bl00mingr0se.evlc.debug}"

# ---- background jobs ---------------------------------------------------------------------------------------------------
bg_pids=""
logcat_pid=""; server_pid=""
MON_PATTERN='FATAL EXCEPTION|E AndroidRuntime|ANR in |Application Not Responding|Fatal signal|SIGSEGV|SIGABRT|SIGBUS|SIGILL|SIGFPE|am_crash|am_anr|am_low_memory|lowmemorykiller|OutOfMemoryError|StackOverflowError|Abort message|backtrace:|has leaked|Watchdog|DeadObjectException'

monitor_loop() {  # looks at the growing log every few seconds and keeps the suspicious lines, with the phase they came in
  local last=0 tmp="$raw/mon.tmp" n
  while :; do
    bgnap 8
    grep -a -n -E "$MON_PATTERN" "$raw/logcat-all.txt" > "$tmp" 2>/dev/null
    awk -F: -v last="$last" '$1 + 0 > last + 0 { print }' "$tmp" | cut -c 1-420 | sed "s|^|[$(cat "$raw/phase.txt" 2>/dev/null)] |" >> "$raw/monitor.raw"
    n="$(tail -n 1 "$tmp" | cut -d: -f1)"
    [ -n "$n" ] && last="$n"
    # never let the file grow without a limit
    if [ "$(stat -c %s "$raw/monitor.raw" 2>/dev/null || echo 0)" -gt 3000000 ]; then head -c 2000000 "$raw/monitor.raw" > "$raw/monitor.cut" && mv "$raw/monitor.cut" "$raw/monitor.raw"; fi
  done
}

sampler_loop() {  # memory, open files and threads of the app, once a minute
  local pid
  while :; do
    bgnap 60
    pid="$(pid_of)"
    {
      echo "== $(date -u +%T)  elapsed $(mmss "$(elapsed)")  phase $(cat "$raw/phase.txt" 2>/dev/null)  pid ${pid:-none}"
      if [ -n "$pid" ]; then
        echo "   $(ash "dumpsys meminfo $pid" | ui meminfo)"
        echo "   open files: $(ash "ls /proc/$pid/fd 2>/dev/null | wc -l" | tr -d '[:space:]')   threads: $(ash "ls /proc/$pid/task 2>/dev/null | wc -l" | tr -d '[:space:]')"
      fi
    } >> "$out/memory-timeline.txt"
  done
}

refresh_published() {  # the redacted copies of what changes while the test runs
  redact "$raw/monitor.raw" | tail -n 400 > "$out/MONITOR.txt"
  tail -n 600 "$raw/logcat-all.txt" 2>/dev/null | redact > "$out/logcat-tail.txt"
  [ -f "$raw/server.log" ] && tail -n 300 "$raw/server.log" > "$out/server-requests.log"
  write_result
}
publish() {  # publish JOB_STATUS: pushes OUT_DIR to the branch stress-test
  refresh_published
  [ "${STRESS_NO_PUSH:-0}" = 1 ] && return 0
  CI_LOG_BRANCH=stress-test CI_LOG_EXTRA_DIR="$out" JOB_STATUS="$1" timeout 180 bash "$here/push-ci-log.sh" progress >> "$raw/push.log" 2>&1
}
snapshot_loop() { while :; do bgnap 150; publish running; done; }

stop_background() {
  local p
  for p in $bg_pids; do kill "$p" 2> /dev/null; done
  bg_pids=""
}
cleanup() {
  stop_background
  [ -n "$logcat_pid" ] && kill "$logcat_pid" 2> /dev/null
  [ -n "$server_pid" ] && kill "$server_pid" 2> /dev/null
  pkill -f "stress_media.py serve" 2> /dev/null
  true
}
trap cleanup EXIT

# ---- 1. setup ---------------------------------------------------------------------------------------------------------
phase setup
log "mode $mode, time limit $(mmss $max_seconds), package $pkg"
{
  echo "### emulator"
  for p in ro.product.model ro.build.version.release ro.build.version.sdk ro.product.cpu.abilist ro.build.fingerprint; do
    printf '%s = %s\n' "$p" "$(ash "getprop $p")"
  done
} > "$out/emulator.txt"
timeout 60 adb root > "$raw/root.txt" 2>&1
timeout 90 adb wait-for-device
for i in 1 2 3 4 5 6 7 8 9 10; do if [ "$(ash "id -u")" = 0 ]; then rooted=1; break; fi; nap 3; done
check "$([ "$rooted" = 1 ] && echo PASS || echo WARN)" "adb root: $([ "$rooted" = 1 ] && echo yes || echo 'no, the screens that are not exported cannot be opened')"
size="$(ash "wm size" | grep -o '[0-9]*x[0-9]*' | tail -n 1)"
[ -n "$size" ] && { width="${size%x*}"; height="${size#*x}"; }
ash "svc power stayon true" > /dev/null
key KEYCODE_WAKEUP; ash "wm dismiss-keyguard" > /dev/null
ash "settings put system accelerometer_rotation 0" > /dev/null
ash "logcat -G 16M" > /dev/null
timeout 30 adb logcat -c || true

{
  echo "### adb install -r -t $(basename "$apk")"
  timeout 600 adb install -r -t "$apk" 2>&1
  echo "exit code: $?"
} | tee "$out/install.txt"
if grep -q "NO_MATCHING_ABIS" "$out/install.txt"; then
  { echo "### no ARM translation: adb install --abi arm64-v8a"; timeout 600 adb install -r -t --abi arm64-v8a "$apk" 2>&1; echo "exit code: $?"; } | tee -a "$out/install.txt"
fi
if ash "pm path $pkg" | grep -q '^package:'; then installed=1; check PASS "the APK is installed"; else check FAIL "the APK could not be installed (install.txt)"; write_result; exit 1; fi
ash "dumpsys package $pkg" | head -n 400 > "$raw/package-info.txt"
for perm in POST_NOTIFICATIONS READ_MEDIA_AUDIO READ_MEDIA_VIDEO READ_MEDIA_IMAGES; do ash "pm grant $pkg android.permission.$perm" > /dev/null; done
ash "appops set $pkg MANAGE_EXTERNAL_STORAGE allow" > /dev/null

# the whole adb log, from now on
timeout 7000 adb logcat -b main,system,crash,events -v threadtime >> "$raw/logcat-all.txt" 2>> "$raw/logcat-err.txt" &
logcat_pid=$!
monitor_loop >> "$raw/bg.log" 2>&1 &
bg_pids="$bg_pids $!"
sampler_loop >> "$raw/bg.log" 2>&1 &
bg_pids="$bg_pids $!"
snapshot_loop >> "$raw/bg.log" 2>&1 &
bg_pids="$bg_pids $!"

# the test media and the local web server
if [ -d "$media" ] && [ -n "$(ls "$media" 2>/dev/null)" ]; then
  python3 -I "$here/stress_media.py" serve "$media" "$port" "$raw/server.log" >> "$raw/server-stdout.txt" 2>&1 &
  server_pid=$!
  nap 4
  if curl -fsS -o /dev/null --max-time 10 "http://127.0.0.1:$port/local.m3u"; then check PASS "the local media server is up"; else check WARN "the local media server did not answer"; fi
  ash "mkdir -p /sdcard/Music/stress /sdcard/Movies/stress" > /dev/null
  for f in "$media"/music-*.mp3; do [ -f "$f" ] && timeout 120 adb push "$f" /sdcard/Music/stress/ > /dev/null 2>&1; done
  for f in "$media"/video-*; do [ -f "$f" ] && timeout 180 adb push "$f" /sdcard/Movies/stress/ > /dev/null 2>&1; done
  cp "$media/SOURCES.txt" "$out/MEDIA-SOURCES.txt" 2> /dev/null
else
  check WARN "no test media was prepared: the media, streams and guide-local steps will be skipped"
fi
publish running
log "set up: $(ash "getprop ro.product.cpu.abilist")"

# ---- 2. onboarding ----------------------------------------------------------------------------------------------------
onboarding_dvr_checks() {
  local all="$raw/onboarding-dvr.txt" t
  ui texts "$raw/ui.xml" > "$all" 2> /dev/null
  swipe $((width / 2)) $((height * 8 / 10)) $((width / 2)) $((height * 3 / 10)) 400; nap 1
  ui_dump && ui texts "$raw/ui.xml" >> "$all"; shot onboarding-dvr-scrolled
  swipe $((width / 2)) $((height * 8 / 10)) $((width / 2)) $((height * 3 / 10)) 400; nap 1
  ui_dump && ui texts "$raw/ui.xml" >> "$all"
  for t in "Choose a recordings folder" "Sign in to Google Drive" "Sign in to OneDrive" "set it up later"; do
    if grep -qi "$t" "$all"; then check PASS "first-run screen shows: $t"; else check FAIL "first-run screen does not show: $t"; fi
  done
  swipe $((width / 2)) $((height * 3 / 10)) $((width / 2)) $((height * 8 / 10)) 400; nap 1
  swipe $((width / 2)) $((height * 3 / 10)) $((width / 2)) $((height * 8 / 10)) 400; nap 1
}

phase onboarding
launch_app > "$raw/first-launch.txt"
nap 6
for step in 1 2 3 4 5 6 7 8 9 10; do
  ui_dump || { nap 3; continue; }
  ui texts "$raw/ui.xml" > "$out/screens/onboarding-$step.txt" 2> /dev/null
  if ui find "$raw/ui.xml" --id navigation > /dev/null; then log "main screen after $step steps"; break; fi
  shot "onboarding-$step"
  if [ "$step" = 1 ]; then
    if grep -qi "E-VLC" "$out/screens/onboarding-1.txt"; then check PASS "the welcome screen names E-VLC"; else check FAIL "the welcome screen does not name E-VLC"; fi
  fi
  if ui find "$raw/ui.xml" --text "Record live TV" > /dev/null; then onboarding_dvr_checks; ui_dump; fi
  # Builds before the one that removed it asked "You are running a nightly version ... look for updates?" after the first run
  # (the question did nothing, and its window hid the main screen from every later step): it is answered with No
  if ui find "$raw/ui.xml" --text "periodically look for updates" > /dev/null; then
    check WARN "the leftover question about nightly updates was shown after the first run (answered No)"
    tap --text "No" --exact; nap 2; continue
  fi
  if ui find "$raw/ui.xml" --text "While using the app" > /dev/null; then tap --text "While using the app"; nap 2; continue; fi
  if ui find "$raw/ui.xml" --text "Allow" --exact > /dev/null; then tap --text "Allow" --exact; nap 2; continue; fi
  tap --id next_button || tap --text "Next" --exact || tap --text "Done" --exact || nap 2
  nap 3
done
if ! see --id navigation; then
  check WARN "the first-run screens did not lead to the main screen: trying Skip"
  tap --id skip_button; wait_for 40 --id navigation || { ash "am start -n $pkg/org.videolan.vlc.StartActivity" > /dev/null; wait_for 60 --id navigation; }
fi
if see --id navigation; then check PASS "the main screen is reached after the first run"; else check FAIL "the main screen was never reached (see screens/onboarding-*.txt)"; fi
alive || check FAIL "the app died during the first run"
dismiss_dialogs
write_result

# ---- 3. tour of the main screen ---------------------------------------------------------------------------------------
phase tour
for tab in Video Audio Browse Playlists More; do
  if tap_nav "$tab"; then
    nap 4
    ui_dump && ui texts "$raw/ui.xml" > "$out/screens/tab-$tab.txt"
    case "$tab" in Video|More) shot "tab-$tab";; esac
    alive && check PASS "tab $tab opens" || check FAIL "the app died on the tab $tab"
  else
    check WARN "tab $tab was not found on the screen"
  fi
done
tap_nav More; nap 3
if ui_dump; then
  ui texts "$raw/ui.xml" > "$out/screens/more-before-setup.txt"
  if grep -qi "DVR browser" "$out/screens/more-before-setup.txt"; then check FAIL "the DVR browser tile shows before recording is set up"; else check PASS "no DVR browser tile before recording is set up"; fi
  if grep -qi "Streams" "$out/screens/more-before-setup.txt"; then check PASS "the More tab lists Streams"; else check WARN "the More tab does not list Streams"; fi
fi
dismiss_dialogs
write_result

# ---- 4. cold starts ---------------------------------------------------------------------------------------------------
phase churn
: > "$out/startup-times.txt"; good=0
for i in $(seq 1 "$churn"); do
  out_of_time && break
  ash "am force-stop $pkg" > /dev/null; nap 1
  if [ $((i % 5)) = 0 ]; then
    # killed in the middle of its start: the library and the database must survive that
    ash "am start -n $pkg/org.videolan.vlc.StartActivity" > /dev/null; nap 0.6; ash "am force-stop $pkg" > /dev/null; nap 1
  fi
  t="$(launch_app | grep -m 1 "TotalTime" | tr -dc '0-9')"
  nap 4
  if alive; then good=$((good + 1)); echo "$i ok ${t:-?} ms" >> "$out/startup-times.txt"; else echo "$i NOT RUNNING ${t:-?}" >> "$out/startup-times.txt"; fi
done
startups_ok="$good of $churn"
if [ "$good" = "$churn" ]; then check PASS "$churn cold starts, all of them ran"; else check FAIL "only $good of $churn cold starts ran (startup-times.txt)"; fi
wait_for 40 --id navigation || launch_app > /dev/null
dismiss_dialogs
write_result

# ---- 5. lifecycle -----------------------------------------------------------------------------------------------------
phase lifecycle
for i in $(seq 1 "$rotations"); do ash "settings put system user_rotation $((i % 4))" > /dev/null; nap 1.5; done
ash "settings put system user_rotation 0" > /dev/null; nap 2
if alive; then check PASS "$rotations rotations survived"; else check FAIL "the app died during the rotations"; fi
for i in 1 2 3; do ash "cmd uimode night yes" > /dev/null; nap 3; ash "cmd uimode night no" > /dev/null; nap 3; done
for scale in 1.3 0.85 1.0; do ash "settings put system font_scale $scale" > /dev/null; nap 3; done
for dens in 320 560; do ash "wm density $dens" > /dev/null; nap 3; done
ash "wm density reset" > /dev/null; nap 3
if alive; then check PASS "dark and light mode, font size and display size changes survived"; else check FAIL "the app died during the configuration changes"; fi
for i in $(seq 1 "$lifecycle_loops"); do key KEYCODE_HOME; nap 2; ash "am start -n $pkg/org.videolan.vlc.StartActivity" > /dev/null; nap 3; done
if alive; then check PASS "$lifecycle_loops times Home and back"; else check FAIL "the app died after Home and back"; fi
for level in RUNNING_LOW RUNNING_CRITICAL; do ash "am send-trim-memory --user 0 $pkg $level" > /dev/null; nap 2; done
key KEYCODE_HOME; nap 3
for level in BACKGROUND MODERATE COMPLETE; do ash "am send-trim-memory --user 0 $pkg $level" > /dev/null; nap 1; done
ash "am kill $pkg" > /dev/null; nap 3
ash "am start -n $pkg/org.videolan.vlc.StartActivity" > /dev/null
if wait_for 60 --id navigation; then check PASS "restored after being killed in the background"; else check WARN "after a kill in the background the main screen did not come back (top: $(top_activity))"; fi
key KEYCODE_SLEEP; nap 4; key KEYCODE_WAKEUP; ash "wm dismiss-keyguard" > /dev/null; nap 3
if alive; then check PASS "screen off and on survived"; else check FAIL "the app died when the screen went off"; fi
dismiss_dialogs
write_result

# ---- 6. screens -------------------------------------------------------------------------------------------------------
phase screens
open_screen() {  # open_screen NAME FRAGMENT
  ash "am start -n $pkg/org.videolan.vlc.gui.SecondaryActivity --es fragment $2" > "$raw/am-start.txt"
  nap 4
  ui_dump && ui texts "$raw/ui.xml" > "$out/screens/$1.txt"
  if alive; then return 0; fi
  check FAIL "the app died when the screen $1 was opened"; return 1
}
if [ "$rooted" = 1 ]; then
  if open_screen about about; then
    shot screen-about
    if grep -qi "unofficial" "$out/screens/about.txt" && grep -qi "VideoLAN" "$out/screens/about.txt"; then check PASS "the About screen says E-VLC is unofficial and names VideoLAN"; else check FAIL "the About screen lacks the unofficial / VideoLAN text"; fi
  fi
  key KEYCODE_BACK; nap 1
  if open_screen streams streams; then
    shot screen-streams
    if grep -qi "Add a TV guide" "$out/screens/streams.txt"; then check PASS "the Streams screen offers Add a TV guide"; else check WARN "the Streams screen shows no Add a TV guide (screens/streams.txt)"; fi
  fi
  key KEYCODE_BACK; nap 1
  open_screen history history && check PASS "the History screen opens"
  key KEYCODE_BACK; nap 1
  if open_screen dvr-browser-before dvr_browser; then
    shot screen-dvr-before
    if grep -qi "Recording stays off" "$out/screens/dvr-browser-before.txt"; then check PASS "the DVR browser refuses to list recordings before the setup"; else check FAIL "the DVR browser does not say that recording is not set up (screens/dvr-browser-before.txt)"; fi
  fi
  key KEYCODE_BACK; nap 1
  ash "am start -n $pkg/org.videolan.vlc.gui.preferences.PreferencesActivity --ez extra_open_recording true" > /dev/null; nap 4
  ui_dump && ui texts "$raw/ui.xml" > "$out/screens/settings-recording.txt"; shot screen-settings-recording
  alive && check PASS "the Recording settings open" || check FAIL "the app died on the Recording settings"
  key KEYCODE_BACK; nap 1; key KEYCODE_BACK; nap 1
  ash "am start -n $pkg/org.videolan.vlc.gui.FeedbackActivity" > "$raw/am-start.txt"; nap 4
  ui_dump && ui texts "$raw/ui.xml" > "$out/screens/feedback.txt"; shot screen-feedback
  alive && check PASS "the feedback screen opens" || check FAIL "the app died on the feedback screen"
  key KEYCODE_BACK; nap 1
else
  check WARN "no root: the screens that are not exported were skipped"
fi
dismiss_dialogs
write_result

# ---- 7. audio ---------------------------------------------------------------------------------------------------------
phase audio
play_audio() { ash "am start -a android.intent.action.VIEW -d 'file:///sdcard/Music/stress/$1' -t audio/mpeg -n $pkg/org.videolan.vlc.StartActivity" > "$raw/am-start.txt"; }
for f in $audio_files; do
  out_of_time && { check WARN "audio: time limit reached"; break; }
  if [ ! -f "$media/$f" ]; then check WARN "audio $f was not prepared"; continue; fi
  play_audio "$f"
  if wait_playing 60; then check PASS "audio $f plays"; else check WARN "audio $f did not reach PLAYING within 60 s (state $(playback_state))"; fi
  nap 4
  key KEYCODE_MEDIA_PAUSE; nap 2; s="$(playback_state)"; if [ "$s" = PAUSED ]; then check PASS "audio $f pauses"; else check WARN "audio $f: after the pause key the state is $s"; fi
  key KEYCODE_MEDIA_PLAY; nap 3
  key KEYCODE_MEDIA_FAST_FORWARD; nap 1; key KEYCODE_MEDIA_REWIND; nap 1; key KEYCODE_MEDIA_NEXT; nap 2; key KEYCODE_MEDIA_PREVIOUS; nap 2
  key KEYCODE_MEDIA_STOP; nap 2
  if alive; then check PASS "audio $f: the app survived the transport keys"; else check FAIL "the app died while audio $f played"; fi
done
first_audio="$(echo "$audio_files" | awk '{print $1}')"
if [ -f "$media/$first_audio" ]; then
  play_audio "$first_audio"
  if wait_playing 60; then
    key KEYCODE_SLEEP; nap "$soak_seconds"; s="$(playback_state)"
    key KEYCODE_WAKEUP; ash "wm dismiss-keyguard" > /dev/null; nap 2
    if [ "$s" = PLAYING ]; then check PASS "audio kept playing for $soak_seconds s with the screen off"; else check WARN "audio with the screen off: the state after $soak_seconds s was $s"; fi
  else
    check WARN "the screen-off audio test could not start playing"
  fi
  stop_playback
fi
dismiss_dialogs
write_result

# ---- 8. video ---------------------------------------------------------------------------------------------------------
phase video
mime_of() { case "$1" in *.mp4) echo video/mp4;; *.webm) echo video/webm;; *.mkv) echo video/x-matroska;; *) echo video/*;; esac; }
for f in $video_files; do
  out_of_time && { check WARN "video: time limit reached"; break; }
  if [ ! -f "$media/$f" ]; then check WARN "video $f was not prepared"; continue; fi
  ash "am start -a android.intent.action.VIEW -d 'file:///sdcard/Movies/stress/$f' -t $(mime_of "$f") -n $pkg/org.videolan.vlc.StartActivity" > "$raw/am-start.txt"
  if wait_playing 90; then check PASS "video $f plays"; else check WARN "video $f did not reach PLAYING within 90 s (state $(playback_state), top $(top_activity))"; fi
  nap 4
  case "$(top_activity)" in *VideoPlayerActivity*) ;; *) check WARN "video $f: the video player is not the top screen";; esac
  key KEYCODE_DPAD_RIGHT KEYCODE_DPAD_RIGHT KEYCODE_DPAD_LEFT; nap 2
  key KEYCODE_SPACE; nap 2; key KEYCODE_SPACE; nap 2
  ash "settings put system user_rotation 1" > /dev/null; nap 4; ash "settings put system user_rotation 0" > /dev/null; nap 4
  key KEYCODE_HOME; nap 4; ash "am start -n $pkg/org.videolan.vlc.StartActivity" > /dev/null; nap 4
  stop_playback
  if alive; then check PASS "video $f: seek, pause, rotation, Home and back survived"; else check FAIL "the app died while video $f played"; fi
done
dismiss_dialogs
write_result

# ---- 9. streams from the local server ---------------------------------------------------------------------------------
phase streams
play_url() {  # play_url LABEL URL SECONDS_TO_WAIT  -> 0 when it reached PLAYING
  # A link that says it is a video goes straight to the video player. Without a type the player is started by the playback
  # service after the start screen has closed itself, and Android 15 stops that start as one from the background ("[ASM]
  # Abort Launching ... is in background" in the log of the first run): that is how E-VLC and VLC are made, and not what
  # this test is about, so the links of video streams get their type here.
  local type=""
  case "$2" in
    *.ts*) type="-t video/mp2t" ;;
    *.mp4*) type="-t video/mp4" ;;
  esac
  ash "am start -a android.intent.action.VIEW -d '$2' $type -n $pkg/org.videolan.vlc.StartActivity" > "$raw/am-start.txt"
  wait_playing "$3"
}
if [ -n "$server_pid" ]; then
  base="http://$host:$port"
  for spec in "live MPEG-TS|$base/ts/live.ts" "live HLS|$base/live/live.m3u8" "progressive HTTP video with range requests|$base/video-bbb-360.mp4" "progressive HTTP audio|$base/music-gen-tags.mp3"; do
    out_of_time && break
    label="${spec%%|*}"; url="${spec#*|}"
    if play_url "$label" "$url" 60; then check PASS "stream: $label plays"; else check WARN "stream: $label did not reach PLAYING within 60 s (state $(playback_state))"; fi
    nap 5; stop_playback
    alive || check FAIL "the app died while the stream $label played"
  done
  # Kodi style headers: the server notes what it was sent
  hdr="$base/hdr/live.ts|User-Agent=EVLC-Header-Test&Referer=http%3A//example.test/"
  play_url headers "$hdr" 60 > /dev/null; nap 6; stop_playback
  seen="$(grep -c "GET /hdr/live.ts" "$raw/server.log" 2> /dev/null)"
  if [ "${seen:-0}" = 0 ]; then header_result="no request reached the server"; check WARN "Kodi headers: the stream was never requested"
  elif grep "GET /hdr/live.ts" "$raw/server.log" | grep -q "ua=EVLC-Header-Test | referer=http://example.test/"; then header_result="yes"; check PASS "Kodi headers: the server received the User-Agent and the Referer from the |...&... part"
  else header_result="NO: $(grep "GET /hdr/live.ts" "$raw/server.log" | head -n 1 | cut -d'|' -f4-5)"; check FAIL "Kodi headers: the stream was requested without them ($header_result)"; fi
  # streams that stall or fail: the app must survive them
  for spec in "stalls after 5 s|$base/stall.ts|30" "closed without an answer|$base/dead|15" "404|$base/status/404|10" "503|$base/status/503|10" "connection refused|http://$host:9/none.mp4|15"; do
    out_of_time && break
    label="${spec%%|*}"; rest="${spec#*|}"; url="${rest%%|*}"; secs="${rest##*|}"
    play_url "$label" "$url" "$secs" > /dev/null; nap 3
    dismiss_dialogs
    stop_playback
    if alive; then check PASS "stream that $label: the app survived"; else check FAIL "the app died on the stream that $label"; fi
  done
else
  check WARN "no local server: the stream tests were skipped"
fi
write_result

# ---- 10. the guide of the user's playlist -----------------------------------------------------------------------------
phase guide-kodi
open_streams() {
  tap_nav More; nap 3
  if tap --text "Streams" --exact; then nap 3; return 0; fi
  [ "$rooted" = 1 ] && { ash "am start -n $pkg/org.videolan.vlc.gui.SecondaryActivity --es fragment streams" > /dev/null; nap 4; return 0; }
  return 1
}
add_guide() {  # add_guide NAME M3U [XMLTV]: through the real dialog; 0 when the guide shows in the list
  local name="$1" m3u="$2" xml="${3:-}"
  tap --id guides_add_first || tap --id guides_add || tap --text "Add a TV guide" || return 1
  wait_for 15 --id guide_name || return 2
  tap --id guide_name; nap 1; type_text "$name"
  tap --id guide_m3u; nap 1; type_text "$m3u"
  if [ -n "$xml" ]; then tap --id guide_xmltv; nap 1; type_text "$xml"; fi
  hide_keyboard; nap 1
  shot "guide-dialog-$(echo "$name" | tr -c 'A-Za-z0-9\n' _)"
  tap --text "Save" --exact || return 3
  wait_for 20 --text "$name" --exact || return 4
}
wait_rows() {  # wait_rows SECONDS: 0 when a channel row shows; prints the seconds it took
  local started end
  started=$(date +%s); end=$(( started + $1 ))
  [ "${STRESS_FAST:-0}" = 1 ] && end=$(( started + 2 ))
  while [ "$(date +%s)" -lt "$end" ]; do
    if see --id guide_channel_name; then echo $(( $(date +%s) - started )); return 0; fi
    nap 3
  done
  return 1
}
scroll_list() {  # scroll_list ROUNDS: down and up again, fast
  local i x=$((width / 2)) y1=$((height * 3 / 4)) y2=$((height / 4)) down="" up=""
  for i in $(seq 1 "$1"); do down="$down input swipe $x $y1 $x $y2 180;"; up="$up input swipe $x $y2 $x $y1 180;"; done
  ADB_T=240 ash "$down" > /dev/null; nap 1; ADB_T=240 ash "$up" > /dev/null; nap 1
}
play_rows() {  # play_rows HOW_MANY LABEL: opens the first rows one after the other
  local i xy s top okc=0
  for i in $(seq 1 "$1"); do
    out_of_time && break
    ui_dump || continue
    xy="$(ui find "$raw/ui.xml" --id guide_channel_name --nth "$i")" || break
    # shellcheck disable=SC2086
    tap_xy $xy
    if wait_playing 25; then s=PLAYING; okc=$((okc + 1)); else s="$(playback_state)"; fi
    top="$(top_activity | sed 's/.*\.//')"
    echo "$2 row $i: $s (screen $top)" >> "$out/guide-play.txt"
    key KEYCODE_BACK; nap 2
    case "$(top_activity)" in *VideoPlayerActivity*|*AudioPlayer*) key KEYCODE_BACK; nap 2;; esac
    dismiss_dialogs
    if ! alive; then check FAIL "the app died on the $2 row $i"; return 1; fi
  done
  check PASS "$2: opened up to $1 rows, $okc of them reached PLAYING, the app survived"
}
if open_streams; then
  if add_guide "Kodi test" "$guide_url" "$guide_xmltv"; then
    check PASS "the guide Kodi test was added through the dialog"
    shot guide-added
    if tap --text "Kodi test" --exact; then
      wait_for 20 --id guide_channels || check WARN "the channels screen did not show"
      if secs="$(wait_rows 150)"; then
        guide_rows_seconds="$secs"; check PASS "the channel list of the playlist showed after $secs s"
      else
        check FAIL "no channel row showed within 150 s (screens/guide-kodi-status.txt)"
        ui_dump && ui texts "$raw/ui.xml" > "$out/screens/guide-kodi-status.txt"
      fi
      shot guide-kodi-list
      if [ "$rooted" = 1 ]; then
        ash "ls -l /data/data/$pkg/cache/guides/" > "$out/guide-cache.txt"
        m3u_file="$(ash "ls /data/data/$pkg/cache/guides/" | grep '\.m3u$' | head -n 1)"
        xml_file="$(ash "ls /data/data/$pkg/cache/guides/" | grep '\.xml$' | head -n 1)"
        [ -n "$m3u_file" ] && guide_m3u_entries="$(ash "grep -c '^#EXTINF' /data/data/$pkg/cache/guides/$m3u_file" | tr -d '[:space:]')"
        [ -n "$xml_file" ] && guide_programmes="$(ash "grep -o '<programme ' /data/data/$pkg/cache/guides/$xml_file | wc -l" | tr -d '[:space:]')"
        log "guide cache: ${guide_m3u_entries} playlist entries, ${guide_programmes} programmes"
        if [ "${guide_m3u_entries:-0}" -gt 0 ] 2> /dev/null; then check PASS "the playlist was downloaded and cached: $guide_m3u_entries entries"; else check FAIL "the playlist is not in the cache of the app (guide-cache.txt)"; fi
        if [ "${guide_programmes:-0}" -gt 0 ] 2> /dev/null; then check PASS "the programme listing was downloaded: $guide_programmes programmes"; else check WARN "the programme listing has no programmes in the cache"; fi
      fi
      scroll_list "$scroll_rounds"
      if alive; then check PASS "the channel list survived $scroll_rounds fast scrolls down and up"; else check FAIL "the app died while the channel list was scrolled"; fi
      # search and group filter
      if tap --id guide_search; then
        nap 1; type_text news; nap 3; hide_keyboard
        ui_dump && ui texts "$raw/ui.xml" > "$out/screens/guide-kodi-search.txt"
        see --id guide_channel_name && check PASS "searching the channels finds rows" || check WARN "the search for news found no rows"
        tap --id guide_search; key KEYCODE_MOVE_END; key 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67; nap 2; hide_keyboard
      fi
      if tap --id guide_group; then
        nap 2
        if tap --text "Live Events" --exact; then nap 3; see --id guide_channel_name && check PASS "the group Live Events filters the list" || check WARN "the group Live Events shows no rows"; fi
        tap --id guide_group; nap 2; tap --text "All channels" --exact || key KEYCODE_BACK; nap 2
      fi
      ui_dump && { tap --id guide_search; key 67 67 67 67 67 67 67 67 67 67; hide_keyboard; }
      : > "$out/guide-play.txt"
      play_rows "$guide_plays" kodi
      alive && check PASS "after playing channels of the playlist the app is running" || check FAIL "the app died while channels of the playlist played"
      echo "$(ash "dumpsys meminfo $(pid_of)" | ui meminfo)" > "$out/memory-after-guide.txt"
      key KEYCODE_BACK; nap 2
    else
      check FAIL "the guide card Kodi test could not be opened"
    fi
  else
    check FAIL "the guide could not be added through the dialog (step code $?; screens/guide-dialog.txt)"
    ui_dump && ui texts "$raw/ui.xml" > "$out/screens/guide-dialog.txt"; shot guide-dialog-failed
  fi
else
  check WARN "the Streams screen could not be opened: the guide tests were skipped"
fi
dismiss_dialogs
write_result

# ---- 11. a local guide with programmes --------------------------------------------------------------------------------
phase guide-local
if [ -n "$server_pid" ] && [ -f "$media/local.m3u" ]; then
  key KEYCODE_HOME; nap 1; ash "am start -n $pkg/org.videolan.vlc.StartActivity" > /dev/null; nap 4
  if open_streams && add_guide "Local test" "http://$host:$port/local.m3u" "http://$host:$port/local.xml"; then
    check PASS "the local guide was added"
    if tap --text "Local test" --exact && wait_rows 60 > /dev/null; then
      ui_dump && ui texts "$raw/ui.xml" > "$out/screens/guide-local.txt"; shot guide-local-list
      if grep -q "Now:" "$out/screens/guide-local.txt"; then check PASS "the local guide shows what is on now (programme listing matched by id)"; else check WARN "the local guide shows no Now line (screens/guide-local.txt)"; fi
      : > "$raw/guide-local-play.txt"
      play_rows 5 local
      seen="$(grep -c "GET /hdr/live.ts" "$raw/server.log" 2> /dev/null)"
      if grep "GET /hdr/live.ts" "$raw/server.log" | grep -q "ua=EVLC-Guide-Test | referer=http://example.test/"; then check PASS "a channel with |User-Agent=...&Referer=... in the playlist sent both headers"; else check WARN "no request with the headers of the playlist channel was seen (requests to /hdr/: ${seen:-0})"; fi
      # recording is not allowed before the setup
      ui_dump
      if xy="$(ui find "$raw/ui.xml" --id guide_channel_name --nth 1 --box)"; then
        set -- $xy
        swipe "$1" "$2" "$1" "$2" 1000
        if wait_for 8 --text "Set up recording first"; then check PASS "a long press on a channel asks for the recording setup first"; shot guide-record-blocked; tap --text "Cancel" --exact || key KEYCODE_BACK
        else check FAIL "a long press on a channel did not show the recording setup message"; key KEYCODE_BACK; fi
      fi
    else
      check WARN "the local guide did not show channels"
    fi
  else
    check WARN "the local guide could not be added"
  fi
else
  check WARN "no local server or no local.m3u: the local guide test was skipped"
fi
dismiss_dialogs
write_result

# ---- 12. DVR ----------------------------------------------------------------------------------------------------------
phase dvr
pick_folder() {  # drives the system folder picker: 0 when the picker opened and the app is back on top after it
  local step fg seen=0
  for step in 1 2 3 4 5 6 7 8 9 10 11 12 13 14; do
    ui_dump || { nap 2; continue; }
    fg="$(ui foreground "$raw/ui.xml")"
    ui texts "$raw/ui.xml" > "$raw/picker-$step.txt"
    case "$fg" in
      *documentsui*) seen=1 ;;
      # the app on top: either the picker is done, or it has not opened yet (then it is waited for, and nothing is tapped
      # on the screen of the app)
      *) if [ "$seen" = 1 ]; then return 0; fi; nap 2; continue ;;
    esac
    if ui find "$raw/ui.xml" --text "Allow" --exact > /dev/null; then tap --text "Allow" --exact; nap 3; continue; fi
    if ui find "$raw/ui.xml" --text "Use this folder" --enabled > /dev/null; then tap --text "Use this folder" --enabled; nap 3; continue; fi
    if ui find "$raw/ui.xml" --text "Documents" > /dev/null; then tap --text "Documents"; nap 3; continue; fi
    if ui find "$raw/ui.xml" --text "Show roots" > /dev/null; then tap --text "Show roots"; nap 2; continue; fi
    nap 2
  done
  return 1
}
folder_ok=0
if [ "$rooted" = 1 ]; then
  ash "mkdir -p /sdcard/Documents" > /dev/null
  ash "am start -n $pkg/org.videolan.vlc.gui.preferences.PreferencesActivity --ez extra_open_recording true" > /dev/null; nap 4
  # --exact: the summary of the first row (Off. Choose a recordings folder, or sign in ...) contains the words too, and a
  # tap on it does nothing (the first run of this test tapped there and never saw the picker)
  if tap --text "Recordings folder" --exact; then
    nap 4
    if pick_folder; then
      folder_ok=1; check PASS "a recordings folder was chosen in the system picker"
      nap 2
      if ui_dump; then
        ui texts "$raw/ui.xml" > "$out/screens/settings-recording-after-folder.txt"
        if ui find "$raw/ui.xml" --text "Not set" > /dev/null; then
          check WARN "after the folder was picked the Recording settings still say Not set (screens/settings-recording-after-folder.txt)"
        else
          check PASS "the Recording settings show the folder that was picked"
        fi
      fi
      shot dvr-folder-chosen
    else
      check WARN "the folder picker could not be driven to the end (picker-*.txt in the log folder, last: $(head -n 6 "$raw/picker-14.txt" 2> /dev/null | tr '\n' '|'))"
      key KEYCODE_BACK; nap 1; key KEYCODE_BACK; nap 1
    fi
  else
    check WARN "the Recording settings do not show Recordings folder"
  fi
else
  check WARN "no root: the DVR steps were skipped"
fi
if [ "$folder_ok" = 1 ]; then
  ash "am start -n $pkg/org.videolan.vlc.StartActivity" > /dev/null; nap 4
  tap_nav More; nap 3
  if tap --text "DVR browser"; then
    check PASS "the DVR browser tile shows once a folder is set up"
    nap 4
    ui_dump && ui texts "$raw/ui.xml" > "$out/screens/dvr-browser-empty.txt"; shot dvr-browser-empty
    if grep -qi "free of" "$out/screens/dvr-browser-empty.txt"; then check PASS "the DVR browser shows the free space"; else check WARN "the DVR browser does not show the free space (screens/dvr-browser-empty.txt)"; fi
    # a recording that is already in the folder, listed and deleted from the browser
    if [ -f "$media/rec-sample.ts" ]; then
      timeout 60 adb push "$media/rec-sample.ts" /sdcard/Documents/stress-sample.ts > /dev/null 2>&1
      key KEYCODE_BACK; nap 2; tap_nav More; nap 2; tap --text "DVR browser"; nap 4
      if see --id dvr_item_title; then
        check PASS "a recording in the folder is listed in the DVR browser"; shot dvr-browser-listed
        if tap --id dvr_item_delete; then
          nap 2
          if tap --text "Delete" --exact; then
            nap 4
            if ash "ls /sdcard/Documents/stress-sample.ts" | grep -q "No such file"; then check PASS "deleting from the DVR browser removed the file"; else check FAIL "the recording is still in the folder after it was deleted in the browser"; fi
          else check WARN "the delete confirmation had no Delete button"; fi
        else check WARN "the recording has no delete button on the screen"; fi
      else
        check WARN "the recording in the folder is not listed in the DVR browser (the list may need a refresh)"
      fi
    fi
    key KEYCODE_BACK; nap 1
  else
    check FAIL "the folder is set up but the More tab shows no DVR browser tile"
  fi
  # a real recording of a local live channel
  if [ -n "$server_pid" ]; then
    if open_streams && tap --text "Local test" --exact && wait_rows 40 > /dev/null; then
      ui_dump
      if xy="$(ui find "$raw/ui.xml" --id guide_channel_name --nth 1 --box)"; then
        set -- $xy
        swipe "$1" "$2" "$1" "$2" 1000; nap 2
        if tap --text "Record now"; then
          nap 25
          if ash "dumpsys activity services $pkg" | grep -q "RecordingService"; then check PASS "the recording service is running"; else check WARN "the recording service was not seen running"; fi
          swipe "$1" "$2" "$1" "$2" 1000; nap 2
          tap --text "Stop recording" || key KEYCODE_BACK
          nap 20
          ash "ls -l /sdcard/Documents/" > "$out/dvr-folder-after-recording.txt"
          if grep -qE "\.(ts|mp4|mkv)" "$out/dvr-folder-after-recording.txt"; then check PASS "a recording file arrived in the folder"; else check WARN "no recording file arrived in the folder (dvr-folder-after-recording.txt)"; fi
        else
          check WARN "the record dialog had no Record now row"; key KEYCODE_BACK
        fi
      fi
    else
      check WARN "the local guide could not be opened for the recording test"
    fi
  fi
fi
dismiss_dialogs
write_result

# ---- 13. the visualizer and the Milkdrop presets ----------------------------------------------------------------------
# Music plays, the visualizer is opened, the built-in effects are gone through, then (when the APK has the engine) the
# presets of milk/ are imported through the system folder picker, shown, changed, paused, rotated and deleted. What is
# checked: the screens say what they should, the picture is not empty and moves, the engine started, the broken preset was
# refused and remembered, and the app did not crash. A native crash of the engine is what this step is for.
phase visualizer
vis_class="org.videolan.vlc.gui.visualizer.VisualizerActivity"
vis_presets="/data/data/$pkg/files/projectm/presets"
vis_sizes=""
vis_prefs() { ash "cat /data/data/$pkg/shared_prefs/*.xml 2> /dev/null"; }   # the preferences of the app (needs root)
vis_open() { ash "am start -n $pkg/$vis_class" > "$raw/am-start.txt"; nap 4; }
vis_on_top() { case "$(top_activity)" in *VisualizerActivity*) return 0;; *) return 1;; esac; }
vis_title() {  # the title in the bar at the top (Spectrum, Scope ... or "Milkdrop: name") on a fresh dump of the screen
  ui_dump || return 1
  ui texts "$raw/ui.xml" | grep -m 1 -E '^(Spectrum|Spectrometer|Scope|VU meter|Milkdrop: )'
}
vis_draws() {  # vis_draws NAME: two screenshots 2 s apart; 0 when the picture is not empty and it moves
  local a="$raw/$1-a.png" b="$raw/$1-b.png" sa sb
  timeout 40 adb exec-out screencap -p > "$a" 2> /dev/null; nap 2
  timeout 40 adb exec-out screencap -p > "$b" 2> /dev/null
  sa="$(stat -c %s "$a" 2> /dev/null || echo 0)"; sb="$(stat -c %s "$b" 2> /dev/null || echo 0)"
  vis_sizes="$sa and $sb bytes"
  [ "$sa" -gt 60000 ] && [ "$sb" -gt 60000 ] && ! cmp -s "$a" "$b"
}
vis_crashes() {  # how many crashes of the app the log holds so far, Java and native
  local j n
  j="$(count_log "Process: $pkg")"
  n="$(grep -a "Fatal signal" "$raw/logcat-all.txt" 2> /dev/null | grep -a -c -F "${pkg: -15}")"
  echo $(( j + ${n:-0} ))
}
vis_settings() {  # opens the list of settings (the gear in the bar); 0 when the list is on the screen
  tap --text "Visualizer settings" --exact || return 1
  nap 2
  ui_dump && ui find "$raw/ui.xml" --text "Automatic gain" > /dev/null
}
vis_option() {  # vis_option TEXT: taps the line of the list that has the text (the list is scrolled when it is not in view)
  local n
  for n in 1 2 3; do
    tap --text "$1" && return 0
    swipe $((width / 2)) $((height * 6 / 10)) $((width / 2)) $((height * 4 / 10)) 300; nap 1
  done
  return 1
}
vis_seed() {  # puts the good presets into the private folder of the app by hand (root), when the import could not be driven
  local uid
  uid="$(ash "stat -c %u /data/data/$pkg" | tr -d '[:space:]')"
  ash "mkdir -p $vis_presets /data/data/$pkg/files/projectm/textures" > /dev/null
  ash "cp /sdcard/Documents/EVLC-milk/a-broken.milk /sdcard/Documents/EVLC-milk/b-spiral.milk /sdcard/Documents/EVLC-milk/c-waves.milk /sdcard/Documents/EVLC-milk/d-pixels.milk $vis_presets/" > /dev/null
  ash "chown -R $uid:$uid /data/data/$pkg/files/projectm; restorecon -R /data/data/$pkg/files/projectm" > /dev/null
}

vis_ok=1
if out_of_time; then
  check WARN "visualizer: the time limit was reached, the step was skipped"; vis_ok=0
elif [ "$rooted" != 1 ]; then
  check WARN "visualizer: no root, so the screen cannot be opened directly and the step was skipped"; vis_ok=0
fi
if [ "$vis_ok" = 1 ]; then
  vis_crashes0="$(vis_crashes)"
  engine_in_apk="$(python3 -I -c 'import sys, zipfile; print(int("lib/arm64-v8a/libevlc_projectm.so" in zipfile.ZipFile(sys.argv[1]).namelist()))' "$apk" 2> /dev/null)"
  ash "pm grant $pkg android.permission.RECORD_AUDIO" > /dev/null
  ash "mkdir -p /sdcard/Documents/EVLC-milk" > /dev/null
  for f in "$media"/milk/*; do [ -f "$f" ] && timeout 60 adb push "$f" /sdcard/Documents/EVLC-milk/ > /dev/null 2>&1; done
  # music that lasts the whole step: the visualizer draws the sound of the player (and needs its audio session)
  vis_music="music-gen-long.mp3"; [ -f "$media/$vis_music" ] || vis_music="$first_audio"
  if [ -f "$media/$vis_music" ]; then
    play_audio "$vis_music"
    wait_playing 60 > /dev/null || check WARN "visualizer: the music did not start, so the visualizer has no audio session to draw"
  fi
  vis_open
  if vis_on_top; then check PASS "the visualizer opens"; else check FAIL "the visualizer did not open (top screen: $(top_activity))"; fi
  if ui_dump; then ui texts "$raw/ui.xml" > "$out/screens/visualizer-start.txt"; fi
  shot visualizer-start
  vis_msg="$(grep -i -m 1 -E "does not let apps read|Play a song first|permission" "$out/screens/visualizer-start.txt" 2> /dev/null | cut -c1-160)"
  if [ -n "$vis_msg" ]; then check WARN "visualizer: the screen shows a message instead of the sound: $vis_msg"; else check PASS "the visualizer has the sound of the music (no message on the screen)"; fi
  vis_titles="$(vis_title)"
  for i in 1 2 3; do
    tap_xy $((width / 2)) $((height / 2)); nap 2
    vis_titles="$vis_titles, $(vis_title)"
  done
  if alive; then check PASS "the visualizer went through the built-in effects: $vis_titles"; else check FAIL "the app died on the built-in effects of the visualizer"; fi

  if [ "${engine_in_apk:-0}" = 1 ]; then
    vis_milk=0
    # import the folder through the system picker
    if vis_settings; then
      ui texts "$raw/ui.xml" > "$out/screens/visualizer-settings.txt"; shot visualizer-settings
      if grep -q "Import Milkdrop presets (a folder)" "$out/screens/visualizer-settings.txt"; then check PASS "the settings of the visualizer offer the import of Milkdrop presets"; else check FAIL "the settings of the visualizer do not offer the import (screens/visualizer-settings.txt)"; fi
      if vis_option "Import Milkdrop presets (a folder)"; then
        nap 3
        if pick_folder; then
          if wait_for 90 --text "Imported"; then
            ui texts "$raw/ui.xml" > "$out/screens/visualizer-import.txt"; shot visualizer-import
            vis_report="$(grep -m 1 "Imported" "$out/screens/visualizer-import.txt" | cut -c1-200)"
            if echo "$vis_report" | grep -q "Imported 4 presets (0 were already there, 3 files were skipped) and 1 pictures"; then
              check PASS "the import took the 4 presets and the picture and skipped the 3 files that are not presets ($vis_report)"
            else
              check WARN "the import said: $vis_report (expected 4 presets, 3 skipped files, 1 picture)"
            fi
            if tap --text "Show them" --exact; then vis_milk=1; nap 5; else check WARN "the report of the import had no Show them button"; fi
          else
            ui_dump && ui texts "$raw/ui.xml" > "$out/screens/visualizer-import.txt"
            check WARN "after the folder was picked the import did not report what it did (screens/visualizer-import.txt)"
          fi
        else
          check WARN "the folder picker of the import could not be driven to the end (picker-*.txt in the log folder)"
        fi
      else
        check WARN "the line that imports a folder was not found in the settings list"
      fi
    else
      check WARN "the settings list of the visualizer did not open"
      key KEYCODE_BACK; nap 1
    fi
    # the import did not work: the presets are put in place by hand, so that the engine is tested anyway
    if [ "$vis_milk" = 0 ]; then
      if [ "$(ash "ls $vis_presets 2> /dev/null | wc -l" | tr -d '[:space:]')" = 0 ]; then
        vis_seed
        check WARN "visualizer: the presets were put into the private folder by hand, the import through the picker did not work"
      fi
      for i in 1 2 3; do vis_on_top || break; key KEYCODE_BACK; nap 2; done
      vis_open
      for i in 1 2 3 4 5 6; do
        case "$(vis_title)" in Milkdrop:*) vis_milk=1; break;; esac
        tap_xy $((width / 2)) $((height / 2)); nap 2
      done
    fi

    if [ "$vis_milk" = 1 ]; then
      nap 3
      engine_version="$(grep -a "The Milkdrop engine runs" "$raw/logcat-all.txt" | tail -n 1 | sed -n 's/.*(libprojectM \([^)]*\)).*/\1/p')"
      if [ -n "$engine_version" ]; then
        check PASS "the Milkdrop engine started (libprojectM $engine_version)"
      else
        engine_problem="$(grep -a -E "Milkdrop engine could not start|Milkdrop engine is not available|Milkdrop engine does not fit" "$raw/logcat-all.txt" | tail -n 1 | cut -c1-220)"
        check FAIL "the Milkdrop engine did not start (${engine_problem:-there is no line about it in the log})"
      fi
      vis_now="$(vis_title)"
      case "$vis_now" in
        "Milkdrop: "*) check PASS "Milkdrop is on the screen ($vis_now)";;
        *) check FAIL "Milkdrop is not on the screen (the title says: ${vis_now:-nothing})";;
      esac
      refused="$(grep -a "The preset a-broken.milk was refused" "$raw/logcat-all.txt" | tail -n 1 | sed 's/.*was refused: //' | cut -c1-160)"
      if [ -n "$refused" ]; then check PASS "the engine refused the broken preset and the screen went on to the next one ($refused)"; else check WARN "the broken preset was not refused (no line in the log): the engine accepted it, or never got it"; fi
      if vis_prefs | grep -q "a-broken.milk"; then check PASS "the refused preset is kept in the list of skipped presets"; else check WARN "the refused preset is not in the saved list of skipped presets"; fi
      if vis_draws milk1; then check PASS "the Milkdrop picture is drawn and moves (screenshots of $vis_sizes)"; else check WARN "the Milkdrop picture looks empty or frozen (screenshots of $vis_sizes)"; fi
      shot visualizer-milkdrop
      if vis_prefs | grep -q 'name="visualizer_preset_pending"'; then check PASS "the marker of the preset on the screen is set (it is how a preset that brings the app down is found)"; else check WARN "no marker of the preset on the screen was found in the preferences"; fi

      # a tap goes to the next preset
      vis_seq="$vis_now"
      for i in 1 2 3 4; do
        tap_xy $((width / 2)) $((height / 2)); nap 3
        vis_seq="$vis_seq > $(vis_title | sed 's/^Milkdrop: //')"
      done
      if ! alive; then check FAIL "the app died while the presets were changed"
      elif echo "$vis_seq" | grep -q "c-waves" && echo "$vis_seq" | grep -q "d-pixels"; then check PASS "4 taps went through the presets: $vis_seq"
      else check WARN "4 taps did not go through the presets as expected: $vis_seq"; fi

      # the settings of the presets
      if vis_settings; then
        vis_option "Detail of the presets"; nap 2; ui_dump && ui texts "$raw/ui.xml" > "$raw/vis-detail1.txt"
        vis_option "Detail of the presets"; nap 2; ui_dump && ui texts "$raw/ui.xml" > "$raw/vis-detail2.txt"
        vis_option "Order of the presets"; nap 2; ui_dump && ui texts "$raw/ui.xml" > "$raw/vis-order.txt"
        vis_option "Change the preset by itself"; nap 2; ui_dump && ui texts "$raw/ui.xml" > "$out/screens/visualizer-settings-after.txt"
        key KEYCODE_BACK; nap 2
        if grep -q "Detail of the presets: high" "$raw/vis-detail1.txt" && grep -q "Detail of the presets: low" "$raw/vis-detail2.txt"; then check PASS "the detail setting goes medium, high, low"; else check WARN "the detail setting did not change as expected ($(grep -m 1 "Detail of the presets" "$raw/vis-detail2.txt" 2> /dev/null))"; fi
        if grep -q "Order of the presets: shuffled" "$raw/vis-order.txt"; then check PASS "the order of the presets can be set to shuffled"; else check WARN "the order setting did not change as expected"; fi
        if grep -q "every 20 seconds" "$out/screens/visualizer-settings-after.txt"; then check PASS "the presets can be set to change by themselves every 20 seconds"; else check WARN "the setting to change by itself did not change as expected"; fi
      else
        check WARN "the settings list did not open again with presets"; key KEYCODE_BACK; nap 1
      fi
      if vis_draws milk2; then check PASS "with the low detail the picture is still drawn (screenshots of $vis_sizes)"; else check WARN "with the low detail the picture looks empty or frozen (screenshots of $vis_sizes)"; fi

      # Home and back: Android takes the OpenGL context away, the engine has to be made again
      key KEYCODE_HOME; nap 4
      if vis_prefs | grep -q 'name="visualizer_preset_pending"'; then check FAIL "the marker of the preset is still set after the screen was left"; else check PASS "the marker of the preset is cleared when the screen is left"; fi
      # 0x20000 is FLAG_ACTIVITY_REORDER_TO_FRONT: the screen that is already there comes to the front (it is resumed, not made new)
      ash "am start -f 0x20000 -n $pkg/$vis_class" > "$raw/am-start.txt"; nap 5
      if vis_on_top; then
        check PASS "the visualizer is back after Home"
        if vis_draws milk3; then check PASS "the picture came back after Home: the engine was made again (screenshots of $vis_sizes)"; else check WARN "after Home the picture looks empty or frozen (screenshots of $vis_sizes)"; fi
        shot visualizer-after-home
      else
        check WARN "after Home the visualizer was not the top screen (top: $(top_activity)): it is opened again"
        vis_open
      fi
      if alive; then check PASS "the app survived Home and back with a preset on the screen"; else check FAIL "the app died with a preset on the screen when the screen was left"; fi

      # rotation: the screen is made again
      ash "settings put system user_rotation 1" > /dev/null; nap 5
      vis_land="$(vis_title)"
      if vis_draws milk4; then check PASS "after the rotation to landscape the picture is drawn (${vis_land:-no title}, screenshots of $vis_sizes)"; else check WARN "after the rotation to landscape the picture looks empty or frozen (${vis_land:-no title}, screenshots of $vis_sizes)"; fi
      shot visualizer-landscape
      ash "settings put system user_rotation 0" > /dev/null; nap 5
      if alive; then check PASS "the app survived the rotations with a preset on the screen"; else check FAIL "the app died when a preset was on the screen and the phone was turned"; fi

      # delete all: back to the built-in effects, the engine is destroyed with the view that is taken off
      if vis_settings && vis_option "Delete all imported presets"; then
        nap 2
        if tap --text "Delete" --exact; then
          nap 4
          vis_after="$(vis_title)"
          vis_left="$(ash "ls $vis_presets 2> /dev/null | wc -l" | tr -d '[:space:]')"
          if [ "${vis_left:-x}" = 0 ] && [ -n "$vis_after" ]; then check PASS "Delete all removed the presets and the screen went back to: $vis_after"; else check WARN "after Delete all there are ${vis_left:-?} files in the preset folder, the title says: ${vis_after:-nothing}"; fi
        else
          check WARN "the confirmation of Delete all was not found"; key KEYCODE_BACK; nap 1
        fi
      else
        check WARN "the line Delete all imported presets was not found in the settings list"; key KEYCODE_BACK; nap 1
      fi
    else
      check FAIL "Milkdrop could not be put on the screen, even with the presets put in place by hand (screens/visualizer-*.txt)"
    fi
  else
    check WARN "this APK has no Milkdrop engine: only the built-in effects of the visualizer were tested"
  fi
  vis_crashes1="$(vis_crashes)"
  if [ "$vis_crashes1" -gt "$vis_crashes0" ]; then check FAIL "the app crashed $((vis_crashes1 - vis_crashes0)) time(s) during the visualizer step (crash-excerpts.txt)"; else check PASS "no crash of the app during the visualizer step"; fi
  grep -a -E "VLC/Visualizer|VLC/ProjectM|VLC/PresetImporter|VLC/AudioCapture" "$raw/logcat-all.txt" | head -n 150 | redact > "$out/visualizer-log.txt"
  stop_playback
fi
dismiss_dialogs
write_result

# ---- 14. monkey -------------------------------------------------------------------------------------------------------
phase monkey
for seed in $monkey_seeds; do
  out_of_time && { check WARN "monkey seed $seed skipped: time limit reached"; break; }
  key KEYCODE_HOME; nap 1; launch_app > /dev/null; nap 5
  file="$raw/monkey-$seed.txt"
  limit=$(( monkey_events * 6 / 10 + 240 ))
  log "monkey seed $seed, $monkey_events events"
  timeout "$limit" adb shell "monkey -p $pkg -s $seed --throttle 200 --pct-touch 45 --pct-motion 20 --pct-majornav 15 --pct-nav 5 --pct-syskeys 3 --pct-appswitch 2 --pct-pinchzoom 2 --pct-rotation 3 --pct-trackball 0 --pct-anyevent 0 --pct-permission 0 --ignore-crashes --ignore-timeouts --ignore-security-exceptions --monitor-native-crashes --ignore-native-crashes -v $monkey_events" > "$file" 2>&1
  if grep -q "Unknown option\|Error: " "$file"; then
    log "monkey did not accept the options, again with fewer"
    timeout "$limit" adb shell "monkey -p $pkg -s $seed --throttle 200 --ignore-crashes --ignore-timeouts --ignore-security-exceptions -v $monkey_events" > "$file" 2>&1
  fi
  injected="$(grep -m 1 "Events injected" "$file" | tr -dc '0-9')"
  mcrash="$(grep -c "^// CRASH" "$file")"; mnative="$(grep -c "^// NOT RESPONDING\|Native crash" "$file")"
  grep -E "Events injected|CRASH|NOT RESPONDING|aborted|Monkey finished" "$file" | head -n 20 | redact > "$out/monkey-$seed.txt"
  if [ "${injected:-0}" -ge $(( monkey_events * 9 / 10 )) ] 2> /dev/null; then check PASS "monkey seed $seed injected ${injected:-0} events (crashes reported: $mcrash, not responding: $mnative)"; else check WARN "monkey seed $seed injected only ${injected:-0} of $monkey_events events (monkey-$seed.txt)"; fi
  [ "${mcrash:-0}" -gt 0 ] && check FAIL "monkey seed $seed reported $mcrash crash(es) of the app"
  dismiss_dialogs
  alive || { check WARN "the app was not running after the monkey: starting it again"; launch_app > /dev/null; nap 5; }
  write_result
done

# ---- 15. the end ------------------------------------------------------------------------------------------------------
phase final
stop_background
pid="$(pid_of)"
if [ -n "$pid" ]; then
  check PASS "the app is running at the end (process $pid)"
  ash "dumpsys meminfo $pid" > "$raw/meminfo-final.txt"
  echo "final: $(ui meminfo < "$raw/meminfo-final.txt")   open files: $(ash "ls /proc/$pid/fd 2>/dev/null | wc -l" | tr -d '[:space:]')   threads: $(ash "ls /proc/$pid/task 2>/dev/null | wc -l" | tr -d '[:space:]')" | tee -a "$out/memory-timeline.txt"
  head -n 60 "$raw/meminfo-final.txt" > "$out/meminfo-final.txt"
else
  check WARN "the app was not running at the end"
fi
# what Android recorded about crashes: tombstones of native crashes, ANR traces, the dropbox
mkdir -p "$raw/tombstones"
if [ "$rooted" = 1 ]; then
  ash "ls /data/tombstones 2>/dev/null" | grep -v '\.pb$' | head -n 10 | while read -r tomb; do
    timeout 60 adb pull "/data/tombstones/$tomb" "$raw/tombstones/$tomb" > /dev/null 2>&1
  done
  timeout 60 adb pull /data/anr "$raw/anr" > /dev/null 2>&1
fi
ash "dumpsys dropbox --print data_app_crash data_app_native_crash data_app_anr" > "$raw/dropbox.txt"
{ for f in "$raw"/tombstones/* "$raw"/anr/*; do [ -f "$f" ] && { echo "##### $(basename "$f")"; head -n 150 "$f"; }; done; echo "##### dropbox"; head -n 400 "$raw/dropbox.txt"; } 2> /dev/null | redact > "$out/crash-artifacts.txt"
grep -a -n -B3 -A40 -E "FATAL EXCEPTION|Fatal signal|ANR in " "$raw/logcat-all.txt" 2> /dev/null | head -n 1500 | redact > "$out/crash-excerpts.txt"
# the numbers
n_java="$(count_log "Process: $pkg")"; n_native="$(grep -a "Fatal signal" "$raw/logcat-all.txt" | grep -a -c -F "${pkg: -15}")"; n_anr="$(count_log "ANR in $pkg")"
log "java crashes $n_java, native crashes $n_native, ANRs $n_anr, strict mode lines $(count_log StrictMode)"
if [ "$n_java" -gt 0 ] || [ "${n_native:-0}" -gt 0 ] || [ "$n_anr" -gt 0 ]; then
  verdict_text="UNSTABLE: $n_java java crash(es), ${n_native:-0} native crash(es), $n_anr ANR(s) in the log (crash-excerpts.txt, MONITOR.txt)"
elif [ "$checks_fail" -gt 0 ]; then
  verdict_text="NO CRASH, but $checks_fail check(s) FAILED (CHECKS.txt)"
else
  verdict_text="STABLE: no crash, no ANR, no failed check ($checks_warn warning(s) in CHECKS.txt)"
fi
kill "$logcat_pid" 2> /dev/null; logcat_pid=""; nap 3
redact "$raw/logcat-all.txt" | gzip -9 > "$out/logcat-full.txt.gz"
refresh_published
[ -n "$server_pid" ] && cp "$raw/server.log" "$out/server-requests.log" 2> /dev/null
final_done=1
cat "$out/RESULT.txt"
exit 0
