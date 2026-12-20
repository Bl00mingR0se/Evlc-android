#!/usr/bin/env python3
"""A tour of the screens of the E-VLC APK on the emulator, in the light look and in the dark look, with a screenshot of each.

Run by .github/scripts/smoke-test.sh when TOUR=true (see .github/workflows/smoke-test.yml); adb is on the PATH and the APK is
installed already. It never fails the job: whatever goes wrong is written to TOUR.txt and the tour goes on with the next screen.

Reads:   APP_PACKAGE   the package of the installed APK (required)
         OUT_DIR       where the result goes (default smoke-out); everything is written to OUT_DIR/tour
         MEDIA_DIR     a folder with music-*.mp3 and video-* files that are put on the phone, so the lists are not empty
         TOUR_LOOKS    the looks to visit, "light,dark" by default
Writes:  OUT_DIR/tour/<look>-<screen>.jpg (a small screenshot) and <look>-<screen>.txt (the text that was on the screen),
         OUT_DIR/tour/TOUR.txt (what was done and what was not found)

The emulator is an x86_64 image that runs the ARM code of the APK through a translation layer, so it is slow: every step waits
for the screen to settle. The screens are found by their text (like .github/scripts/stress-test.sh does it), so a screen that
was renamed is reported as not found and left out.
"""
import argparse
import glob
import os
import shutil
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import stress_ui  # noqa: E402  (the helpers that read a uiautomator dump)

PKG = os.environ.get("APP_PACKAGE", "")
OUT = os.path.join(os.environ.get("OUT_DIR", "smoke-out"), "tour")
RAW = os.path.join(OUT, ".raw")
MEDIA = os.environ.get("MEDIA_DIR", "")
LOOKS = [x.strip() for x in os.environ.get("TOUR_LOOKS", "light,dark").split(",") if x.strip()]
STARTED = time.time()
WIDTH, HEIGHT = 1080, 2400


def note(text):
    line = "[%4ds] %s" % (time.time() - STARTED, text)
    print(line, flush=True)
    with open(os.path.join(OUT, "TOUR.txt"), "a", encoding="utf-8") as f:
        f.write(line + "\n")


def adb(*args, timeout=60, binary=False):
    try:
        done = subprocess.run(["adb"] + list(args), capture_output=True, timeout=timeout)
    except (subprocess.TimeoutExpired, OSError):
        return b"" if binary else ""
    return done.stdout if binary else done.stdout.decode("utf-8", "replace").replace("\r", "")


def sh(command, timeout=60):
    return adb("shell", command, timeout=timeout)


def nap(seconds):
    time.sleep(seconds)


def key(code):
    sh("input keyevent %s" % code)


def tap_xy(x, y):
    sh("input tap %d %d" % (x, y))


def swipe(x1, y1, x2, y2, ms=300):
    sh("input swipe %d %d %d %d %d" % (x1, y1, x2, y2, ms))


def dump():
    """The nodes of the screen (a list), [] when uiautomator cannot be used right now (it often fails while a video plays)."""
    for _ in range(3):
        sh("rm -f /sdcard/tour-ui.xml")
        if "dumped to" in adb("shell", "uiautomator", "dump", "/sdcard/tour-ui.xml", timeout=40):
            data = adb("exec-out", "cat", "/sdcard/tour-ui.xml", timeout=30, binary=True)
            if data:
                path = os.path.join(RAW, "ui.xml")
                with open(path, "wb") as f:
                    f.write(data)
                nodes = stress_ui.load(path)
                if nodes:
                    return nodes
        nap(2)
    return []


def find(nodes, text=None, exact=False, rid=None, below=None, nth=1):
    """The centre of the nth node that matches (text or description, resource id, lower than a fraction of the height), or None."""
    height = stress_ui.screen_height(nodes)
    wanted = argparse.Namespace(id=rid, text=text, exact=exact, cls=None, enabled=False, below=below, height=height)
    hits = [n for n in nodes if stress_ui.matches(n, wanted)]
    if len(hits) < nth:
        return None
    x1, y1, x2, y2 = stress_ui.box(hits[nth - 1])
    return (x1 + x2) // 2, (y1 + y2) // 2


def texts(nodes):
    seen = []
    for node in nodes:
        for name in ("text", "content-desc"):
            value = node.get(name, "").strip()
            if value and value not in seen:
                seen.append(value)
    return seen


def shot(name, nodes=None):
    """A small screenshot (a JPEG 600 wide when ffmpeg is there, else the PNG) and the text that is on the screen."""
    data = adb("exec-out", "screencap", "-p", timeout=40, binary=True)
    if not data:
        note("no screenshot for %s" % name)
        return
    png = os.path.join(OUT, name + ".png")
    with open(png, "wb") as f:
        f.write(data)
    if shutil.which("ffmpeg"):
        jpg = os.path.join(OUT, name + ".jpg")
        done = subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", png, "-vf", "scale=600:-1", "-q:v", "3", jpg],
                              capture_output=True)
        if done.returncode == 0 and os.path.getsize(jpg) > 0:
            os.remove(png)
    if nodes is None:
        nodes = dump()
    with open(os.path.join(OUT, name + ".txt"), "w", encoding="utf-8") as f:
        f.write("\n".join(texts(nodes)) + "\n")
    note("shot %s (%d texts)" % (name, len(texts(nodes))))


def tap_text(label, exact=True, below=None, wait=3):
    nodes = dump()
    xy = find(nodes, text=label, exact=exact, below=below)
    if not xy:
        note("not found on the screen: %s" % label)
        return False
    tap_xy(*xy)
    nap(wait)
    return True


def on_main_screen():
    return find(dump(), rid="navigation") is not None


def launch():
    sh("am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n %s/org.videolan.vlc.StartActivity" % PKG, timeout=120)


def setup():
    sh("svc power stayon true")
    key("KEYCODE_WAKEUP")
    sh("wm dismiss-keyguard")
    sh("settings put system accelerometer_rotation 0")
    sh("settings put system user_rotation 0")
    for permission in ("POST_NOTIFICATIONS", "READ_MEDIA_AUDIO", "READ_MEDIA_VIDEO", "READ_MEDIA_IMAGES"):
        sh("pm grant %s android.permission.%s" % (PKG, permission))
    sh("appops set %s MANAGE_EXTERNAL_STORAGE allow" % PKG)
    size = sh("wm size")
    global WIDTH, HEIGHT
    for token in size.split():
        if "x" in token and token.replace("x", "").isdigit():
            WIDTH, HEIGHT = (int(v) for v in token.split("x"))
    sh("mkdir -p /sdcard/Music/tour /sdcard/Movies/tour")
    pushed = 0
    if MEDIA and os.path.isdir(MEDIA):
        for path in sorted(glob.glob(os.path.join(MEDIA, "music-*.mp3"))):
            adb("push", path, "/sdcard/Music/tour/", timeout=120)
            pushed += 1
        for name in ("video-bbb-360.mp4", "video-gen-subs.mkv", "video-gen-hevc.mp4"):
            path = os.path.join(MEDIA, name)
            if os.path.isfile(path):
                adb("push", path, "/sdcard/Movies/tour/", timeout=180)
                pushed += 1
    note("screen %dx%d, %d media files on the phone" % (WIDTH, HEIGHT, pushed))


def onboarding():
    """The first-run screens, until the main screen (the one with the bottom navigation) is there."""
    launch()
    nap(8)
    for step in range(1, 16):
        nodes = dump()
        if not nodes:
            nap(3)
            continue
        if find(nodes, rid="navigation"):
            note("main screen after %d steps" % (step - 1))
            return True
        if step <= 6:
            shot("first-run-%d" % step, nodes)
        for label, exact in (("periodically look for updates", False),):
            if find(nodes, text=label, exact=exact):
                tap_text("No", wait=2)
                break
        else:
            if find(nodes, text="While using the app"):
                tap_text("While using the app", exact=False, wait=2)
            elif find(nodes, text="Allow", exact=True):
                tap_text("Allow", wait=2)
            else:
                xy = find(nodes, rid="next_button") or find(nodes, text="Next", exact=True) or find(nodes, text="Done", exact=True)
                if xy:
                    tap_xy(*xy)
                else:
                    nap(2)
        nap(3)
    xy = find(dump(), rid="skip_button")
    if xy:
        tap_xy(*xy)
        nap(8)
    return on_main_screen()


def set_look(look):
    sh("cmd uimode night %s" % ("yes" if look == "dark" else "no"))
    nap(3)
    sh("am force-stop %s" % PKG)
    nap(2)
    launch()
    for _ in range(20):
        nap(3)
        if on_main_screen():
            return True
    note("the main screen did not come back in the %s look" % look)
    return False


def tour_tabs(look):
    for tab in ("Video", "Audio", "Browse", "Playlists", "More"):
        if tap_text(tab, below=0.8, wait=4):
            nap(2)
            shot("%s-tab-%s" % (look, tab))


def tour_audio_tabs(look):
    """The sub-tabs of the Audio tab (artists, albums, tracks ...), if they can be found."""
    if not tap_text("Audio", below=0.8, wait=4):
        return
    for name in ("Albums", "Tracks", "Genres", "Playlists"):
        nodes = dump()
        xy = find(nodes, text=name, exact=True)
        if xy and xy[1] < HEIGHT * 0.5:
            tap_xy(*xy)
            nap(3)
            shot("%s-audio-%s" % (look, name.lower()))


def tour_more(look):
    if not tap_text("More", below=0.8, wait=3):
        return
    for label in ("Add-ons", "Streams", "History", "About"):
        if tap_text(label, exact=False, wait=4):
            nap(1)
            shot("%s-more-%s" % (look, label.lower().replace(" ", "-")))
            key("KEYCODE_BACK")
            nap(2)
            if not find(dump(), rid="navigation"):
                key("KEYCODE_BACK")
                nap(2)


def tour_settings(look):
    sh("am start -n %s/org.videolan.vlc.gui.preferences.PreferencesActivity" % PKG)
    nap(5)
    shot("%s-settings" % look)
    for label in ("Interface", "Video", "Audio", "Advanced", "Subtitles", "Extensions"):
        if tap_text(label, exact=True, wait=3):
            shot("%s-settings-%s" % (look, label.lower()))
            key("KEYCODE_BACK")
            nap(2)
    key("KEYCODE_BACK")
    nap(2)
    if not on_main_screen():
        launch()
        nap(5)


def tour_audio_player(look):
    tracks = sorted(glob.glob(os.path.join(MEDIA, "music-*.mp3"))) if MEDIA else []
    if not tracks:
        return
    sh("am start -a android.intent.action.VIEW -d file:///sdcard/Music/tour/%s -t audio/mpeg -p %s" % (os.path.basename(tracks[0]), PKG), timeout=60)
    nap(8)
    launch()
    nap(5)
    shot("%s-audio-miniplayer" % look)
    # the mini player sits just above the bottom navigation: a tap on it opens the full player
    tap_xy(WIDTH // 2, int(HEIGHT * 0.865))
    nap(4)
    shot("%s-audio-player" % look)
    key("KEYCODE_BACK")
    nap(2)
    key("KEYCODE_MEDIA_STOP")
    nap(2)


def tour_video_player(look):
    if not MEDIA or not os.path.isfile(os.path.join(MEDIA, "video-gen-subs.mkv")):
        return
    sh("am start -a android.intent.action.VIEW -d file:///sdcard/Movies/tour/video-gen-subs.mkv -t video/x-matroska -p %s" % PKG, timeout=60)
    nap(12)
    shot("%s-video-player" % look, nodes=[])
    tap_xy(WIDTH // 2, HEIGHT // 2)
    nap(2)
    shot("%s-video-player-controls" % look, nodes=[])
    key("KEYCODE_BACK")
    nap(3)
    key("KEYCODE_BACK")
    nap(2)


def main():
    os.makedirs(RAW, exist_ok=True)
    note("tour of %s in the looks: %s" % (PKG, ", ".join(LOOKS)))
    if not PKG:
        note("APP_PACKAGE is not set")
        return
    adb("root", timeout=60)
    adb("wait-for-device", timeout=90)
    setup()
    if not onboarding():
        note("the first run did not lead to the main screen: the tour goes on anyway")
    # the media library scans the phone after the first run: the lists need a moment
    nap(75)
    for look in LOOKS:
        note("---- the %s look" % look)
        if not set_look(look):
            continue
        for step in (tour_tabs, tour_audio_tabs, tour_more, tour_settings, tour_audio_player, tour_video_player):
            try:
                step(look)
            except Exception as e:  # the tour is a helper: one screen that cannot be reached must not stop the others
                note("%s failed: %s" % (step.__name__, e))
            if not on_main_screen():
                launch()
                nap(5)
    shutil.rmtree(RAW, ignore_errors=True)
    note("done")


if __name__ == "__main__":
    try:
        main()
    except Exception as e:  # never fail the job
        print("tour failed: %s" % e)
    sys.exit(0)
